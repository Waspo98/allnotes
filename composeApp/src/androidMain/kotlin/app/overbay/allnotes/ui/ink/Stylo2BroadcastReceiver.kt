package app.overbay.allnotes.ui.ink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * Receives direct Stylo 2 broadcast intents for chained thumb-button double-taps and magnetic
 * charger attach/detach gestures:
 * - `io.github.ardyln.stylo2.action.DOUBLE_TAP` (`taps: Int`, `gesture: String`)
 * - `io.github.ardyln.stylo2.action.CHARGER` (`attached: Boolean`, `gesture: String`)
 */
internal class Stylo2BroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val action = intent?.action ?: return
        when (action) {
            ACTION_DOUBLE_TAP -> {
                val taps = intent.getIntExtra(EXTRA_TAPS, 1).coerceAtLeast(1)
                val gesture = intent.getStringExtra(EXTRA_GESTURE) ?: "double_tap"
                PlatformStylusBridge.emitDoubleTap(taps = taps, gesture = gesture)
            }
            ACTION_CHARGER -> {
                val gesture = intent.getStringExtra(EXTRA_GESTURE).orEmpty()
                val attached = if (intent.hasExtra(EXTRA_ATTACHED)) {
                    intent.getBooleanExtra(EXTRA_ATTACHED, false)
                } else {
                    gesture.equals("pen_attached", ignoreCase = true)
                }
                PlatformStylusBridge.emitCharger(attached = attached, gesture = gesture)
            }
        }
    }

    fun register(context: Context) {
        val filter = IntentFilter().apply {
            addAction(ACTION_DOUBLE_TAP)
            addAction(ACTION_CHARGER)
        }
        runCatching {
            ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_EXPORTED)
        }
    }

    fun unregister(context: Context) {
        runCatching { context.unregisterReceiver(this) }
    }

    companion object {
        const val ACTION_DOUBLE_TAP = "io.github.ardyln.stylo2.action.DOUBLE_TAP"
        const val ACTION_CHARGER = "io.github.ardyln.stylo2.action.CHARGER"
        const val EXTRA_TAPS = "taps"
        const val EXTRA_ATTACHED = "attached"
        const val EXTRA_GESTURE = "gesture"
    }
}
