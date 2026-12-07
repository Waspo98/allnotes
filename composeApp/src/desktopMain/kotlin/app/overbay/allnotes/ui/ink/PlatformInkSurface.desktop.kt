package app.overbay.allnotes.ui.ink

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId

@Composable
actual fun PlatformInkSurface(
    inkState: InkToolState,
    isDarkTheme: Boolean,
    contentWidthDp: Float,
    stylusOnly: Boolean,
    onStrokeStarted: () -> Unit,
    onStrokeCommitted: (
        points: List<InkPoint>,
        tool: InkToolId,
        color: InkColorToken,
        widthDp: Float,
        startYDp: Float
    ) -> Unit,
    onEraseCommitted: (
        eraserPoints: List<InkPoint>,
        eraserRadiusDp: Float
    ) -> Unit,
    onTempButtonEraserChanged: (Boolean) -> Unit,
    modifier: Modifier
) {
    ComposePointerInkSurface(
        inkState = inkState,
        isDarkTheme = isDarkTheme,
        contentWidthDp = contentWidthDp,
        stylusOnly = false, // Allow mouse, trackpad, and Windows pen on Desktop
        onStrokeStarted = onStrokeStarted,
        onStrokeCommitted = onStrokeCommitted,
        onEraseCommitted = onEraseCommitted,
        modifier = modifier
    )
}
