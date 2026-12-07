package app.overbay.allnotes.ui.ink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import androidx.input.motionprediction.MotionEventPredictor
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId
import kotlin.math.abs

/**
 * Ultra-low-latency Android stylus capture & wet-ink rendering host:
 * - API 29+: renders wet strokes + 1–2 frames of [MotionEventPredictor] predicted points directly
 *   into Android's front buffer via [CanvasFrontBufferedRenderer], bypassing SurfaceFlinger's
 *   multi-frame buffer queue.
 * - API 24–28: graceful fallback rendering on a dedicated hardware-accelerated overlay [View].
 * - Requests unbuffered dispatch (`InputDevice.SOURCE_STYLUS`) and drains every historical
 *   digitizer sample (`getHistoricalX/Y/Pressure/AxisValue`).
 * - Strictly filters drawing by `TOOL_TYPE_STYLUS` / `TOOL_TYPE_ERASER` when [stylusOnly] is true,
 *   letting `TOOL_TYPE_FINGER` pass through to parent scrolling containers, and cancels accidental
 *   palm touches on `MotionEvent.FLAG_CANCELED` / `ACTION_CANCEL`.
 * - Tracks `ACTION_HOVER_ENTER/MOVE/EXIT` + `AXIS_DISTANCE` for a live brush/eraser hover ring.
 * - Honors Stylo 2's fused `MotionEvent.BUTTON_STYLUS_PRIMARY` toggle across down/move/hover/button
 *   events to switch to eraser temporarily and revert on release.
 */
@SuppressLint("ViewConstructor")
internal class FrontBufferedInkView(context: Context) : FrameLayout(context) {

    var inkState: InkToolState = InkToolState()
    var isDarkTheme: Boolean = false
    var contentWidthDp: Float = 360f
    var stylusOnly: Boolean = true

    var onStrokeStarted: () -> Unit = {}
    var onStrokeCommitted: (
        points: List<InkPoint>,
        tool: InkToolId,
        color: InkColorToken,
        widthDp: Float,
        startYDp: Float
    ) -> Unit = { _, _, _, _, _ -> }
    var onEraseCommitted: (eraserPoints: List<InkPoint>, eraserRadiusDp: Float) -> Unit = { _, _ -> }
    var onTempButtonEraserChanged: (Boolean) -> Unit = {}

    private val density: Float = resources.displayMetrics.density
    private val drawer = AndroidInkCanvasDrawer()
    private val motionPredictor: MotionEventPredictor = MotionEventPredictor.newInstance(this)

    private var surfaceView: SurfaceView? = null
    private var frontBufferedRenderer: Any? = null // CanvasFrontBufferedRenderer<WetStrokeFrame> on API 29+

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var activeToolForStroke: InkToolId = InkToolId.PEN
    private var activeColorForStroke: InkColorToken = InkColorToken.AUTO_INK
    private var activeWidthDpForStroke: Float = InkToolId.PEN.defaultWidthDp
    private var strokeStartYDp: Float = 0f
    private val liveRealPoints = ArrayList<InkPoint>(128)
    private var fallbackWetFrame: WetStrokeFrame? = null
    private var lastPrimaryButtonDown: Boolean = false
    private var hoverState: HoverCursorState? = null

