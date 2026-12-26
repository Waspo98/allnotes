package app.overbay.allnotes.ui.ink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.os.Build
import android.view.MotionEvent
import android.view.View
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId

/**
 * Transparent UI-thread overlay [View] mounted above the front-buffered [android.view.SurfaceView].
 * Draws the API 24-28 fallback wet stroke, active eraser ring, and optional stylus hover ring
 * without ever using `PorterDuff.Mode.CLEAR` on a hardware-accelerated regular View canvas.
 */
@SuppressLint("ViewConstructor")
internal class FrontBufferedOverlayView(
    context: Context
) : View(context) {

    private val density: Float get() = resources.displayMetrics.density

    private val drawer = AndroidInkCanvasDrawer()
    private var fallbackWetFrame: WetStrokeFrame? = null
    private var eraserCursorState: EraserCursorState? = null
    private var hoverState: HoverCursorState? = null
    var showHoverCursor: Boolean = false
        set(value) {
            field = value
            if (!value && hoverState != null) {
                hoverState = null
                invalidate()
            }
        }

    init {
        isClickable = false
        isFocusable = false
    }

    fun showFallbackWet(
        points: List<InkPoint>,
        predicted: List<InkPoint>,
        tool: InkToolId,
        colorToken: InkColorToken,
        widthDp: Float,
        isDark: Boolean,
        widthPx: Float
    ) {
        fallbackWetFrame = WetStrokeFrame(
            realPoints = points,
            predictedPoints = predicted,
            tool = tool,
            colorToken = colorToken,
            widthDp = widthDp,
            isDark = isDark,
            density = density,
            contentWidthPx = widthPx
        )
        invalidate()
    }

    fun clearFallbackWet() {
        if (fallbackWetFrame != null) {
            fallbackWetFrame = null
            invalidate()
        }
    }

    fun showEraserCursor(point: InkPoint, widthPx: Float, toolWidthDp: Float, isDark: Boolean) {
        eraserCursorState = EraserCursorState(
            xPx = point.x * widthPx,
            yPx = point.y * density,
            radiusPx = toolWidthDp * density * 0.55f,
            isDark = isDark
        )
        invalidate()
    }

    fun showHoverCursor(
        event: MotionEvent,
        tool: InkToolId,
        colorToken: InkColorToken,
        widthDp: Float,
        isDark: Boolean
    ) {
        hoverState = HoverCursorState(
            xPx = event.x,
            yPx = event.y,
            tilt = event.getAxisValue(MotionEvent.AXIS_TILT, 0),
            orientation = event.getOrientation(0),
            distance = event.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
            tool = tool,
            colorToken = colorToken,
            widthDp = widthDp,
            isDark = isDark
        )
        invalidate()
    }

    fun clearHover() {
        if (hoverState != null) {
            hoverState = null
            invalidate()
        }
    }

    fun clearStrokeOverlays() {
        eraserCursorState = null
        fallbackWetFrame = null
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        fallbackWetFrame?.let { drawer.drawWetFrame(canvas, it, clearCanvas = false) }
        eraserCursorState?.let { drawer.drawEraserCursor(canvas, it, density) }
        if (showHoverCursor) {
            hoverState?.let { drawer.drawHoverCursor(canvas, it, density) }
        }
    }
}

internal fun isStylusToolType(toolType: Int): Boolean =
    toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

internal fun MotionEvent.isPalmCanceled(): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        (flags and MotionEvent.FLAG_CANCELED) != 0
