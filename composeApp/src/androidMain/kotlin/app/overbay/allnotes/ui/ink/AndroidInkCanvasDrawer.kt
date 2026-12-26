package app.overbay.allnotes.ui.ink

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.view.MotionEvent
import androidx.input.motionprediction.MotionEventPredictor
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

internal data class WetStrokeDelta(
    val isStartDot: Boolean,
    val startMidX: Float,
    val startMidY: Float,
    val prevPoint: InkPoint,
    val newPoints: List<InkPoint>,
    val tool: InkToolId,
    val colorToken: InkColorToken,
    val widthDp: Float,
    val isDark: Boolean,
    val density: Float,
    val contentWidthPx: Float
)

internal data class WetStrokeFrame(
    val realPoints: List<InkPoint>,
    val predictedPoints: List<InkPoint> = emptyList(),
    val tool: InkToolId,
    val colorToken: InkColorToken,
    val widthDp: Float,
    val isDark: Boolean,
    val density: Float,
    val contentWidthPx: Float
)

internal data class EraserCursorState(
    val xPx: Float,
    val yPx: Float,
    val radiusPx: Float,
    val isDark: Boolean
)

internal data class HoverCursorState(
    val xPx: Float,
    val yPx: Float,
    val tilt: Float,
    val orientation: Float,
    val distance: Float,
    val tool: InkToolId,
    val colorToken: InkColorToken,
    val widthDp: Float,
    val isDark: Boolean
)

/**
 * Native Android [Canvas] renderer for incremental front-buffered wet deltas, multi-buffered
 * wet-to-dry bridge frames, eraser cursor rings, and stylus hover preview rings.
 *
 * Each thread (front-buffer `HandlerThread`, multi-buffer `HandlerThread`, UI thread) MUST use
 * its own [AndroidInkCanvasDrawer] instance so mutable [Paint]/[Path] objects never race.
 */
internal class AndroidInkCanvasDrawer {
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val highlighterPath = Path()
    private val hoverRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    /**
     * Draws ONLY the newly arrived stroke delta directly onto the preserved single-buffered front
     * buffer without ever calling `PorterDuff.Mode.CLEAR`, eliminating scanout flicker while
     * preserving sub-frame front-buffer latency.
     */
    fun drawWetDelta(canvas: Canvas, delta: WetStrokeDelta) {
        if (delta.tool.isEraser) return
        val widthPx = delta.contentWidthPx.coerceAtLeast(1f)
        val density = delta.density.coerceAtLeast(1f)
        val baseWidthPx = delta.widthDp * density
        val argb = InkColorPalette.resolveArgb(delta.colorToken, delta.isDark)
        val baseRgb = argb and 0x00FFFFFF

        if (delta.isStartDot) {
            if (delta.tool == InkToolId.HIGHLIGHTER) return
            val pt = delta.prevPoint
            val style = InkBrushRenderer.computeSegmentStyle(delta.tool, baseWidthPx, pt, pt, 1f, 0f)
            fillPaint.color = ((style.alpha * 255f).toInt().coerceIn(0, 255) shl 24) or baseRgb
            canvas.drawCircle(pt.x * widthPx, pt.y * density, style.strokeWidthPx * 0.5f, fillPaint)
            return
        }

        if (delta.newPoints.isEmpty()) return

        if (delta.tool == InkToolId.HIGHLIGHTER) {
            highlighterPath.reset()
            var prevMidX = delta.startMidX
            var prevMidY = delta.startMidY
            var prevPt = delta.prevPoint
            highlighterPath.moveTo(prevMidX, prevMidY)
            for (i in delta.newPoints.indices) {
                val p1 = delta.newPoints[i]
                val x0 = prevPt.x * widthPx
                val y0 = prevPt.y * density
                val x1 = p1.x * widthPx
                val y1 = p1.y * density
                val nextMidX = (x0 + x1) * 0.5f
                val nextMidY = (y0 + y1) * 0.5f
                highlighterPath.quadTo(x0, y0, nextMidX, nextMidY)
                prevMidX = nextMidX
                prevMidY = nextMidY
                prevPt = p1
            }
            strokePaint.color = (0x4D shl 24) or baseRgb
            strokePaint.strokeWidth = baseWidthPx.coerceAtLeast(4f)
            strokePaint.strokeCap = Paint.Cap.BUTT
            canvas.drawPath(highlighterPath, strokePaint)
            strokePaint.strokeCap = Paint.Cap.ROUND
            return
        }

        var prevMidX = delta.startMidX
        var prevMidY = delta.startMidY
        var prevPt = delta.prevPoint
        for (i in delta.newPoints.indices) {
            val p1 = delta.newPoints[i]
            val x0 = prevPt.x * widthPx
            val y0 = prevPt.y * density
            val x1 = p1.x * widthPx
            val y1 = p1.y * density
            val nextMidX = (x0 + x1) * 0.5f
            val nextMidY = (y0 + y1) * 0.5f
            val dx = x1 - x0
            val dy = y1 - y0
            if (hypot(dx, dy) >= 0.01f) {
                val style = InkBrushRenderer.computeSegmentStyle(delta.tool, baseWidthPx, prevPt, p1, dx, dy)
                drawBrushSegment(
                    canvas = canvas,
                    tool = delta.tool,
                    baseWidthPx = baseWidthPx,
                    baseRgb = baseRgb,
                    style = style,
                    orientation = p1.orientation,
                    x0 = prevMidX,
                    y0 = prevMidY,
                    x1 = nextMidX,
                    y1 = nextMidY
                )
            }
            prevMidX = nextMidX
            prevMidY = nextMidY
            prevPt = p1
        }
    }