    private val hoverAndFallbackOverlay = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                fallbackWetFrame?.let { drawer.drawWetFrame(canvas, it) }
            }
            hoverState?.let { drawer.drawHoverCursor(canvas, it, density) }
        }
    }

    init {
        setWillNotDraw(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val sv = SurfaceView(context).apply {
                setZOrderOnTop(true)
                holder.setFormat(PixelFormat.TRANSLUCENT)
                isClickable = false
                isFocusable = false
            }
            surfaceView = sv
            addView(sv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        addView(
            hoverAndFallbackOverlay.apply {
                isClickable = false
                isFocusable = false
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { requestUnbufferedDispatch(InputDevice.SOURCE_STYLUS) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            attachFrontBufferedRendererQ()
        }
    }

    override fun onDetachedFromWindow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            releaseFrontBufferedRendererQ()
        }
        super.onDetachedFromWindow()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun attachFrontBufferedRendererQ() {
        val sv = surfaceView ?: return
        if (frontBufferedRenderer != null) return
        val callback = object : CanvasFrontBufferedRenderer.Callback<WetStrokeFrame> {
            override fun onDrawFrontBufferedLayer(
                canvas: Canvas,
                bufferWidth: Int,
                bufferHeight: Int,
                param: WetStrokeFrame
            ) {
                drawer.drawWetFrame(canvas, param)
            }

            override fun onDrawMultiBufferedLayer(
                canvas: Canvas,
                bufferWidth: Int,
                bufferHeight: Int,
                params: Collection<WetStrokeFrame>
            ) {
                // Dry strokes are rendered by the Compose layer below so scroll/reflow stay synced;
                // clearing the multi-buffered layer guarantees zero duplicate ink on commit.
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            }

            override fun onFrontBufferedLayerRenderComplete(
                frontBufferedLayerSurfaceControl: SurfaceControlCompat,
                transaction: SurfaceControlCompat.Transaction
            ) {
                // No extra transaction transforms required
            }
        }
        frontBufferedRenderer = runCatching { CanvasFrontBufferedRenderer(sv, callback) }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun releaseFrontBufferedRendererQ() {
        @Suppress("UNCHECKED_CAST")
        val renderer = frontBufferedRenderer as? CanvasFrontBufferedRenderer<WetStrokeFrame>
        frontBufferedRenderer = null
        runCatching { renderer?.release(cancelPending = true) }
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val toolType = event.getToolType(0)
        if (toolType != MotionEvent.TOOL_TYPE_STYLUS && toolType != MotionEvent.TOOL_TYPE_ERASER) {
            return false
        }
        syncPrimaryStylusButton(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val effectiveTool = resolveEffectiveTool(event, 0)
                hoverState = HoverCursorState(
                    xPx = event.x,
                    yPx = event.y,
                    tilt = event.getAxisValue(MotionEvent.AXIS_TILT, 0),
                    orientation = event.getOrientation(0),
                    distance = event.getAxisValue(MotionEvent.AXIS_DISTANCE, 0),
                    tool = effectiveTool,
                    colorToken = inkState.activeColor,
                    widthDp = inkState.widthDpFor(effectiveTool),
                    isDark = isDarkTheme
                )
                hoverAndFallbackOverlay.invalidate()
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                hoverState = null
                hoverAndFallbackOverlay.invalidate()
                return true
            }
        }
        return super.onHoverEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
            event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE
        ) {
            syncPrimaryStylusButton(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (abs(vScroll) > 0.001f) {
                // Positive AXIS_VSCROLL = scroll up (negative deltaPx in LazyColumn)
                PlatformStylusBridge.emitVerticalScrollDelta(-vScroll * 64f * density)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val pointerIndex = event.actionIndex
        val toolType = event.getToolType(pointerIndex)

        val isStylusOrEraser = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER
        if (stylusOnly && !isStylusOrEraser) {
            // Strictly reject finger/palm touches for ink so parent LazyColumn scrolls smoothly
            if (activePointerId != MotionEvent.INVALID_POINTER_ID && isPalmCanceled(event)) {
                cancelActiveStroke()
            }
            return false
        }

        if (isStylusOrEraser) {
            syncPrimaryStylusButton(event)
        }

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                if (isPalmCanceled(event)) return false
                if (isStylusOrEraser) {
                    runCatching { requestUnbufferedDispatch(event) }
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                hoverState = null
                hoverAndFallbackOverlay.invalidate()

                activePointerId = event.getPointerId(pointerIndex)
                activeToolForStroke = resolveEffectiveTool(event, pointerIndex)
                activeColorForStroke = inkState.activeColor
                activeWidthDpForStroke = inkState.widthDpFor(activeToolForStroke)
                liveRealPoints.clear()
                motionPredictor.record(event)

                val firstPt = extractPoint(event, pointerIndex)
                strokeStartYDp = firstPt.y
                liveRealPoints.add(firstPt)
                onStrokeStarted()
                renderWet(predicted = emptyList())
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val trackedIdx = event.findPointerIndex(activePointerId)
                if (trackedIdx < 0) return false
                if (isPalmCanceled(event)) {
                    cancelActiveStroke()
                    return true
                }

                // If BUTTON_STYLUS_PRIMARY toggled mid-hover/move, update active tool smoothly
                val liveTool = resolveEffectiveTool(event, trackedIdx)
                if (liveTool != activeToolForStroke && liveRealPoints.size <= 2) {
                    activeToolForStroke = liveTool
                    activeWidthDpForStroke = inkState.widthDpFor(liveTool)
                }

                motionPredictor.record(event)

                // Drain every raw historical digitizer sample first
                val historySize = event.historySize
                for (h in 0 until historySize) {
                    liveRealPoints.add(extractHistoricalPoint(event, trackedIdx, h))
                }
                liveRealPoints.add(extractPoint(event, trackedIdx))

                val predictedPts = extractPredictedPoints()
                renderWet(predicted = predictedPts)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val trackedIdx = event.findPointerIndex(activePointerId)
                if (trackedIdx < 0 || (action == MotionEvent.ACTION_POINTER_UP && event.getPointerId(pointerIndex) != activePointerId)) {
                    return true
                }
                if (isPalmCanceled(event)) {
                    cancelActiveStroke()
                    return true
                }

                for (h in 0 until event.historySize) {
                    liveRealPoints.add(extractHistoricalPoint(event, trackedIdx, h))
                }
                liveRealPoints.add(extractPoint(event, trackedIdx))
                commitActiveStroke()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelActiveStroke()
                return true
            }
        }
        return false
    }

    private fun syncPrimaryStylusButton(event: MotionEvent) {
        val primaryPressed = (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
        if (primaryPressed != lastPrimaryButtonDown) {
            lastPrimaryButtonDown = primaryPressed
            PlatformStylusBridge.emitPrimaryButtonChanged(primaryPressed)
            onTempButtonEraserChanged(primaryPressed)
        }
    }

    private fun resolveEffectiveTool(event: MotionEvent, pointerIndex: Int): InkToolId {
        if (event.getToolType(pointerIndex) == MotionEvent.TOOL_TYPE_ERASER) return InkToolId.ERASER
        if ((event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) return InkToolId.ERASER
        return inkState.effectiveTool
    }

    private fun isPalmCanceled(event: MotionEvent): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (event.flags and MotionEvent.FLAG_CANCELED) != 0
    }

    private fun extractPoint(event: MotionEvent, pointerIndex: Int): InkPoint {
        val w = width.toFloat().coerceAtLeast(1f)
        return InkPoint(
            x = (event.getX(pointerIndex) / w).coerceIn(-0.1f, 1.1f),
            y = event.getY(pointerIndex) / density,
            pressure = event.getPressure(pointerIndex).coerceIn(0f, 1f),
            tilt = event.getAxisValue(MotionEvent.AXIS_TILT, pointerIndex).coerceAtLeast(0f),
            orientation = event.getOrientation(pointerIndex)
        )
    }

    private fun extractHistoricalPoint(event: MotionEvent, pointerIndex: Int, historyPos: Int): InkPoint {
        val w = width.toFloat().coerceAtLeast(1f)
        return InkPoint(
            x = (event.getHistoricalX(pointerIndex, historyPos) / w).coerceIn(-0.1f, 1.1f),
            y = event.getHistoricalY(pointerIndex, historyPos) / density,
            pressure = event.getHistoricalPressure(pointerIndex, historyPos).coerceIn(0f, 1f),
            tilt = event.getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIndex, historyPos).coerceAtLeast(0f),
            orientation = event.getHistoricalOrientation(pointerIndex, historyPos)
        )
    }

    private fun extractPredictedPoints(): List<InkPoint> {
        val predicted = runCatching { motionPredictor.predict() }.getOrNull() ?: return emptyList()
        return try {
            val idx = predicted.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
            val count = predicted.historySize + 1
            val out = ArrayList<InkPoint>(count)
            for (h in 0 until predicted.historySize) {
                out.add(extractHistoricalPoint(predicted, idx, h))
            }
            out.add(extractPoint(predicted, idx))
            out
        } finally {
            predicted.recycle()
        }
    }

    private fun renderWet(predicted: List<InkPoint>) {
        val frame = WetStrokeFrame(
            realPoints = ArrayList(liveRealPoints),
            predictedPoints = predicted,
            tool = activeToolForStroke,
            colorToken = activeColorForStroke,
            widthDp = activeWidthDpForStroke,
            isDark = isDarkTheme,
            density = density,
            contentWidthPx = width.toFloat().coerceAtLeast(1f)
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("UNCHECKED_CAST")
            val renderer = frontBufferedRenderer as? CanvasFrontBufferedRenderer<WetStrokeFrame>
            if (renderer != null && renderer.isValid()) {
                renderer.renderFrontBufferedLayer(frame)
                return
            }
        }
        fallbackWetFrame = frame
        hoverAndFallbackOverlay.invalidate()
    }

    private fun commitActiveStroke() {
        val committed = ArrayList(liveRealPoints)
        val tool = activeToolForStroke
        val color = activeColorForStroke
        val widthDp = activeWidthDpForStroke
        val startYDp = strokeStartYDp

        liveRealPoints.clear()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("UNCHECKED_CAST")
            val renderer = frontBufferedRenderer as? CanvasFrontBufferedRenderer<WetStrokeFrame>
            if (renderer != null && renderer.isValid()) {
                renderer.commit()
            }
        }
        fallbackWetFrame = null
        hoverAndFallbackOverlay.invalidate()

        if (committed.isNotEmpty()) {
            if (tool.isEraser) {
                onEraseCommitted(committed, widthDp * 0.55f)
            } else {
                onStrokeCommitted(committed, tool, color, widthDp, startYDp)
            }
        }
    }

    private fun cancelActiveStroke() {
        liveRealPoints.clear()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("UNCHECKED_CAST")
            val renderer = frontBufferedRenderer as? CanvasFrontBufferedRenderer<WetStrokeFrame>
            if (renderer != null && renderer.isValid()) {
                renderer.cancel()
            }
        }
        fallbackWetFrame = null
        hoverAndFallbackOverlay.invalidate()
    }
}
