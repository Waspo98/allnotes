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
    stylusOnly: Boolean,
    dryStrokesKey: Any,
    onStrokeStarted: (startYDp: Float) -> Unit,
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
    modifier: Modifier
) {
    ComposePointerInkSurface(
        inkState = inkState,
        isDarkTheme = isDarkTheme,
        stylusOnly = stylusOnly, // Blocks only Touch when true; mouse, trackpad, and pen still draw
        onStrokeStarted = onStrokeStarted,
        onStrokeCommitted = onStrokeCommitted,
        onEraseCommitted = onEraseCommitted,
        modifier = modifier
    )
}