    fun drawWetFrame(canvas: Canvas, frame: WetStrokeFrame, clearCanvas: Boolean = true) {
        if (clearCanvas) {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        }
        val combined = if (frame.predictedPoints.isEmpty()) {
            frame.realPoints
        } else {
            ArrayList<InkPoint>(frame.realPoints.size + frame.predictedPoints.size).apply {
                addAll(frame.realPoints)
                addAll(frame.predictedPoints)
            }
        }
        if (combined.isEmpty()) return

        val widthPx = frame.contentWidthPx.coerceAtLeast(1f)
        val density = frame.density.coerceAtLeast(1f)
        val baseWidthPx = frame.widthDp * density

        if (frame.tool.isEraser) {
            val last = combined.last()
            drawEraserCursor(
                canvas,
                EraserCursorState(
                    xPx = last.x * widthPx,
                    yPx = last.y * density,
                    radiusPx = baseWidthPx * 0.55f,
                    isDark = frame.isDark
                ),
                density
            )
            return
        }

        val argb = InkColorPalette.resolveArgb(frame.colorToken, frame.isDark)
        val baseRgb = argb and 0x00FFFFFF

        if (combined.size == 1) {
            val pt = combined[0]
            val style = InkBrushRenderer.computeSegmentStyle(frame.tool, baseWidthPx, pt, pt, 1f, 0f)
            fillPaint.color = ((style.alpha * 255f).toInt().coerceIn(0, 255) shl 24) or baseRgb
            canvas.drawCircle(pt.x * widthPx, pt.y * density, style.strokeWidthPx * 0.5f, fillPaint)
            return
        }

        if (frame.tool == InkToolId.HIGHLIGHTER) {
            highlighterPath.reset()
            val x0 = combined[0].x * widthPx
            val y0 = combined[0].y * density
            highlighterPath.moveTo(x0, y0)
            for (i in 1 until combined.size) {
                val px = combined[i - 1].x * widthPx
                val py = combined[i - 1].y * density
                val cx = combined[i].x * widthPx
                val cy = combined[i].y * density
                highlighterPath.quadTo(px, py, (px + cx) * 0.5f, (py + cy) * 0.5f)
            }
            val last = combined.last()
            highlighterPath.lineTo(last.x * widthPx, last.y * density)
            strokePaint.color = (0x4D shl 24) or baseRgb
            strokePaint.strokeWidth = baseWidthPx.coerceAtLeast(4f)
            strokePaint.strokeCap = Paint.Cap.BUTT
            canvas.drawPath(highlighterPath, strokePaint)
            strokePaint.strokeCap = Paint.Cap.ROUND
            return
        }

        var prevMidX = combined[0].x * widthPx
        var prevMidY = combined[0].y * density
        for (i in 1 until combined.size) {
            val p0 = combined[i - 1]
            val p1 = combined[i]
            val x0 = p0.x * widthPx
            val y0 = p0.y * density
            val x1 = p1.x * widthPx
            val y1 = p1.y * density
            val nextMidX = if (i == combined.lastIndex) x1 else (x0 + x1) * 0.5f
            val nextMidY = if (i == combined.lastIndex) y1 else (y0 + y1) * 0.5f
            val dx = x1 - x0
            val dy = y1 - y0
            if (hypot(dx, dy) < 0.01f && i < combined.lastIndex) continue

            val style = InkBrushRenderer.computeSegmentStyle(frame.tool, baseWidthPx, p0, p1, dx, dy)
            drawBrushSegment(
                canvas = canvas,
                tool = frame.tool,
                baseWidthPx = baseWidthPx,
                baseRgb = baseRgb,
                style = style,
                orientation = p1.orientation,
                x0 = prevMidX,
                y0 = prevMidY,
                x1 = nextMidX,
                y1 = nextMidY
            )
            prevMidX = nextMidX
            prevMidY = nextMidY
        }
    }

