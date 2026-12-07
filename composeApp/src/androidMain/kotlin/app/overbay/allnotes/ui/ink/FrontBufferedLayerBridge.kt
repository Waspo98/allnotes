package app.overbay.allnotes.ui.ink

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.PorterDuff
import android.os.Build
import android.os.SystemClock
import android.view.SurfaceView
import android.view.View
import androidx.annotation.RequiresApi
import androidx.graphics.lowlatency.CanvasFrontBufferedRenderer
import androidx.graphics.surface.SurfaceControlCompat
import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId

/**
 * Pure thread-safe state machine tracking committed wet strokes awaiting Compose dry-canvas
 * confirmation and deferred multi-buffer clear requests while a new stroke or erase is active.
 */
internal class WetToDryBridgeState<T>(
    private val staleTimeoutMs: Long = 450L
) {
    private data class PendingEntry<T>(
        val frame: T,
        val dryKeyAtCommit: Any,
        val committedAtMs: Long
    )

    private val lock = Any()
    private val pending = ArrayList<PendingEntry<T>>(4)
    private var lastDryKey: Any = Unit
    private var needsClear: Boolean = false

    fun reset() = synchronized(lock) {
        pending.clear()
        needsClear = false
    }

    fun recordCommit(frame: T, nowMs: Long) = synchronized(lock) {
        pending.add(PendingEntry(frame = frame, dryKeyAtCommit = lastDryKey, committedAtMs = nowMs))
        needsClear = false
    }

    fun snapshotFrames(): List<T> = synchronized(lock) {
        if (pending.isEmpty()) emptyList() else pending.map { it.frame }
    }

    /** Records an updated dry stroke key; returns true if a Choreographer flush should be scheduled. */
    fun onDryKeyUpdated(dryKey: Any): Boolean = synchronized(lock) {
        if (dryKey == lastDryKey) return@synchronized false
        lastDryKey = dryKey
        needsClear || pending.any { it.dryKeyAtCommit != dryKey }
    }

    /** Removes entries superseded by [lastDryKey]; returns true if the multi-buffer should clear now. */
    fun flushConfirmed(isStrokeInProgress: Boolean): Boolean = synchronized(lock) {
        val key = lastDryKey
        val before = pending.size
        pending.removeAll { it.dryKeyAtCommit != key }
        val removedAny = pending.size != before
        if (!removedAny && !needsClear) return@synchronized false
        consumeClearIfIdleLocked(isStrokeInProgress)
    }

    /** Removes entries older than [staleTimeoutMs]; returns true if the multi-buffer should clear now. */
    fun purgeStale(nowMs: Long, isStrokeInProgress: Boolean): Boolean = synchronized(lock) {
        val before = pending.size
        pending.removeAll { nowMs - it.committedAtMs >= staleTimeoutMs }
        if (pending.size == before) return@synchronized false
        consumeClearIfIdleLocked(isStrokeInProgress)
    }

    /** Consumes any deferred clear once no stroke or eraser gesture is active. */
    fun consumeDeferredClear(isStrokeInProgress: Boolean): Boolean = synchronized(lock) {
        if (!needsClear) return@synchronized false
        consumeClearIfIdleLocked(isStrokeInProgress)
    }

    private fun consumeClearIfIdleLocked(isStrokeInProgress: Boolean): Boolean {
        return if (!isStrokeInProgress) {
            needsClear = false
            true
        } else {
            needsClear = true
            false
        }
    }
}

/**
 * Tracks midpoint continuity across incremental [WetStrokeDelta] batches for a single live stroke.
 */
internal class WetStrokeDeltaTracker {
    private var lastDrawnMidX: Float = 0f
    private var lastDrawnMidY: Float = 0f
    private var lastConfirmedPoint: InkPoint? = null

    fun begin(
        firstPoint: InkPoint,
        tool: InkToolId,
        colorToken: InkColorToken,
        widthDp: Float,
        isDark: Boolean,
        density: Float,
        contentWidthPx: Float
    ): WetStrokeDelta {
        lastConfirmedPoint = firstPoint
        lastDrawnMidX = firstPoint.x * contentWidthPx
        lastDrawnMidY = firstPoint.y * density
        return WetStrokeDelta(
            isStartDot = true,
            startMidX = lastDrawnMidX,
            startMidY = lastDrawnMidY,
            prevPoint = firstPoint,
            newPoints = emptyList(),
            tool = tool,
            colorToken = colorToken,
            widthDp = widthDp,
            isDark = isDark,
            density = density,
            contentWidthPx = contentWidthPx
        )
    }

    fun append(
        deltaPoints: List<InkPoint>,
        tool: InkToolId,
        colorToken: InkColorToken,
        widthDp: Float,
        isDark: Boolean,
        density: Float,
        contentWidthPx: Float
    ): WetStrokeDelta {
        val prevPt = lastConfirmedPoint ?: deltaPoints.first()
        val startX = lastDrawnMidX
        val startY = lastDrawnMidY
        var cursorPt = prevPt
        var nextMidX = startX
        var nextMidY = startY
        for (i in deltaPoints.indices) {
            val p1 = deltaPoints[i]
            nextMidX = (cursorPt.x + p1.x) * 0.5f * contentWidthPx
            nextMidY = (cursorPt.y + p1.y) * 0.5f * density
            cursorPt = p1
        }
        lastDrawnMidX = nextMidX
        lastDrawnMidY = nextMidY
        lastConfirmedPoint = cursorPt
        return WetStrokeDelta(
            isStartDot = false,
            startMidX = startX,
            startMidY = startY,
            prevPoint = prevPt,
            newPoints = deltaPoints,
            tool = tool,
            colorToken = colorToken,
            widthDp = widthDp,
            isDark = isDark,
            density = density,
            contentWidthPx = contentWidthPx
        )
    }

