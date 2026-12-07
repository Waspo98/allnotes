package app.overbay.allnotes.ui.ink

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import app.overbay.allnotes.model.DrawingBackgroundStyle
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkStroke
import app.overbay.allnotes.model.InkToolId
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Shared KMP brush physics & vector stroke renderer used by Compose Canvas across
 * Android (dry strokes + API 24-28 fallback), Windows Desktop, and Web (WasmJS).
 *
 * The identical width/alpha/tilt math in [computeSegmentStyle] is also used by Android's
 * front-buffered wet renderer so wet-to-dry handoff has zero visual pop.
 */
object InkBrushRenderer {
    private const val HALF_PI = (PI / 2.0).toFloat()

    data class SegmentStyle(
        val strokeWidthPx: Float,
        val alpha: Float,
        val isFlatChisel: Boolean = false,
        val chiselAngleRad: Float = 0f
    )

    fun computeSegmentStyle(
        tool: InkToolId,
        baseWidthPx: Float,
        p0: InkPoint,
        p1: InkPoint,
        dxPx: Float,
        dyPx: Float
    ): SegmentStyle {
        val avgPressure = ((p0.pressure + p1.pressure) * 0.5f).coerceIn(0.05f, 1f)
        val avgTilt = ((p0.tilt + p1.tilt) * 0.5f).coerceIn(0f, HALF_PI)
        val tiltRatio = (avgTilt / HALF_PI).coerceIn(0f, 1f)
        val avgOrient = p1.orientation

        return when (tool) {
            InkToolId.PEN -> {
                // Fountain / calligraphy nib: strong pressure responsiveness + directional tilt ribbon
                val pressureFactor = 0.42f + 1.05f * avgPressure
                val strokeAngle = atan2(dyPx, dxPx)
                val nibAngle = if (avgTilt > 0.08f) avgOrient else (PI.toFloat() * 0.25f)
                val angleDelta = abs(sin(strokeAngle - nibAngle))
                val calligraphyFactor = 1f + tiltRatio * (0.45f * angleDelta - 0.15f)
                SegmentStyle(
                    strokeWidthPx = (baseWidthPx * pressureFactor * calligraphyFactor).coerceAtLeast(1f),
                    alpha = (0.86f + 0.14f * avgPressure).coerceIn(0.82f, 1f)
                )
            }
            InkToolId.BALLPOINT -> {
                // Crisp uniform line with subtle pressure firmness
                val pressureFactor = 0.84f + 0.30f * avgPressure
                SegmentStyle(
                    strokeWidthPx = (baseWidthPx * pressureFactor).coerceAtLeast(1f),
                    alpha = (0.88f + 0.12f * avgPressure).coerceIn(0.85f, 1f)
                )
            }
            InkToolId.PENCIL -> {
                // Graphite shading: soft opacity + broad tilted shading edge when tilted past ~20°
                val tiltSpread = if (tiltRatio > 0.22f) 1f + ((tiltRatio - 0.22f) * 2.1f) else 1f
                val pressureWidth = 0.65f + 0.55f * avgPressure
                val graphiteAlpha = ((0.28f + 0.58f * avgPressure) * (1f - tiltRatio * 0.28f)).coerceIn(0.18f, 0.88f)
                SegmentStyle(
                    strokeWidthPx = (baseWidthPx * pressureWidth * tiltSpread).coerceAtLeast(1.1f),
                    alpha = graphiteAlpha
                )
            }
            InkToolId.HIGHLIGHTER -> {
                // Translucent chisel marker
                SegmentStyle(
                    strokeWidthPx = baseWidthPx.coerceAtLeast(4f),
                    alpha = 0.30f,
                    isFlatChisel = true,
                    chiselAngleRad = if (avgTilt > 0.1f) avgOrient else (PI.toFloat() * 0.15f)
                )
            }
            InkToolId.ERASER -> {
                SegmentStyle(
                    strokeWidthPx = baseWidthPx.coerceAtLeast(6f),
                    alpha = 0.35f
                )
            }
        }
    }

