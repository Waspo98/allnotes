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
 * Low-latency Android stylus capture & wet-ink host: uses [CanvasFrontBufferedRenderer] +
 * [MotionEventPredictor] on API 29+ (with a fallback overlay [View] on API 24–28 or when front
 * buffering is unavailable), drains historical digitizer axes, rejects finger/palm touches when
 * [stylusOnly] is true, draws a stylus hover ring, and honors `BUTTON_STYLUS_PRIMARY` erasing.
 */
@SuppressLint("ViewConstructor")
internal class FrontBufferedInkView(context: Context) : FrameLayout(context) {

    var inkState: InkToolState = InkToolState()
    var isDarkTheme: Boolean = false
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
            // Never use PorterDuff.Mode.CLEAR on a regular View canvas (paints opaque black under HW accel)
            fallbackWetFrame?.let { drawer.drawWetFrame(canvas, it, clearCanvas = false) }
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
    @Suppress("UNCHECKED_CAST")
    private fun activeRendererQ(): CanvasFrontBufferedRenderer<WetStrokeFrame>? =
        (frontBufferedRenderer as? CanvasFrontBufferedRenderer<WetStrokeFrame>)?.takeIf { it.isValid() }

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
            // Strictly reject finger/palm touches so parent LazyColumn scrolls smoothly.
            // Never cancel an active stylus stroke when Android palm rejection cancels a palm pointer.
            if (activePointerId != MotionEvent.INVALID_POINTER_ID &&
                event.getPointerId(pointerIndex) == activePointerId &&
                isPalmCanceled(event)
            ) {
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

                val firstPt = event.extractInkPoint(pointerIndex, width.toFloat(), density)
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
                val w = width.toFloat()
                for (h in 0 until event.historySize) {
                    liveRealPoints.add(event.extractHistoricalInkPoint(trackedIdx, h, w, density))
                }
                liveRealPoints.add(event.extractInkPoint(trackedIdx, w, density))

                val predictedPts = motionPredictor.extractPredictedInkPoints(activePointerId, w, density)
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

                val w = width.toFloat()
                for (h in 0 until event.historySize) {
                    liveRealPoints.add(event.extractHistoricalInkPoint(trackedIdx, h, w, density))
                }
                liveRealPoints.add(event.extractInkPoint(trackedIdx, w, density))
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
            val renderer = activeRendererQ()
            if (renderer != null) {
                if (fallbackWetFrame != null) {
                    fallbackWetFrame = null
                    hoverAndFallbackOverlay.invalidate()
                }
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
            activeRendererQ()?.commit()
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
            activeRendererQ()?.cancel()
        }
        fallbackWetFrame = null
        hoverAndFallbackOverlay.invalidate()
    }
}