    fun clear() {
        lastConfirmedPoint = null
        lastDrawnMidX = 0f
        lastDrawnMidY = 0f
    }
}

/**
 * Owns Android's API 29+ [CanvasFrontBufferedRenderer] lifecycle and wet-to-dry handoff bridge:
 * - Front buffer draws strictly incremental [WetStrokeDelta] segments with zero `CLEAR` calls.
 * - Multi-buffered layer retains just-committed strokes until Compose confirms the updated dry
 *   stroke list has been rendered on screen, then clears cleanly on the next Choreographer frame
 *   only when no new front-buffered stroke or eraser gesture is in progress.
 */
internal class FrontBufferedLayerBridge(
    private val hostView: View,
    private val surfaceView: SurfaceView?,
    private val isStrokeInProgress: () -> Boolean
) {
    private val frontDrawer = AndroidInkCanvasDrawer()
    private val multiDrawer = AndroidInkCanvasDrawer()
    private val bridgeState = WetToDryBridgeState<WetStrokeFrame>(STALE_PENDING_TIMEOUT_MS)

    private var rendererRef: Any? = null // CanvasFrontBufferedRenderer<WetStrokeDelta> on API 29+
    private var pendingClearScheduled = false

    private val flushRunnable = Runnable {
        pendingClearScheduled = false
        if (bridgeState.flushConfirmed(isStrokeInProgress())) {
            clearMultiBufferNow()
        }
    }

    private val staleCleanupRunnable = Runnable {
        if (bridgeState.purgeStale(SystemClock.uptimeMillis(), isStrokeInProgress())) {
            clearMultiBufferNow()
        }
    }

    fun attach() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            attachQ()
        }
    }

    fun detach() {
        hostView.removeCallbacks(flushRunnable)
        hostView.removeCallbacks(staleCleanupRunnable)
        pendingClearScheduled = false
        bridgeState.reset()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            releaseQ()
        }
    }

    fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && activeRendererQ() != null

    fun renderDelta(delta: WetStrokeDelta): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val renderer = activeRendererQ() ?: return false
        renderer.renderFrontBufferedLayer(delta)
        return true
    }

    fun commitWithBridge(frame: WetStrokeFrame?): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val renderer = activeRendererQ() ?: return false
        if (frame != null) {
            bridgeState.recordCommit(frame, SystemClock.uptimeMillis())
            renderer.commit()
            hostView.removeCallbacks(staleCleanupRunnable)
            hostView.postDelayed(staleCleanupRunnable, STALE_PENDING_TIMEOUT_MS)
        } else {
            renderer.cancel()
            flushDeferredClearIfIdle()
        }
        return true
    }

    fun cancelActive() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val renderer = activeRendererQ() ?: return
        renderer.cancel()
        flushDeferredClearIfIdle()
    }

    fun flushDeferredClearIfIdle() {
        if (bridgeState.consumeDeferredClear(isStrokeInProgress())) {
            clearMultiBufferNow()
        }
    }

    fun onDryStrokesUpdated(dryStrokesKey: Any) {
        if (bridgeState.onDryKeyUpdated(dryStrokesKey) && !pendingClearScheduled) {
            pendingClearScheduled = true
            hostView.postOnAnimation(flushRunnable)
        }
    }

    private fun clearMultiBufferNow() {
        // Never invoke renderMultiBufferedLayer while a front-buffered stroke is active,
        // because CanvasFrontBufferedRenderer.renderMultiBufferedLayer() commits & clears the front buffer.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activeRendererQ()?.renderMultiBufferedLayer(emptyList())
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun attachQ() {
        val sv = surfaceView ?: return
        if (rendererRef != null) return
        val callback = object : CanvasFrontBufferedRenderer.Callback<WetStrokeDelta> {
            override fun onDrawFrontBufferedLayer(
                canvas: Canvas,
                bufferWidth: Int,
                bufferHeight: Int,
                param: WetStrokeDelta
            ) {
                frontDrawer.drawWetDelta(canvas, param)
            }

            override fun onDrawMultiBufferedLayer(
                canvas: Canvas,
                bufferWidth: Int,
                bufferHeight: Int,
                params: Collection<WetStrokeDelta>
            ) {
                canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                for (frame in bridgeState.snapshotFrames()) {
                    multiDrawer.drawWetFrame(canvas, frame, clearCanvas = false)
                }
            }

            override fun onFrontBufferedLayerRenderComplete(
                frontBufferedLayerSurfaceControl: SurfaceControlCompat,
                transaction: SurfaceControlCompat.Transaction
            ) = Unit
        }
        rendererRef = runCatching { CanvasFrontBufferedRenderer(sv, callback) }.getOrNull()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    @Suppress("UNCHECKED_CAST")
    private fun activeRendererQ(): CanvasFrontBufferedRenderer<WetStrokeDelta>? =
        (rendererRef as? CanvasFrontBufferedRenderer<WetStrokeDelta>)?.takeIf { it.isValid() }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun releaseQ() {
        @Suppress("UNCHECKED_CAST")
        val renderer = rendererRef as? CanvasFrontBufferedRenderer<WetStrokeDelta>
        rendererRef = null
        runCatching { renderer?.release(cancelPending = true) }
    }

    companion object {
        private const val STALE_PENDING_TIMEOUT_MS = 450L
    }
}
