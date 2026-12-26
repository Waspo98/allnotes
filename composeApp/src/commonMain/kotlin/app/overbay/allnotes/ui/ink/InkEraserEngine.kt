package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkEraserMode
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkPointCodec
import app.overbay.allnotes.model.InkStroke
import kotlin.math.hypot

/**
 * Stateless hit-testing and vector stroke erasing engine supporting both:
 * - [InkEraserMode.STROKE]: removes any stroke touched by the eraser path.
 * - [InkEraserMode.PRECISION]: splits intersected strokes around erased segments into
 *   clean surviving sub-strokes with fresh IDs.
 */
object InkEraserEngine {

    /**
     * Erases from [strokes] given [eraserPoints] in the same logical space (`x` normalized `0..1`,
     * `y` in `dp`). For page annotations, [strokeYOffsetDp] maps each stroke's `anchorBlockId`
     * to its current vertical offset in `dp` so hit testing aligns with live block layout.
     */
    fun applyEraser(
        strokes: List<InkStroke>,
        eraserPoints: List<InkPoint>,
        eraserRadiusDp: Float,
        contentWidthDp: Float,
        mode: InkEraserMode,
        nextStrokeId: () -> String,
        strokeYOffsetDp: (InkStroke) -> Float? = { 0f }
    ): List<InkStroke> {
        if (strokes.isEmpty() || eraserPoints.isEmpty()) return strokes
        val width = contentWidthDp.coerceAtLeast(100f)
        val radius = eraserRadiusDp.coerceAtLeast(4f)

        // Precompute eraser bounding box in dp space
        var eMinX = Float.POSITIVE_INFINITY
        var eMaxX = Float.NEGATIVE_INFINITY
        var eMinY = Float.POSITIVE_INFINITY
        var eMaxY = Float.NEGATIVE_INFINITY
        val eraserDp = ArrayList<Pair<Float, Float>>(eraserPoints.size)
        for (ep in eraserPoints) {
            val ex = ep.x * width
            val ey = ep.y
            eraserDp.add(ex to ey)
            if (ex < eMinX) eMinX = ex
            if (ex > eMaxX) eMaxX = ex
            if (ey < eMinY) eMinY = ey
            if (ey > eMaxY) eMaxY = ey
        }

        var changed = false
        val result = ArrayList<InkStroke>(strokes.size)

        for (stroke in strokes) {
            val yShift = strokeYOffsetDp(stroke)
            if (yShift == null) {
                // Anchor block is off-screen; preserve stroke untouched
                result.add(stroke)
                continue
            }
            val pts = stroke.decodePoints()
            if (pts.isEmpty()) continue
            val hitRadius = radius + stroke.widthDp * 0.5f

            // Fast AABB rejection
            var sMinX = Float.POSITIVE_INFINITY
            var sMaxX = Float.NEGATIVE_INFINITY
            var sMinY = Float.POSITIVE_INFINITY
            var sMaxY = Float.NEGATIVE_INFINITY
            for (pt in pts) {
                val sx = pt.x * width
                val sy = pt.y + yShift
                if (sx < sMinX) sMinX = sx
                if (sx > sMaxX) sMaxX = sx
                if (sy < sMinY) sMinY = sy
                if (sy > sMaxY) sMaxY = sy
            }
            if (sMaxX + hitRadius < eMinX || sMinX - hitRadius > eMaxX ||
                sMaxY + hitRadius < eMinY || sMinY - hitRadius > eMaxY
            ) {
                result.add(stroke)
                continue
            }

            when (mode) {
                InkEraserMode.STROKE -> {
                    val hit = strokeIntersectsEraser(pts, width, yShift, eraserDp, hitRadius)
                    if (hit) {
                        changed = true
                    } else {
                        result.add(stroke)
                    }
                }
                InkEraserMode.PRECISION -> {
                    val splitPieces = splitStrokeAroundEraser(pts, width, yShift, eraserDp, hitRadius)
                    if (splitPieces == null) {
                        result.add(stroke)
                    } else {
                        changed = true
                        for (piece in splitPieces) {
                            if (piece.isNotEmpty()) {
                                result.add(
                                    stroke.copy(
                                        id = nextStrokeId(),
                                        packedPoints = InkPointCodec.encode(piece)
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        return if (changed) result else strokes
    }

    private fun strokeIntersectsEraser(
        pts: List<InkPoint>,
        width: Float,
        yShift: Float,
        eraserDp: List<Pair<Float, Float>>,
        hitRadius: Float
    ): Boolean {
        if (pts.size == 1) {
            val px = pts[0].x * width
            val py = pts[0].y + yShift
            return pointHitsPolyline(px, py, eraserDp, hitRadius)
        }
        for (i in 0 until pts.lastIndex) {
            val ax = pts[i].x * width
            val ay = pts[i].y + yShift
            val bx = pts[i + 1].x * width
            val by = pts[i + 1].y + yShift
            if (segmentHitsPolyline(ax, ay, bx, by, eraserDp, hitRadius)) return true
        }
        return false
    }

    /**
     * Returns null if stroke was untouched; otherwise returns the list of surviving point runs
     * (possibly empty if the entire stroke was erased).
     */
    private fun splitStrokeAroundEraser(
        pts: List<InkPoint>,
        width: Float,
        yShift: Float,
        eraserDp: List<Pair<Float, Float>>,
        hitRadius: Float
    ): List<List<InkPoint>>? {
        if (pts.size == 1) {
            val px = pts[0].x * width
            val py = pts[0].y + yShift
            return if (pointHitsPolyline(px, py, eraserDp, hitRadius)) emptyList() else null
        }

        val erased = BooleanArray(pts.size)
        var anyErased = false
        for (i in pts.indices) {
            val px = pts[i].x * width
            val py = pts[i].y + yShift
            if (pointHitsPolyline(px, py, eraserDp, hitRadius)) {
                erased[i] = true
                anyErased = true
            }
        }
        // Also check segments whose endpoints weren't hit directly (fast swipe across long segment)
        val segmentCut = BooleanArray(pts.size - 1)
        for (i in 0 until pts.lastIndex) {
            if (!erased[i] && !erased[i + 1]) {
                val ax = pts[i].x * width
                val ay = pts[i].y + yShift
                val bx = pts[i + 1].x * width
                val by = pts[i + 1].y + yShift
                if (segmentHitsPolyline(ax, ay, bx, by, eraserDp, hitRadius)) {
                    segmentCut[i] = true
                    anyErased = true
                }
            }
        }
        if (!anyErased) return null

        val pieces = mutableListOf<List<InkPoint>>()
        var current = mutableListOf<InkPoint>()
        var anyPointKept = false

        fun flushCurrent() {
            if (current.size >= 2) {
                pieces.add(current)
            }
            current = mutableListOf()
        }

        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            val ax = a.x * width
            val ay = a.y + yShift
            val bx = b.x * width
            val by = b.y + yShift

            if (!erased[i] && !erased[i + 1] && !segmentCut[i]) {
                if (current.isEmpty()) current.add(a)
                current.add(b)
                anyPointKept = true
                continue
            }

            // Subdivide any segment touched by the eraser so RDP-simplified straight strokes
            // split cleanly at the eraser boundary rather than collapsing to 1-point stubs.
            val segLenDp = hypot(bx - ax, by - ay)
            val steps = (segLenDp / 2f).toInt().coerceIn(8, 128)
            var prevPt: InkPoint? = null
            var prevErased = erased[i]
            if (!erased[i]) {
                if (current.isEmpty()) current.add(a)
                prevPt = a
                anyPointKept = true
            } else {
                flushCurrent()
            }

            for (s in 1..steps) {
                val t = s.toFloat() / steps.toFloat()
                val sample = if (s == steps) b else interpolatePoint(a, b, t)
                val sx = sample.x * width
                val sy = sample.y + yShift
                val isErased = if (s == steps) erased[i + 1] else pointHitsPolyline(sx, sy, eraserDp, hitRadius)

                if (isErased) {
                    if (!prevErased && prevPt != null) {
                        val boundary = refineBoundary(prevPt, sample, insideStart = false, width, yShift, eraserDp, hitRadius)
                        if (current.isNotEmpty() && hypot((boundary.x - current.last().x) * width, boundary.y - current.last().y) > 0.05f) {
                            current.add(boundary)
                        }
                        flushCurrent()
                    }
                    prevErased = true
                    prevPt = sample
                } else {
                    anyPointKept = true
                    if (prevErased && prevPt != null) {
                        val boundary = refineBoundary(prevPt, sample, insideStart = true, width, yShift, eraserDp, hitRadius)
                        current.add(boundary)
                    }
                    if (current.isEmpty() || hypot((sample.x - current.last().x) * width, sample.y - current.last().y) > 0.25f || s == steps) {
                        current.add(sample)
                    }
                    prevErased = false
                    prevPt = sample
                }
            }
        }
        flushCurrent()

        if (!anyPointKept) return emptyList()
        return pieces
    }

    private fun interpolatePoint(a: InkPoint, b: InkPoint, t: Float): InkPoint = InkPoint(
        x = a.x + (b.x - a.x) * t,
        y = a.y + (b.y - a.y) * t,
        pressure = a.pressure + (b.pressure - a.pressure) * t,
        tilt = a.tilt + (b.tilt - a.tilt) * t,
        orientation = a.orientation + (b.orientation - a.orientation) * t
    )

    private fun refineBoundary(
        p0: InkPoint,
        p1: InkPoint,
        insideStart: Boolean,
        width: Float,
        yShift: Float,
        eraserDp: List<Pair<Float, Float>>,
        hitRadius: Float
    ): InkPoint {
        var lo = 0f
        var hi = 1f
        repeat(6) {
            val mid = (lo + hi) * 0.5f
            val mp = interpolatePoint(p0, p1, mid)
            val hit = pointHitsPolyline(mp.x * width, mp.y + yShift, eraserDp, hitRadius)
            if (hit == insideStart) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return interpolatePoint(p0, p1, if (insideStart) hi else lo)
    }

    private fun pointHitsPolyline(
        px: Float,
        py: Float,
        polyline: List<Pair<Float, Float>>,
        radius: Float
    ): Boolean {
        if (polyline.size == 1) {
            val (ex, ey) = polyline[0]
            return hypot(px - ex, py - ey) <= radius
        }
        for (i in 0 until polyline.lastIndex) {
            val (ax, ay) = polyline[i]
            val (bx, by) = polyline[i + 1]
            if (pointToSegmentDistance(px, py, ax, ay, bx, by) <= radius) return true
        }
        return false
    }

    private fun segmentHitsPolyline(
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float,
        polyline: List<Pair<Float, Float>>,
        radius: Float
    ): Boolean {
        if (polyline.size == 1) {
            val (ex, ey) = polyline[0]
            return pointToSegmentDistance(ex, ey, ax, ay, bx, by) <= radius
        }
        for (i in 0 until polyline.lastIndex) {
            val (cx, cy) = polyline[i]
            val (dx, dy) = polyline[i + 1]
            if (segmentsIntersect(ax, ay, bx, by, cx, cy, dx, dy)) return true
            if (pointToSegmentDistance(cx, cy, ax, ay, bx, by) <= radius) return true
            if (pointToSegmentDistance(dx, dy, ax, ay, bx, by) <= radius) return true
            if (pointToSegmentDistance(ax, ay, cx, cy, dx, dy) <= radius) return true
            if (pointToSegmentDistance(bx, by, cx, cy, dx, dy) <= radius) return true
        }
        return false
    }

    private fun pointToSegmentDistance(
        px: Float,
        py: Float,
        ax: Float,
        ay: Float,
        bx: Float,
        by: Float
    ): Float {
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun segmentsIntersect(
        ax: Float, ay: Float, bx: Float, by: Float,
        cx: Float, cy: Float, dx: Float, dy: Float
    ): Boolean {
        fun cross(ox: Float, oy: Float, px: Float, py: Float, qx: Float, qy: Float): Float =
            (px - ox) * (qy - oy) - (py - oy) * (qx - ox)
        val d1 = cross(ax, ay, bx, by, cx, cy)
        val d2 = cross(ax, ay, bx, by, dx, dy)
        val d3 = cross(cx, cy, dx, dy, ax, ay)
        val d4 = cross(cx, cy, dx, dy, bx, by)
        return ((d1 > 0f && d2 < 0f) || (d1 < 0f && d2 > 0f)) &&
            ((d3 > 0f && d4 < 0f) || (d3 < 0f && d4 > 0f))
    }
}
