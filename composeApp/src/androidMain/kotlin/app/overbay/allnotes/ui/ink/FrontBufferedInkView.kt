package app.overbay.allnotes.ui.ink

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.InputDevice
import android.view.MotionEvent
import android.view.SurfaceView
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
            overlayView.showHoverCursor = value.showHoverCursor
        }
    var isDarkTheme: Boolean = false
    var stylusOnly: Boolean = true

    var onStrokeStarted: (startYDp: Float) -> Unit = {}
    var onStrokeCommitted: (
        points: List<InkPoint>,
        tool: InkToolId,
        color: InkColorToken,
        widthDp: Float,
        startYDp: Float
    ) -> Unit = { _, _, _, _, _ -> }
    var onEraseCommitted: (eraserPoints: List<InkPoint>, eraserRadiusDp: Float) -> Unit = { _, _ -> }

    private val currentDensity: Float get() = resources.displayMetrics.density
    private val motionPredictor: MotionEventPredictor = MotionEventPredictor.newInstance(this)
    private val overlayView = FrontBufferedOverlayView(context)
    private val layerBridge: FrontBufferedLayerBridge

    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var activeToolForStroke: InkToolId = InkToolId.PEN
    private var activeColorForStroke: InkColorToken = InkColorToken.AUTO_INK
    private var activeWidthDpForStroke: Float = InkToolId.PEN.defaultWidthDp
    private var strokeStartYDp: Float = 0f
    private val deltaTracker = WetStrokeDeltaTracker()
    private val liveRealPoints = ArrayList<InkPoint>(128)
    private var frontBufferHasInk: Boolean = false
    private var lastPrimaryButtonDown: Boolean = false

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
        addView(overlayView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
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
        activePointerId = MotionEvent.INVALID_POINTER_ID
        frontBufferHasInk = false
        liveRealPoints.clear()
        deltaTracker.clear()
        overlayView.clearStrokeOverlays()
        overlayView.clearHover()
        if (lastPrimaryButtonDown) {
            lastPrimaryButtonDown = false
            PlatformStylusBridge.emitPrimaryButtonChanged(false)
        }
        layerBridge.detach()
        super.onDetachedFromWindow()
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (!isStylusToolType(event.getToolType(0))) return false
        PlatformStylusBridge.notifyStylusActivity()
        syncPrimaryStylusButton(event)
        if (!inkState.showHoverCursor) {
            overlayView.clearHover()
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val effectiveTool = resolveEffectiveTool(event, 0)
                overlayView.showHoverCursor(
                    event = event,
                    tool = effectiveTool,
                    colorToken = inkState.activeColor,
                    widthDp = inkState.widthDpFor(effectiveTool),
                    isDark = isDarkTheme
                )
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                overlayView.clearHover()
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
                PlatformStylusBridge.emitVerticalScrollDelta(-vScroll * 64f * currentDensity)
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
                if ((stylusOnly && !isStylus) || event.isPalmCanceled()) return false
                startStroke(event, actionIdx, isStylus)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val trackedIdx = event.findPointerIndex(activePointerId)
                if (trackedIdx < 0) return false
                val isStylus = isStylusToolType(event.getToolType(trackedIdx))
                if (stylusOnly && !isStylus) {
                    cancelActiveStroke()
                    return false
                }
                if (isStylus) syncPrimaryStylusButton(event)
                if (event.isPalmCanceled()) {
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
                if (event.isPalmCanceled()) {
                    cancelActiveStroke()
                    return true
                }
                val w = width.toFloat().coerceAtLeast(1f)
                val density = currentDensity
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
        overlayView.clearHover()

        val w = width.toFloat().coerceAtLeast(1f)
        val density = currentDensity
        activePointerId = event.getPointerId(pointerIdx)
        activeToolForStroke = resolveEffectiveTool(event, pointerIdx)
        activeColorForStroke = inkState.activeColor
        activeWidthDpForStroke = inkState.widthDpFor(activeToolForStroke)
        liveRealPoints.clear()

        val firstPt = event.extractInkPoint(pointerIdx, w, density)
        strokeStartYDp = firstPt.y
        frontBufferHasInk = false
        liveRealPoints.add(firstPt)
        onStrokeStarted(strokeStartYDp)

        val startDelta = deltaTracker.begin(
            firstPoint = firstPt,
            tool = activeToolForStroke,
            colorToken = activeColorForStroke,
            widthDp = activeWidthDpForStroke,
            isDark = isDarkTheme,
            density = density,
            contentWidthPx = w
        )
        if (activeToolForStroke.isEraser) {
            overlayView.showEraserCursor(firstPt, w, activeWidthDpForStroke, isDarkTheme)
            return
        }

        if (layerBridge.renderDelta(startDelta)) {
            frontBufferHasInk = true
            overlayView.clearFallbackWet()
        } else {
            motionPredictor.record(event)
            overlayView.showFallbackWet(
                points = ArrayList(liveRealPoints),
                predicted = emptyList(),
                tool = activeToolForStroke,
                colorToken = activeColorForStroke,
                widthDp = activeWidthDpForStroke,
                isDark = isDarkTheme,
                widthPx = w
            )
        }
    }

    private fun appendMovePoints(event: MotionEvent, trackedIdx: Int) {
        val density = currentDensity
        val liveTool = resolveEffectiveTool(event, trackedIdx)
        val w = width.toFloat().coerceAtLeast(1f)
        if (liveTool != activeToolForStroke && liveRealPoints.size <= 2) {
            val switchedToEraser = !activeToolForStroke.isEraser && liveTool.isEraser
            val switchedFromEraser = activeToolForStroke.isEraser && !liveTool.isEraser
            activeToolForStroke = liveTool
            activeWidthDpForStroke = inkState.widthDpFor(liveTool)
            if (switchedToEraser) {
                if (frontBufferHasInk) {
                    frontBufferHasInk = false
                    layerBridge.cancelActive()
                }
                overlayView.clearFallbackWet()
            } else if (switchedFromEraser) {
                overlayView.clearStrokeOverlays()
                val firstPt = liveRealPoints.firstOrNull()
                if (firstPt != null) {
                    val startDelta = deltaTracker.begin(
                        firstPoint = firstPt,
                        tool = activeToolForStroke,
                        colorToken = activeColorForStroke,
                        widthDp = activeWidthDpForStroke,
                        isDark = isDarkTheme,
                        density = density,
                        contentWidthPx = w
                    )
                    if (layerBridge.renderDelta(startDelta)) {
                        frontBufferHasInk = true
                    } else {
                        motionPredictor.record(event)
                    }
                }
            }
        }

        val deltaPoints = ArrayList<InkPoint>(event.historySize + 1)
        for (h in 0 until event.historySize) {
            deltaPoints.add(event.extractHistoricalInkPoint(trackedIdx, h, w, density))
        }
        deltaPoints.add(event.extractInkPoint(trackedIdx, w, density))
        liveRealPoints.addAll(deltaPoints)

        if (activeToolForStroke.isEraser) {
            overlayView.showEraserCursor(deltaPoints.last(), w, activeWidthDpForStroke, isDarkTheme)
            return
        }

        if (layerBridge.isAvailable()) {
            val delta = deltaTracker.append(
                deltaPoints = deltaPoints,
                tool = activeToolForStroke,
                colorToken = activeColorForStroke,
                widthDp = activeWidthDpForStroke,
                isDark = isDarkTheme,
                density = density,
                contentWidthPx = w
            )
            if (layerBridge.renderDelta(delta)) {
                frontBufferHasInk = true
            }
        } else {
            motionPredictor.record(event)
            val predicted = motionPredictor.extractPredictedInkPoints(activePointerId, w, density)
            overlayView.showFallbackWet(
                points = ArrayList(liveRealPoints),
                predicted = predicted,
                tool = activeToolForStroke,
                colorToken = activeColorForStroke,
                widthDp = activeWidthDpForStroke,
                isDark = isDarkTheme,
                widthPx = w
            )
        }
    }

    private fun commitActiveStroke() {
        val committed = ArrayList(liveRealPoints)
        val tool = activeToolForStroke
        val color = activeColorForStroke
        val widthDp = activeWidthDpForStroke
        val startYDp = strokeStartYDp
        val w = width.toFloat().coerceAtLeast(1f)

        val hadFrontBufferInk = frontBufferHasInk
        frontBufferHasInk = false
        liveRealPoints.clear()
        deltaTracker.clear()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (tool.isEraser) {
            if (hadFrontBufferInk) layerBridge.cancelActive() else layerBridge.flushDeferredClearIfIdle()
            overlayView.clearStrokeOverlays()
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
                density = currentDensity,
                contentWidthPx = w
            )
        } else null
        layerBridge.commitWithBridge(bridgeFrame)
        overlayView.clearStrokeOverlays()
        if (committed.isNotEmpty()) {
            onStrokeCommitted(committed, tool, color, widthDp, startYDp)
        }
    }

    private fun cancelActiveStroke() {
        val hadFrontBufferInk = frontBufferHasInk
        frontBufferHasInk = false
        liveRealPoints.clear()
        deltaTracker.clear()
        activePointerId = MotionEvent.INVALID_POINTER_ID
        parent?.requestDisallowInterceptTouchEvent(false)

        if (hadFrontBufferInk) layerBridge.cancelActive() else layerBridge.flushDeferredClearIfIdle()
        overlayView.clearStrokeOverlays()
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
}
