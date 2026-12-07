package app.overbay.allnotes.ui.ink

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId

/**
 * Multiplatform low-latency ink capture surface.
 *
 * - **Android:** Uses `CanvasFrontBufferedRenderer` (API 29+) + `MotionEventPredictor` +
 *   `requestUnbufferedDispatch(SOURCE_STYLUS)` + full historical pressure/tilt/azimuth axes +
 *   hover ring + palm rejection (`TOOL_TYPE_STYLUS`/`TOOL_TYPE_ERASER`/`FLAG_CANCELED`) +
 *   Stylo 2 `BUTTON_STYLUS_PRIMARY` hold-to-erase.
 * - **Desktop & Web:** Uses shared Compose pointer input (mouse, trackpad, or pen) with
 *   identical [InkBrushRenderer] visuals.
 */
@Composable
expect fun PlatformInkSurface(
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
    modifier: Modifier = Modifier
)
