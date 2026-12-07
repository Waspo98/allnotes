package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkToolId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

actual object PlatformStylusBridge {
    actual val hardwareEvents: Flow<StylusHardwareEvent> = emptyFlow()
    private val _isStylusConnected = MutableStateFlow(false)
    actual val isStylusConnected: StateFlow<Boolean> = _isStylusConnected.asStateFlow()

    actual fun persistActiveTool(toolId: InkToolId) {
        // Desktop does not use Android SharedPreferences haptics hooks.
    }
}