    fun DrawScope.drawPaperBackground(
        style: DrawingBackgroundStyle,
        lineColor: Color,
        spacingDp: Float = 24f
    ) {
        if (style == DrawingBackgroundStyle.BLANK) return
        val stepPx = (spacingDp * density).coerceAtLeast(12f)
        when (style) {
            DrawingBackgroundStyle.BLANK -> Unit
            DrawingBackgroundStyle.RULED -> {
                var y = stepPx
                while (y < size.height) {
                    drawLine(
                        color = lineColor,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1f * density
                    )
                    y += stepPx
                }
            }
            DrawingBackgroundStyle.GRID -> {
                var y = stepPx
                while (y < size.height) {
                    drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 0.85f * density)
                    y += stepPx
                }
                var x = stepPx
                while (x < size.width) {
                    drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 0.85f * density)
                    x += stepPx
                }
            }
            DrawingBackgroundStyle.DOTTED -> {
                val dotRadius = 1.15f * density
                var y = stepPx
                while (y < size.height) {
                    var x = stepPx
                    while (x < size.width) {
                        drawCircle(color = lineColor, radius = dotRadius, center = Offset(x, y))
                        x += stepPx
                    }
                    y += stepPx
                }
            }
        }
    }

    fun DrawScope.drawStroke(
        stroke: InkStroke,
        isDark: Boolean,
        contentWidthPx: Float,
        yOffsetPx: Float = 0f,
        decodedPoints: List<InkPoint>? = null
    ) {
        val points = decodedPoints ?: stroke.decodePoints()
        drawRawStroke(
            points = points,
            tool = stroke.tool,
            colorToken = stroke.color,
            widthDp = stroke.widthDp,
            isDark = isDark,
            contentWidthPx = contentWidthPx,
            yOffsetPx = yOffsetPx
        )
    }

    fun DrawScope.drawRawStroke(
        points: List<InkPoint>,
        tool: InkToolId,
        colorToken: InkColorToken,
        widthDp: Float,
        isDark: Boolean,
        contentWidthPx: Float,
        yOffsetPx: Float = 0f
    ) {
        if (points.isEmpty() || tool.isEraser) return
        val baseColor = InkColorPalette.resolve(colorToken, isDark)
        val baseWidthPx = widthDp * density
        val widthPx = contentWidthPx.coerceAtLeast(1f)

        fun toOffset(pt: InkPoint): Offset = Offset(pt.x * widthPx, pt.y * density + yOffsetPx)

        if (points.size == 1) {
            val pt = points[0]
            val style = computeSegmentStyle(tool, baseWidthPx, pt, pt, 1f, 0f)
            drawCircle(
                color = baseColor.copy(alpha = style.alpha),
                radius = style.strokeWidthPx * 0.5f,
                center = toOffset(pt)
            )
            return
        }

        if (tool == InkToolId.HIGHLIGHTER) {
            // Draw highlighter as a single continuous translucent path so segment joins don't double-darken
            val path = Path()
            val first = toOffset(points[0])
            path.moveTo(first.x, first.y)
            for (i in 1 until points.size) {
                val prev = toOffset(points[i - 1])
                val curr = toOffset(points[i])
                val mid = Offset((prev.x + curr.x) * 0.5f, (prev.y + curr.y) * 0.5f)
                path.quadraticTo(prev.x, prev.y, mid.x, mid.y)
            }
            val last = toOffset(points.last())
            path.lineTo(last.x, last.y)
            drawPath(
                path = path,
                color = baseColor.copy(alpha = 0.30f),
                style = Stroke(width = baseWidthPx.coerceAtLeast(4f), cap = StrokeCap.Butt, join = StrokeJoin.Round)
            )
            return
        }

        // Variable-width pressure/tilt midpoint segments for Pen, Ballpoint, and Pencil
        var prevMid = toOffset(points[0])
        for (i in 1 until points.size) {
            val p0 = points[i - 1]
            val p1 = points[i]
            val o0 = toOffset(p0)
            val o1 = toOffset(p1)
            val nextMid = if (i == points.lastIndex) o1 else Offset((o0.x + o1.x) * 0.5f, (o0.y + o1.y) * 0.5f)
            val dx = o1.x - o0.x
            val dy = o1.y - o0.y
            if (hypot(dx, dy) < 0.01f && i < points.lastIndex) continue
            val style = computeSegmentStyle(tool, baseWidthPx, p0, p1, dx, dy)
            val segColor = baseColor.copy(alpha = style.alpha)

            if (tool == InkToolId.PENCIL && style.strokeWidthPx > baseWidthPx * 1.15f) {
                // Tilted graphite shading: draw soft broad pass + subtle offset grain pass
                val angle = p1.orientation
                val grainShift = Offset(cos(angle) * style.strokeWidthPx * 0.14f, sin(angle) * style.strokeWidthPx * 0.14f)
                drawLine(
                    color = segColor.copy(alpha = segColor.alpha * 0.72f),
                    start = prevMid,
                    end = nextMid,
                    strokeWidth = style.strokeWidthPx,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = segColor.copy(alpha = segColor.alpha * 0.55f),
                    start = prevMid + grainShift,
                    end = nextMid + grainShift,
                    strokeWidth = style.strokeWidthPx * 0.6f,
                    cap = StrokeCap.Round
                )
            } else {
                drawLine(
                    color = segColor,
                    start = prevMid,
                    end = nextMid,
                    strokeWidth = style.strokeWidthPx,
                    cap = StrokeCap.Round
                )
            }
            prevMid = nextMid
        }
    }
}
