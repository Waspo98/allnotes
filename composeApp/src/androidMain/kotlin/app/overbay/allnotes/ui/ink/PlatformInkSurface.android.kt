package app.overbay.allnotes.ui.ink

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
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
    AndroidView(
        factory = { context ->
            FrontBufferedInkView(context).apply {
                this.inkState = inkState
                this.isDarkTheme = isDarkTheme
                this.contentWidthDp = contentWidthDp
                this.stylusOnly = stylusOnly
                this.onStrokeStarted = onStrokeStarted
                this.onStrokeCommitted = onStrokeCommitted
                this.onEraseCommitted = onEraseCommitted
                this.onTempButtonEraserChanged = onTempButtonEraserChanged
            }
        },
        update = { view ->
            view.inkState = inkState
            view.isDarkTheme = isDarkTheme
            view.contentWidthDp = contentWidthDp
            view.stylusOnly = stylusOnly
            view.onStrokeStarted = onStrokeStarted
            view.onStrokeCommitted = onStrokeCommitted
            view.onEraseCommitted = onEraseCommitted
            view.onTempButtonEraserChanged = onTempButtonEraserChanged
        },
        modifier = modifier
    )
}
