package app.overbay.allnotes.ui.ink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.FrameLayout
import androidx.input.motionprediction.MotionEventPredictor
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId
import kotlin.math.abs

/**
 * Low-latency Android stylus capture & wet-ink host:
 * - Delegates API 29+ incremental front-buffered drawing and wet-to-dry handoff to
 *   [FrontBufferedLayerBridge] (zero `CLEAR` on the live scanout front buffer, zero pen-lift blink).
 * - Falls back cleanly to a double-buffered overlay [View] + [MotionEventPredictor] on API 24–28.
 * - Rejects finger/palm touches when [stylusOnly] is true, honors `BUTTON_STYLUS_PRIMARY` erasing,
 *   and draws the stylus hover ring only when [InkToolState.showHoverCursor] is enabled.
 */
@SuppressLint("ViewConstructor")
internal class FrontBufferedInkView(context: Context) : FrameLayout(context) {

    var inkState: InkToolState = InkToolState()
        set(value) {
            field = value
            if (!value.showHoverCursor && hoverState != null) {
                hoverState = null
                hoverAndFallbackOverlay.invalidate()
            }
        }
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
    private val uiOverlayDrawer = AndroidInkCanvasDrawer()
    private val motionPredictor: MotionEventPredictor = MotionEventPredictor.newInstance(this)
    private val layerBridge: FrontBufferedLayerBridge

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var activeToolForStroke: InkToolId = InkToolId.PEN
    private var activeColorForStroke: InkColorToken = InkColorToken.AUTO_INK
    private var activeWidthDpForStroke: Float = InkToolId.PEN.defaultWidthDp
    private var strokeStartYDp: Float = 0f
    private var lastDrawnMidX: Float = 0f
    private var lastDrawnMidY: Float = 0f
    private var lastConfirmedPoint: InkPoint? = null
    private val liveRealPoints = ArrayList<InkPoint>(128)
    private var fallbackWetFrame: WetStrokeFrame? = null
    private var eraserCursorState: EraserCursorState? = null
    private var lastPrimaryButtonDown: Boolean = false
    private var hoverState: HoverCursorState? = null