    private fun drawBrushSegment(
        canvas: Canvas,
        tool: InkToolId,
        baseWidthPx: Float,
        baseRgb: Int,
        style: InkBrushRenderer.SegmentStyle,
        orientation: Float,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float
    ) {
        val segAlpha = (style.alpha * 255f).toInt().coerceIn(0, 255)
        strokePaint.strokeCap = Paint.Cap.ROUND
        if (tool == InkToolId.PENCIL && style.strokeWidthPx > baseWidthPx * 1.15f) {
            val shiftX = cos(orientation) * style.strokeWidthPx * 0.14f
            val shiftY = sin(orientation) * style.strokeWidthPx * 0.14f
            strokePaint.color = ((segAlpha * 0.72f).toInt().coerceIn(0, 255) shl 24) or baseRgb
            strokePaint.strokeWidth = style.strokeWidthPx
            canvas.drawLine(x0, y0, x1, y1, strokePaint)

            strokePaint.color = ((segAlpha * 0.55f).toInt().coerceIn(0, 255) shl 24) or baseRgb
            strokePaint.strokeWidth = style.strokeWidthPx * 0.6f
            canvas.drawLine(x0 + shiftX, y0 + shiftY, x1 + shiftX, y1 + shiftY, strokePaint)
        } else {
            strokePaint.color = (segAlpha shl 24) or baseRgb
            strokePaint.strokeWidth = style.strokeWidthPx
            canvas.drawLine(x0, y0, x1, y1, strokePaint)
        }
    }

    fun drawEraserCursor(canvas: Canvas, eraser: EraserCursorState, density: Float) {
        val ringRgb = if (eraser.isDark) 0xFF8A80 else 0xD32F2F
        fillPaint.color = (0x24 shl 24) or ringRgb
        canvas.drawCircle(eraser.xPx, eraser.yPx, eraser.radiusPx, fillPaint)
        hoverRingPaint.color = (0xAA shl 24) or ringRgb
        hoverRingPaint.strokeWidth = 1.6f * density
        canvas.drawCircle(eraser.xPx, eraser.yPx, eraser.radiusPx, hoverRingPaint)
    }

