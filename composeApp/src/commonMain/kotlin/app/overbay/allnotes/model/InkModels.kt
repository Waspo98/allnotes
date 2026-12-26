package app.overbay.allnotes.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable

/**
 * Drawing and erasing tools supported across Android (front-buffered hardware stylus),
 * Windows Desktop, and Web (WasmJS).
 *
 * [prefKey] is persisted to Android's default SharedPreferences (`"active_tool"`) on every
 * tool switch so external per-tool writing haptics hooks can read the active nib directly.
 */
@Serializable
enum class InkToolId(
    val prefKey: String,
    val label: String,
    val defaultWidthDp: Float,
    val minWidthDp: Float,
    val maxWidthDp: Float
) {
    PEN("pen", "Pen", 3.5f, 1.2f, 12f),
    BALLPOINT("ballpoint", "Ballpoint", 2.4f, 1.0f, 8f),
    PENCIL("pencil", "Pencil", 3.2f, 1.2f, 12f),
    HIGHLIGHTER("highlighter", "Highlighter", 18f, 10f, 36f),
    ERASER("eraser", "Eraser", 18f, 8f, 44f);

    val isEraser: Boolean get() = this == ERASER
}

@Serializable
enum class InkEraserMode(val label: String) {
    STROKE("Whole stroke"),
    PRECISION("Precision")
}

/**
 * Semantic theme-adaptive ink colors. [AUTO_INK] flips dark ↔ off-white between Light and Dark
 * mode, while accent colors adjust luminance so drawings remain crisp in both themes.
 */
@Serializable
enum class InkColorToken(val label: String) {
    AUTO_INK("Auto Ink"),
    INDIGO("Indigo"),
    CRIMSON("Crimson"),
    EMERALD("Emerald"),
    AMBER("Amber"),
    VIOLET("Violet"),
    SKY("Sky"),
    SLATE("Slate")
}

@Serializable
enum class DrawingBackgroundStyle(val label: String) {
    BLANK("Blank"),
    RULED("Ruled"),
    GRID("Grid"),
    DOTTED("Dotted")
}

/**
 * Single captured stylus/pointer sample in logical document units:
 * - [x]: normalized horizontal coordinate (`0f..1f` across content width)
 * - [y]: vertical coordinate in `dp` (relative to drawing block top, or anchor block top for page annotations)
 * - [pressure]: normalized `0f..1f` hardware pressure
 * - [tilt]: radians `0f..(π/2)` from surface normal
 * - [orientation]: azimuth radians `-π..π`
 */
data class InkPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 0.5f,
    val tilt: Float = 0f,
    val orientation: Float = 0f
)

/**
 * Persisted vector stroke synced across Android, Desktop, and Web inside either an inline
 * [DocumentBlock.Drawing] or [NotePage.annotations].
 *
 * Points are stored in [packedPoints] via [InkPointCodec] (RDP-simplified + quantized delta-encoded)
 * to keep 240Hz digitizer strokes compact in SQLite and `/api/v1/sync` snapshots.
 */
@Serializable
data class InkStroke(
    val id: String,
    val tool: InkToolId,
    val color: InkColorToken = InkColorToken.AUTO_INK,
    val widthDp: Float = tool.defaultWidthDp,
    val anchorBlockId: String? = null,
    val packedPoints: String = ""
) {
    fun decodePoints(): List<InkPoint> = InkPointCodec.decode(packedPoints)
}

/**
 * Compact quantized delta-encoding and Ramer-Douglas-Peucker simplification for [InkPoint] streams.
 *
 * Format (`v1:` prefix):
 * - First point: `xQ,yQ,pQ,tQ,oQ`
 * - Subsequent points separated by `;`: `dxQ,dyQ,dpQ,dtQ,doQ` (signed integer deltas)
 *
 * Quantization scales:
 * - `x`: 10,000 units per full content width (sub-pixel precision on 4K displays)
 * - `y`: 10 units per `dp` (0.1dp precision)
 * - `pressure`: 0..255
 * - `tilt`: 0..255 across `0..(π/2)`
 * - `orientation`: 0..255 across `-π..π`
 */
object InkPointCodec {
    private const val VERSION_PREFIX = "v1:"
    private const val X_SCALE = 10_000f
    private const val Y_SCALE = 10f
    private const val HALF_PI = (PI / 2.0).toFloat()
    private const val TWO_PI = (PI * 2.0).toFloat()
    private const val PI_F = PI.toFloat()

    const val PAGE_HEADER_ANCHOR_ID = "__page_header__"

    private fun Float.finiteOr(fallback: Float): Float = if (isFinite()) this else fallback

