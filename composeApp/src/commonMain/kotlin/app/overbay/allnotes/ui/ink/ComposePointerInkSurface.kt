package app.overbay.allnotes.ui.ink

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId

/**
 * Shared Compose pointer-input ink capture surface used on Windows Desktop and Web (WasmJS).
 * Supports mouse, trackpad, and Windows/Web pen (including pressure & eraser tip), plus a live
 * hover cursor ring and identical [InkBrushRenderer] wet rendering.
 */
@Composable
internal fun ComposePointerInkSurface(
    inkState: InkToolState,
    isDarkTheme: Boolean,
    stylusOnly: Boolean,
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
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current.density.takeIf { it.isFinite() && it > 0f } ?: 1f
    val eraserRingColor = MaterialTheme.colorScheme.error
    val latestInkState by rememberUpdatedState(inkState)
    val latestOnStarted by rememberUpdatedState(onStrokeStarted)
    val latestOnStrokeCommitted by rememberUpdatedState(onStrokeCommitted)
    val latestOnEraseCommitted by rememberUpdatedState(onEraseCommitted)

    var surfaceWidthPx by remember { mutableIntStateOf(1) }
    val livePoints = remember { mutableListOf<InkPoint>() }
    var liveVersion by remember { mutableIntStateOf(0) }
    var activeStrokeTool by remember { mutableStateOf(InkToolId.PEN) }
    var activeStrokeColor by remember { mutableStateOf(InkColorToken.AUTO_INK) }
    var activeStrokeWidthDp by remember { mutableStateOf(InkToolId.PEN.defaultWidthDp) }
    var hoverOffset by remember { mutableStateOf<Offset?>(null) }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { surfaceWidthPx = it.width.coerceAtLeast(1) }
            .pointerInput(stylusOnly, density) {
                try {
                    awaitPointerEventScope {
                        var activePointerId: Long? = null
                        var startYDp = 0f

                        fun toInkPoint(xPx: Float, yPx: Float, rawPressure: Float, fallbackPressure: Float): InkPoint {
                            val w = surfaceWidthPx.toFloat().coerceAtLeast(1f)
                            val safeX = if (xPx.isFinite()) xPx else 0f
                            val safeY = if (yPx.isFinite()) yPx else 0f
                            val p = rawPressure.takeIf { it.isFinite() && it > 0f } ?: fallbackPressure
                            return InkPoint(
                                x = (safeX / w).coerceIn(-0.1f, 1.1f),
                                y = safeY / density,
                                pressure = p.coerceIn(0f, 1f)
                            )
                        }

                        fun finalizeActiveStroke() {
                            val committed = livePoints.toList()
                            val tool = activeStrokeTool
                            val color = activeStrokeColor
                            val widthDp = activeStrokeWidthDp
                            livePoints.clear()
                            activePointerId = null
                            liveVersion++
                            if (committed.isNotEmpty()) {
                                if (tool.isEraser) {
                                    latestOnEraseCommitted(committed, widthDp * 0.55f)
                                } else {
                                    latestOnStrokeCommitted(committed, tool, color, widthDp, startYDp)
                                }
                            }
                        }

                        while (true) {
                            val event = awaitPointerEvent()
                            val eligibleChanges = event.changes.filter { c ->
                                !stylusOnly || c.type != PointerType.Touch
                            }
                            if (eligibleChanges.isEmpty()) continue

                            when (event.type) {
                                PointerEventType.Enter, PointerEventType.Move -> {
                                    if (activePointerId == null) {
                                        val hoverChange = eligibleChanges.firstOrNull { !it.pressed }
                                        if (hoverChange != null) hoverOffset = hoverChange.position
                                    } else {
                                        val tracked = event.changes.firstOrNull { it.id.value == activePointerId }
                                        val mouseReleased = tracked?.type == PointerType.Mouse && !event.buttons.isPrimaryPressed
                                        if (tracked == null || !tracked.pressed || mouseReleased) {
                                            finalizeActiveStroke()
                                        } else {
                                            val isStylusOrEraser = tracked.type == PointerType.Stylus || tracked.type == PointerType.Eraser
                                            val fallbackP = if (isStylusOrEraser) 0.5f else 0.55f
                                            for (h in tracked.historical) {
                                                livePoints.add(toInkPoint(h.position.x, h.position.y, tracked.pressure, fallbackP))
                                            }
                                            livePoints.add(toInkPoint(tracked.position.x, tracked.position.y, tracked.pressure, fallbackP))
                                            tracked.consume()
                                            hoverOffset = tracked.position
                                            liveVersion++
                                        }
                                    }
                                }
                                PointerEventType.Exit -> {
                                    hoverOffset = null
                                    val trackedId = activePointerId
                                    if (trackedId != null) {
                                        val tracked = event.changes.firstOrNull { it.id.value == trackedId }
                                        if (tracked != null && !tracked.pressed) {
                                            finalizeActiveStroke()
                                        }
                                    }
                                }
                                PointerEventType.Press -> {
                                    if (activePointerId == null) {
                                        val pressChange = eligibleChanges.firstOrNull { c ->
                                            c.pressed && (c.type != PointerType.Mouse || event.buttons.isPrimaryPressed)
                                        } ?: continue
                                        val ptrType = pressChange.type
                                        val isStylusOrEraser = ptrType == PointerType.Stylus || ptrType == PointerType.Eraser
                                        val state = latestInkState
                                        val tool = if (ptrType == PointerType.Eraser) InkToolId.ERASER else state.effectiveTool
                                        activePointerId = pressChange.id.value
                                        activeStrokeTool = tool
                                        activeStrokeColor = state.activeColor
                                        activeStrokeWidthDp = state.widthDpFor(tool)
                                        val firstPt = toInkPoint(
                                            pressChange.position.x,
                                            pressChange.position.y,
                                            pressChange.pressure,
                                            if (isStylusOrEraser) 0.5f else 0.6f
                                        )
                                        startYDp = firstPt.y
                                        livePoints.clear()
                                        livePoints.add(firstPt)
                                        hoverOffset = pressChange.position
                                        pressChange.consume()
                                        liveVersion++
                                        latestOnStarted(startYDp)
                                    }
                                }
                                PointerEventType.Release -> {
                                    val tracked = event.changes.firstOrNull { it.id.value == activePointerId }
                                    val mouseReleased = tracked?.type == PointerType.Mouse && !event.buttons.isPrimaryPressed
                                    if (tracked != null && (!tracked.pressed || mouseReleased)) {
                                        tracked.consume()
                                        finalizeActiveStroke()
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }
                } finally {
                    livePoints.clear()
                    liveVersion++
                }
            }
    ) {
        // Read liveVersion so Compose redraws on each pointer sample
        if (liveVersion >= 0 && livePoints.isNotEmpty()) {
            if (activeStrokeTool.isEraser) {
                val last = livePoints.last()
                val cx = last.x * size.width
                val cy = last.y * density
                val r = activeStrokeWidthDp * density * 0.55f
                drawCircle(color = eraserRingColor.copy(alpha = 0.16f), radius = r, center = Offset(cx, cy))
                drawCircle(color = eraserRingColor.copy(alpha = 0.72f), radius = r, center = Offset(cx, cy), style = Stroke(width = 1.5f * density))
            } else {
                with(InkBrushRenderer) {
                    drawRawStroke(
                        points = livePoints,
                        tool = activeStrokeTool,
                        colorToken = activeStrokeColor,
                        widthDp = activeStrokeWidthDp,
                        isDark = isDarkTheme,
                        contentWidthPx = size.width
                    )
                }
            }
        }

        val hover = hoverOffset
        if (inkState.showHoverCursor && hover != null && livePoints.isEmpty()) {
            val tool = inkState.effectiveTool
            val r = (inkState.widthDpFor(tool) * density * 0.5f).coerceIn(4f * density, 24f * density)
            val ringColor = if (tool.isEraser) {
                eraserRingColor
            } else {
                InkColorPalette.resolve(inkState.activeColor, isDarkTheme)
            }
            drawCircle(color = ringColor.copy(alpha = 0.14f), radius = r, center = hover)
            drawCircle(color = ringColor.copy(alpha = 0.62f), radius = r, center = hover, style = Stroke(width = 1.3f * density))
        }
    }
}
