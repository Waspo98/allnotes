package app.overbay.allnotes.ui.ink

import android.content.Context
import android.content.SharedPreferences
import android.hardware.input.InputManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import app.overbay.allnotes.model.InkToolId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

actual object PlatformStylusBridge {
    private const val ACTIVE_TOOL_PREF_KEY = "active_tool"

    @Volatile
    private var defaultPrefs: SharedPreferences? = null

    @Volatile
    private var lastPersistedTool: InkToolId? = null

    private val inputListenerRegistered = AtomicBoolean(false)

    @Volatile
    private var externalStylusConnected: Boolean = false

    @Volatile
    private var sessionStylusSeen: Boolean = false

    private val eventTokens = AtomicLong(1L)

    private val _hardwareEvents = MutableSharedFlow<StylusHardwareEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    private val _isStylusConnected = MutableStateFlow(false)

    actual val hardwareEvents: Flow<StylusHardwareEvent> = _hardwareEvents.asSharedFlow()
    actual val isStylusConnected: StateFlow<Boolean> = _isStylusConnected.asStateFlow()

    fun init(context: Context) {
        val appCtx = context.applicationContext
        val prefsName = "${appCtx.packageName}_preferences"
        val prefs = appCtx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        defaultPrefs = prefs
        val pending = lastPersistedTool ?: InkToolId.PEN
        prefs.edit().putString(ACTIVE_TOOL_PREF_KEY, pending.prefKey).apply()

        val im = appCtx.getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return
        refreshConnectedStylusDevices(im, resetSessionOnDisconnect = false)
        if (inputListenerRegistered.compareAndSet(false, true)) {
            im.registerInputDeviceListener(
                object : InputManager.InputDeviceListener {
                    override fun onInputDeviceAdded(deviceId: Int) {
                        refreshConnectedStylusDevices(im, resetSessionOnDisconnect = false)
                    }

                    override fun onInputDeviceRemoved(deviceId: Int) {
                        val hadExternal = externalStylusConnected
                        refreshConnectedStylusDevices(im, resetSessionOnDisconnect = hadExternal)
                    }

                    override fun onInputDeviceChanged(deviceId: Int) {
                        refreshConnectedStylusDevices(im, resetSessionOnDisconnect = false)
                    }
                },
                Handler(Looper.getMainLooper())
            )
        }
    }

    /**
     * Marks a hardware stylus as actively present in this session (e.g., upon receiving a real
     * `TOOL_TYPE_STYLUS`/`TOOL_TYPE_ERASER` event or Stylo 2 broadcast).
     */
    fun notifyStylusActivity() {
        if (!sessionStylusSeen) {
            sessionStylusSeen = true
        }
        if (!_isStylusConnected.value) {
            _isStylusConnected.value = true
        }
    }

    private fun refreshConnectedStylusDevices(im: InputManager, resetSessionOnDisconnect: Boolean) {
        val connected = runCatching { hasConnectedPairedStylus(im) }.getOrDefault(false)
        externalStylusConnected = connected
        if (!connected && resetSessionOnDisconnect) {
            sessionStylusSeen = false
        }
        _isStylusConnected.value = externalStylusConnected || sessionStylusSeen
    }

    private fun hasConnectedPairedStylus(im: InputManager): Boolean {
        for (id in im.inputDeviceIds) {
            val device = im.getInputDevice(id) ?: continue
            if (device.isVirtual) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                device.supportsSource(InputDevice.SOURCE_BLUETOOTH_STYLUS)
            ) {
                return true
            }
            if (device.isExternal && device.supportsSource(InputDevice.SOURCE_STYLUS)) {
                return true
            }
            // Some OEM Bluetooth styluses (e.g. OnePlus/Oppo Stylo 2) expose an external HID device
            // while tip digitizer events route through the internal touchscreen controller.
            if (device.isExternal) {
                val lowerName = device.name.orEmpty().lowercase()
                if (lowerName.contains("stylo") ||
                    lowerName.contains("stylus") ||
                    lowerName.contains("pencil") ||
                    lowerName.contains("s pen")
                ) {
                    return true
                }
            }
        }
        return false
    }

    actual fun persistActiveTool(toolId: InkToolId) {
        lastPersistedTool = toolId
        defaultPrefs?.edit()?.putString(ACTIVE_TOOL_PREF_KEY, toolId.prefKey)?.apply()
    }

    fun emitDoubleTap(taps: Int, gesture: String) {
        notifyStylusActivity()
        _hardwareEvents.tryEmit(StylusHardwareEvent.DoubleTap(taps = taps, gesture = gesture))
    }

    fun emitCharger(attached: Boolean, gesture: String) {
        if (!attached) {
            notifyStylusActivity()
        } else {
            // Docking the pen releases the session-only fallback lock while preserving real
            // paired Bluetooth/external stylus detection if the OS still reports it connected.
            sessionStylusSeen = false
            _isStylusConnected.value = externalStylusConnected
        }
        _hardwareEvents.tryEmit(StylusHardwareEvent.Charger(attached = attached, gesture = gesture))
    }

    fun emitPrimaryButtonChanged(pressed: Boolean) {
        notifyStylusActivity()
        _hardwareEvents.tryEmit(
            StylusHardwareEvent.PrimaryButtonChanged(
                pressed = pressed,
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    fun emitPageScroll(direction: Int) {
        _hardwareEvents.tryEmit(
            StylusHardwareEvent.PageScroll(
                direction = direction,
                token = eventTokens.incrementAndGet()
            )
        )
    }

    fun emitVerticalScrollDelta(deltaPx: Float) {
        _hardwareEvents.tryEmit(
            StylusHardwareEvent.VerticalScrollDelta(
                deltaPx = deltaPx,
                token = eventTokens.incrementAndGet()
            )
        )
    }
}