    fun encode(points: List<InkPoint>): String {
        if (points.isEmpty()) return ""
        val sb = StringBuilder(VERSION_PREFIX.length + points.size * 18)
        sb.append(VERSION_PREFIX)
        var prevX = 0
        var prevY = 0
        var prevP = 0
        var prevT = 0
        var prevO = 0
        for (i in points.indices) {
            val pt = points[i]
            val sx = pt.x.finiteOr(0f).coerceIn(-0.25f, 1.25f)
            val sy = pt.y.finiteOr(0f).coerceIn(-20_000f, 50_000f)
            val sp = pt.pressure.finiteOr(0.5f).coerceIn(0f, 1f)
            val st = pt.tilt.finiteOr(0f).coerceIn(0f, HALF_PI)
            val so = pt.orientation.finiteOr(0f)
            val qx = (sx * X_SCALE).roundToInt()
            val qy = (sy * Y_SCALE).roundToInt()
            val qp = (sp * 255f).roundToInt()
            val qt = ((st / HALF_PI) * 255f).roundToInt()
            val normOrient = (((so + PI_F) % TWO_PI) + TWO_PI) % TWO_PI
            val qo = ((normOrient / TWO_PI) * 255f).roundToInt().coerceIn(0, 255)
            if (i > 0) sb.append(';')
            if (i == 0) {
                sb.append(qx).append(',').append(qy).append(',').append(qp).append(',').append(qt).append(',').append(qo)
            } else {
                sb.append(qx - prevX).append(',')
                    .append(qy - prevY).append(',')
                    .append(qp - prevP).append(',')
                    .append(qt - prevT).append(',')
                    .append(qo - prevO)
            }
            prevX = qx
            prevY = qy
            prevP = qp
            prevT = qt
            prevO = qo
        }
        return sb.toString()
    }

    fun decode(packed: String): List<InkPoint> {
        if (packed.isBlank()) return emptyList()
        val body = if (packed.startsWith(VERSION_PREFIX)) packed.substring(VERSION_PREFIX.length) else packed
        if (body.isEmpty()) return emptyList()
        val tokens = body.split(';')
        val out = ArrayList<InkPoint>(tokens.size)
        var accX = 0
        var accY = 0
        var accP = 0
        var accT = 0
        var accO = 0
        for (i in tokens.indices) {
            val parts = tokens[i].split(',')
            if (parts.size < 2) continue
            val dx = parts[0].toIntOrNull() ?: continue
            val dy = parts[1].toIntOrNull() ?: continue
            val dp = parts.getOrNull(2)?.toIntOrNull() ?: if (i == 0) 128 else 0
            val dt = parts.getOrNull(3)?.toIntOrNull() ?: 0
            val dOrient = parts.getOrNull(4)?.toIntOrNull() ?: 0
            if (i == 0) {
                accX = dx
                accY = dy
                accP = dp
                accT = dt
                accO = dOrient
            } else {
                accX += dx
                accY += dy
                accP += dp
                accT += dt
                accO += dOrient
            }
            out.add(
                InkPoint(
                    x = accX / X_SCALE,
                    y = accY / Y_SCALE,
                    pressure = (accP.coerceIn(0, 255)) / 255f,
                    tilt = ((accT.coerceIn(0, 255)) / 255f) * HALF_PI,
                    orientation = ((accO.coerceIn(0, 255)) / 255f) * TWO_PI - PI_F
                )
            )
        }
        return out
    }

    /**
     * Simplifies raw high-frequency digitizer points using Ramer-Douglas-Peucker in display `dp`
     * space while preserving sharp pressure/tilt inflections so brush tapering stays faithful.
     */
    fun simplify(
        points: List<InkPoint>,
        contentWidthDp: Float,
        epsilonDp: Float = 0.65f,
        pressureEpsilon: Float = 0.08f
    ): List<InkPoint> {
        if (points.size <= 2) return points
        val width = contentWidthDp.coerceAtLeast(100f)
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true

        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.addLast(0 to points.lastIndex)

        while (stack.isNotEmpty()) {
            val (start, end) = stack.removeLast()
            if (end - start <= 1) continue

            val a = points[start]
            val b = points[end]
            val ax = a.x * width
            val ay = a.y
            val bx = b.x * width
            val by = b.y
            val dx = bx - ax
            val dy = by - ay
            val segLen = hypot(dx, dy)

            var maxScore = 0f
            var splitIdx = -1
            for (i in (start + 1) until end) {
                val p = points[i]
                val px = p.x * width
                val py = p.y
                val spatialDist = if (segLen < 1e-4f) {
                    hypot(px - ax, py - ay)
                } else {
                    abs(dy * px - dx * py + bx * ay - by * ax) / segLen
                }
                val t = if (segLen < 1e-4f) {
                    (i - start).toFloat() / (end - start).toFloat()
                } else {
                    (((px - ax) * dx + (py - ay) * dy) / (segLen * segLen)).coerceIn(0f, 1f)
                }
                val interpPressure = a.pressure + (b.pressure - a.pressure) * t
                val pressureDiff = abs(p.pressure - interpPressure)
                val pressureScore = if (pressureDiff > pressureEpsilon) {
                    (pressureDiff / pressureEpsilon) * epsilonDp
                } else 0f
                val score = maxOf(spatialDist, pressureScore)
                if (score > maxScore) {
                    maxScore = score
                    splitIdx = i
                }
            }

            if (maxScore > epsilonDp && splitIdx > start) {
                keep[splitIdx] = true
                stack.addLast(start to splitIdx)
                stack.addLast(splitIdx to end)
            }
        }

        return buildList(points.size) {
            for (i in points.indices) {
                if (keep[i]) add(points[i])
            }
        }
    }
}