    fun drawHoverCursor(canvas: Canvas, hover: HoverCursorState, density: Float) {
        // Subtle fade with hover distance (closer to glass = crisper ring)
        val distanceFactor = (1f - (hover.distance / 24f).coerceIn(0f, 0.55f)).coerceIn(0.35f, 1f)
        val radiusPx = (hover.widthDp * density * 0.5f).coerceIn(4.5f * density, 26f * density)
        val argb = if (hover.tool.isEraser) {
            if (hover.isDark) 0xFFFF8A80.toInt() else 0xFFD32F2F.toInt()
        } else {
            InkColorPalette.resolveArgb(hover.colorToken, hover.isDark)
        }
        val rgb = argb and 0x00FFFFFF
        val ringAlpha = (0x99 * distanceFactor).toInt().coerceIn(40, 180)
        val fillAlpha = (0x22 * distanceFactor).toInt().coerceIn(10, 48)

        fillPaint.color = (fillAlpha shl 24) or rgb
        hoverRingPaint.color = (ringAlpha shl 24) or rgb
        hoverRingPaint.strokeWidth = 1.4f * density

        canvas.save()
        canvas.translate(hover.xPx, hover.yPx)
        // Tilt slightly elongates the hover nib ellipse along stylus azimuth
        val tiltSquash = (1f + (hover.tilt / 1.5708f).coerceIn(0f, 1f) * 0.55f)
        if (tiltSquash > 1.04f && !hover.tool.isEraser) {
            canvas.rotate(Math.toDegrees(hover.orientation.toDouble()).toFloat())
            canvas.scale(tiltSquash, 1f)
        }
        canvas.drawCircle(0f, 0f, radiusPx, fillPaint)
        canvas.drawCircle(0f, 0f, radiusPx, hoverRingPaint)
        canvas.restore()
    }
}

private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

internal fun MotionEvent.extractInkPoint(pointerIndex: Int, widthPx: Float, density: Float): InkPoint {
    val w = widthPx.coerceAtLeast(1f)
    val safeDensity = density.finiteOr(1f).coerceAtLeast(0.5f)
    return InkPoint(
        x = (getX(pointerIndex).finiteOr(0f) / w).coerceIn(-0.1f, 1.1f),
        y = getY(pointerIndex).finiteOr(0f) / safeDensity,
        pressure = getPressure(pointerIndex).finiteOr(0.5f).coerceIn(0f, 1f),
        tilt = getAxisValue(MotionEvent.AXIS_TILT, pointerIndex).finiteOr(0f).coerceAtLeast(0f),
        orientation = getOrientation(pointerIndex).finiteOr(0f)
    )
}

internal fun MotionEvent.extractHistoricalInkPoint(
    pointerIndex: Int,
    historyPos: Int,
    widthPx: Float,
    density: Float
): InkPoint {
    val w = widthPx.coerceAtLeast(1f)
    val safeDensity = density.finiteOr(1f).coerceAtLeast(0.5f)
    return InkPoint(
        x = (getHistoricalX(pointerIndex, historyPos).finiteOr(0f) / w).coerceIn(-0.1f, 1.1f),
        y = getHistoricalY(pointerIndex, historyPos).finiteOr(0f) / safeDensity,
        pressure = getHistoricalPressure(pointerIndex, historyPos).finiteOr(0.5f).coerceIn(0f, 1f),
        tilt = getHistoricalAxisValue(MotionEvent.AXIS_TILT, pointerIndex, historyPos).finiteOr(0f).coerceAtLeast(0f),
        orientation = getHistoricalOrientation(pointerIndex, historyPos).finiteOr(0f)
    )
}

internal fun MotionEventPredictor.extractPredictedInkPoints(
    activePointerId: Int,
    widthPx: Float,
    density: Float
): List<InkPoint> {
    val predicted = runCatching { predict() }.getOrNull() ?: return emptyList()
    return try {
        val idx = predicted.findPointerIndex(activePointerId).takeIf { it >= 0 } ?: 0
        val out = ArrayList<InkPoint>(predicted.historySize + 1)
        for (h in 0 until predicted.historySize) {
            out.add(predicted.extractHistoricalInkPoint(idx, h, widthPx, density))
        }
        out.add(predicted.extractInkPoint(idx, widthPx, density))
        out
    } finally {
        predicted.recycle()
    }
}