    private val hoverAndFallbackOverlay = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Never use PorterDuff.Mode.CLEAR on a regular View canvas (paints opaque black under HW accel)
            fallbackWetFrame?.let { uiOverlayDrawer.drawWetFrame(canvas, it, clearCanvas = false) }
            eraserCursorState?.let { uiOverlayDrawer.drawEraserCursor(canvas, it, density) }
            if (inkState.showHoverCursor) {
                hoverState?.let { uiOverlayDrawer.drawHoverCursor(canvas, it, density) }
            }
        }
    }

    init {
        setWillNotDraw(true)
        val sv = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SurfaceView(context).apply {
                setZOrderOnTop(true)
                holder.setFormat(PixelFormat.TRANSLUCENT)
                isClickable = false
                isFocusable = false
            }.also { addView(it, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)) }
        } else null

        layerBridge = FrontBufferedLayerBridge(
            hostView = this,
            surfaceView = sv,
            isStrokeInProgress = { activePointerId != MotionEvent.INVALID_POINTER_ID }
        )
        addView(
            hoverAndFallbackOverlay.apply {
                isClickable = false
                isFocusable = false
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
    }

    fun onDryStrokesUpdated(dryStrokesKey: Any) = layerBridge.onDryStrokesUpdated(dryStrokesKey)

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { requestUnbufferedDispatch(InputDevice.SOURCE_STYLUS) }
        }
        layerBridge.attach()
    }

    override fun onDetachedFromWindow() {
        layerBridge.detach()
        super.onDetachedFromWindow()
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!isStylusToolType(event.getToolType(0))) return false
        PlatformStylusBridge.notifyStylusActivity()
        syncPrimaryStylusButton(event)
        if (!inkState.showHoverCursor) {
            if (hoverState != null) {
                hoverState = null
                hoverAndFallbackOverlay.invalidate()
            }
            return true
        }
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
        if (event.pointerCount > 0 && isStylusToolType(event.getToolType(0))) {
            PlatformStylusBridge.notifyStylusActivity()
        }
        if (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS ||
            event.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE
        ) {
            syncPrimaryStylusButton(event)
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
            val vScroll = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (abs(vScroll) > 0.001f) {
                PlatformStylusBridge.emitVerticalScrollDelta(-vScroll * 64f * density)
                return true
            }
        }
        return super.onGenericMotionEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val actionIdx = event.actionIndex

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val isStylus = isStylusToolType(event.getToolType(actionIdx))
                if (isStylus) {
                    PlatformStylusBridge.notifyStylusActivity()
                    syncPrimaryStylusButton(event)
                }
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) return true
                if ((stylusOnly && !isStylus) || isPalmCanceled(event)) return false
                startStroke(event, actionIdx, isStylus)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val trackedIdx = event.findPointerIndex(activePointerId)
                if (trackedIdx < 0) return false
                val isStylus = isStylusToolType(event.getToolType(trackedIdx))
                if (stylusOnly && !isStylus) return false
                if (isStylus) syncPrimaryStylusButton(event)
                if (isPalmCanceled(event)) {
                    cancelActiveStroke()
                    return true
                }
                appendMovePoints(event, trackedIdx)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val trackedIdx = event.findPointerIndex(activePointerId)
                if (trackedIdx < 0) return false
                if (action == MotionEvent.ACTION_POINTER_UP && event.getPointerId(actionIdx) != activePointerId) {
                    return true
                }
                if (isPalmCanceled(event)) {
                    cancelActiveStroke()
                    return true
                }
                val w = width.toFloat().coerceAtLeast(1f)
                for (h in 0 until event.historySize) {
                    liveRealPoints.add(event.extractHistoricalInkPoint(trackedIdx, h, w, density))
                }
                liveRealPoints.add(event.extractInkPoint(trackedIdx, w, density))
                commitActiveStroke()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    cancelActiveStroke()
                    return true
                }
                return false
            }
        }
        return false
    }

    private fun startStroke(event: MotionEvent, pointerIdx: Int, isStylus: Boolean) {
        if (isStylus) runCatching { requestUnbufferedDispatch(event) }
        parent?.requestDisallowInterceptTouchEvent(true)
        if (hoverState != null) {
            hoverState = null
            hoverAndFallbackOverlay.invalidate()
        }

        val w = width.toFloat().coerceAtLeast(1f)
        activePointerId = event.getPointerId(pointerIdx)
        activeToolForStroke = resolveEffectiveTool(event, pointerIdx)
        activeColorForStroke = inkState.activeColor
        activeWidthDpForStroke = inkState.widthDpFor(activeToolForStroke)
        liveRealPoints.clear()

        val firstPt = event.extractInkPoint(pointerIdx, w, density)
        strokeStartYDp = firstPt.y
        lastConfirmedPoint = firstPt
        lastDrawnMidX = firstPt.x * w
        lastDrawnMidY = firstPt.y * density
        liveRealPoints.add(firstPt)
        onStrokeStarted()

        if (activeToolForStroke.isEraser) {
            updateEraserOverlay(firstPt, w)
            return
        }

        val delta = WetStrokeDelta(
            isStartDot = true,
            startMidX = lastDrawnMidX,
            startMidY = lastDrawnMidY,
            prevPoint = firstPt,
            newPoints = emptyList(),
            tool = activeToolForStroke,
            colorToken = activeColorForStroke,
            widthDp = activeWidthDpForStroke,
            isDark = isDarkTheme,
            density = density,
            contentWidthPx = w
        )
        if (layerBridge.renderDelta(delta)) {
            if (fallbackWetFrame != null) {
                fallbackWetFrame = null
                hoverAndFallbackOverlay.invalidate()
            }
        } else {
            motionPredictor.record(event)
            renderFallbackWet(predicted = emptyList(), widthPx = w)
        }
    }

    private fun appendMovePoints(event: MotionEvent, trackedIdx: Int) {
        val liveTool = resolveEffectiveTool(event, trackedIdx)
        if (liveTool != activeToolForStroke && liveRealPoints.size <= 2) {
            activeToolForStroke = liveTool
            activeWidthDpForStroke = inkState.widthDpFor(liveTool)
        }

        val w = width.toFloat().coerceAtLeast(1f)
        val deltaPoints = ArrayList<InkPoint>(event.historySize + 1)
        for (h in 0 until event.historySize) {
            deltaPoints.add(event.extractHistoricalInkPoint(trackedIdx, h, w, density))
        }
        deltaPoints.add(event.extractInkPoint(trackedIdx, w, density))
        liveRealPoints.addAll(deltaPoints)

        if (activeToolForStroke.isEraser) {
            updateEraserOverlay(deltaPoints.last(), w)
            return
        }

        if (layerBridge.isAvailable()) {
            val prevPt = lastConfirmedPoint ?: deltaPoints.first()
            val startX = lastDrawnMidX
            val startY = lastDrawnMidY
            var cursorPt = prevPt
            var nextMidX = startX
            var nextMidY = startY
            for (i in deltaPoints.indices) {
                val p1 = deltaPoints[i]
                nextMidX = (cursorPt.x + p1.x) * 0.5f * w
                nextMidY = (cursorPt.y + p1.y) * 0.5f * density
                cursorPt = p1
            }
            lastDrawnMidX = nextMidX
            lastDrawnMidY = nextMidY
            lastConfirmedPoint = cursorPt

            layerBridge.renderDelta(
                WetStrokeDelta(
                    isStartDot = false,
                    startMidX = startX,
                    startMidY = startY,
                    prevPoint = prevPt,
                    newPoints = deltaPoints,
                    tool = activeToolForStroke,
                    colorToken = activeColorForStroke,
                    widthDp = activeWidthDpForStroke,
                    isDark = isDarkTheme,
                    density = density,
                    contentWidthPx = w
                )
            )
        } else {
            motionPredictor.record(event)
            val predicted = motionPredictor.extractPredictedInkPoints(activePointerId, w, density)
            renderFallbackWet(predicted = predicted, widthPx = w)
        }
    }

    private fun updateEraserOverlay(point: InkPoint, widthPx: Float) {
        eraserCursorState = EraserCursorState(
            xPx = point.x * widthPx,
            yPx = point.y * density,
            radiusPx = activeWidthDpForStroke * density * 0.55f,
            isDark = isDarkTheme
        )
        hoverAndFallbackOverlay.invalidate()
    }

    private fun renderFallbackWet(predicted: List<InkPoint>, widthPx: Float) {
        fallbackWetFrame = WetStrokeFrame(
            realPoints = ArrayList(liveRealPoints),
            predictedPoints = predicted,
            tool = activeToolForStroke,
            colorToken = activeColorForStroke,
            widthDp = activeWidthDpForStroke,
            isDark = isDarkTheme,
            density = density,
            contentWidthPx = widthPx
        )
        hoverAndFallbackOverlay.invalidate()
    }

    private fun commitActiveStroke() {
        val committed = ArrayList(liveRealPoints)
        val tool = activeToolForStroke
        val color = activeColorForStroke
        val widthDp = activeWidthDpForStroke
        val startYDp = strokeStartYDp
        val w = width.toFloat().coerceAtLeast(1f)

        liveRealPoints.clear()
        lastConfirmedPoint = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (tool.isEraser) {
            eraserCursorState = null
            fallbackWetFrame = null
            hoverAndFallbackOverlay.invalidate()
            if (committed.isNotEmpty()) onEraseCommitted(committed, widthDp * 0.55f)
            return
        }

        val bridgeFrame = if (committed.isNotEmpty()) {
            WetStrokeFrame(
                realPoints = committed,
                tool = tool,
                colorToken = color,
                widthDp = widthDp,
                isDark = isDarkTheme,
                density = density,
                contentWidthPx = w
            )
        } else null
        layerBridge.commitWithBridge(bridgeFrame)

        fallbackWetFrame = null
        hoverAndFallbackOverlay.invalidate()
        if (committed.isNotEmpty()) {
            onStrokeCommitted(committed, tool, color, widthDp, startYDp)
        }
    }

    private fun cancelActiveStroke() {
        val wasEraser = activeToolForStroke.isEraser
        liveRealPoints.clear()
        lastConfirmedPoint = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (!wasEraser) layerBridge.cancelActive()
        eraserCursorState = null
        fallbackWetFrame = null
        hoverAndFallbackOverlay.invalidate()
    }

    private fun isStylusToolType(toolType: Int): Boolean =
        toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER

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

    private fun isPalmCanceled(event: MotionEvent): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            (event.flags and MotionEvent.FLAG_CANCELED) != 0
}
