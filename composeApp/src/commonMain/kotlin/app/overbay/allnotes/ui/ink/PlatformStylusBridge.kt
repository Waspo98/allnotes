package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkToolId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Platform bridge for hardware stylus telemetry & Stylo 2 integration:
 * - Persists the active tool ID (`"pen"`, `"ballpoint"`, `"pencil"`, `"highlighter"`, `"eraser"`)
 *   to Android's default `SharedPreferences` (`"active_tool"`) on every tool switch for future
 *   per-tool writing haptics hooks.
 * - Tracks whether a hardware/Bluetooth stylus is actively paired or in use ([isStylusConnected])
 *   so finger annotation is automatically suppressed whenever a stylus is active.
 * - Exposes a hot stream of [StylusHardwareEvent]s from Android's `Stylo2BroadcastReceiver`,
 *   `FrontBufferedInkView` (`BUTTON_STYLUS_PRIMARY`), and `MainActivity` (`KEYCODE_PAGE_UP`/`DOWN`,
 *   `AXIS_VSCROLL`).
 */
expect object PlatformStylusBridge {
    val hardwareEvents: Flow<StylusHardwareEvent>
    val isStylusConnected: StateFlow<Boolean>

    fun persistActiveTool(toolId: InkToolId)
}
