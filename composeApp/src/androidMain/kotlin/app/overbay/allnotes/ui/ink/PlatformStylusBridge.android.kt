package app.overbay.allnotes.ui.ink

import android.content.Context
import android.content.SharedPreferences
import app.overbay.allnotes.model.InkToolId
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

actual object PlatformStylusBridge {
    private const val ACTIVE_TOOL_PREF_KEY = "active_tool"

    @Volatile
    private var defaultPrefs: SharedPreferences? = null

    @Volatile
    private var lastPersistedTool: InkToolId? = null

    private val eventTokens = AtomicLong(1L)

    private val _hardwareEvents = MutableSharedFlow<StylusHardwareEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    actual val hardwareEvents: Flow<StylusHardwareEvent> = _hardwareEvents.asSharedFlow()

    fun init(context: Context) {
        val appCtx = context.applicationContext
        val prefsName = "${appCtx.packageName}_preferences"
        val prefs = appCtx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        defaultPrefs = prefs
        val pending = lastPersistedTool ?: InkToolId.PEN
        prefs.edit().putString(ACTIVE_TOOL_PREF_KEY, pending.prefKey).apply()
    }

    actual fun persistActiveTool(toolId: InkToolId) {
        lastPersistedTool = toolId
        defaultPrefs?.edit()?.putString(ACTIVE_TOOL_PREF_KEY, toolId.prefKey)?.apply()
    }

    fun emitDoubleTap(taps: Int, gesture: String) {
        _hardwareEvents.tryEmit(StylusHardwareEvent.DoubleTap(taps = taps, gesture = gesture))
    }

    fun emitCharger(attached: Boolean, gesture: String) {
        _hardwareEvents.tryEmit(StylusHardwareEvent.Charger(attached = attached, gesture = gesture))
    }

    fun emitPrimaryButtonChanged(pressed: Boolean) {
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
