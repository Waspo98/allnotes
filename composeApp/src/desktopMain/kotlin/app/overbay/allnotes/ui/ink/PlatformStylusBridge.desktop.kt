package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkToolId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

actual object PlatformStylusBridge {
    actual val hardwareEvents: Flow<StylusHardwareEvent> = emptyFlow()

    actual fun persistActiveTool(toolId: InkToolId) {
        // Desktop does not use Android SharedPreferences haptics hooks.
    }
}
