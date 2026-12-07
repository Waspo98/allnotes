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

/**
 * Owns Android's API 29+ [CanvasFrontBufferedRenderer] lifecycle and wet-to-dry handoff bridge:
 * - Front buffer draws strictly incremental [WetStrokeDelta] segments with zero `CLEAR` calls.
 * - Multi-buffered layer retains just-committed strokes until Compose confirms the updated dry
 *   stroke list has been rendered on screen, then clears cleanly on the next Choreographer frame
 *   only when no new front-buffered stroke is in progress.
 */
internal class FrontBufferedLayerBridge(
    private val hostView: View,
    private val surfaceView: SurfaceView?,
    private val isStrokeInProgress: () -> Boolean
) {
    private data class PendingMultiBufferedStroke(
        val frame: WetStrokeFrame,
        val dryKeyAtCommit: Any,
        val committedAtMs: Long
    )

    private val frontDrawer = AndroidInkCanvasDrawer()
    private val multiDrawer = AndroidInkCanvasDrawer()
    private val pendingLock = Any()
    private val pendingStrokes = ArrayList<PendingMultiBufferedStroke>(4)

    private var rendererRef: Any? = null // CanvasFrontBufferedRenderer<WetStrokeDelta> on API 29+
    private var lastDryStrokesKey: Any = Unit
    private var pendingClearScheduled = false
    private var multiBufferNeedsClear = false

    private val flushRunnable = Runnable {
        pendingClearScheduled = false
        flushRenderedPendingIfIdle()
    }

    private val staleCleanupRunnable = Runnable {
        val now = SystemClock.uptimeMillis()
        val removed = synchronized(pendingLock) {
            val before = pendingStrokes.size
            pendingStrokes.removeAll { now - it.committedAtMs >= STALE_PENDING_TIMEOUT_MS }
            pendingStrokes.size != before
        }
        if (removed) {
            clearMultiBufferIfIdle()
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
        multiBufferNeedsClear = false
        synchronized(pendingLock) { pendingStrokes.clear() }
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
            synchronized(pendingLock) {
                pendingStrokes.add(
                    PendingMultiBufferedStroke(
                        frame = frame,
                        dryKeyAtCommit = lastDryStrokesKey,
                        committedAtMs = SystemClock.uptimeMillis()
                    )
                )
            }
            multiBufferNeedsClear = false
            renderer.commit()
            hostView.removeCallbacks(staleCleanupRunnable)
            hostView.postDelayed(staleCleanupRunnable, STALE_PENDING_TIMEOUT_MS)
        } else {
            renderer.cancel()
        }
        return true
    }

    fun cancelActive() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val renderer = activeRendererQ() ?: return
        renderer.cancel()
        if (multiBufferNeedsClear && !isStrokeInProgress()) {
            multiBufferNeedsClear = false
            renderer.renderMultiBufferedLayer(emptyList())
        }
    }

    fun onDryStrokesUpdated(dryStrokesKey: Any) {
        if (dryStrokesKey == lastDryStrokesKey) return
        lastDryStrokesKey = dryStrokesKey
        val hasMatched = synchronized(pendingLock) {
            pendingStrokes.any { it.dryKeyAtCommit != dryStrokesKey }
        }
        if (hasMatched && !pendingClearScheduled) {
            pendingClearScheduled = true
            hostView.postOnAnimation(flushRunnable)
        }
    }

    private fun flushRenderedPendingIfIdle() {
        val key = lastDryStrokesKey
        val removedAny = synchronized(pendingLock) {
            val before = pendingStrokes.size
            pendingStrokes.removeAll { it.dryKeyAtCommit != key }
            pendingStrokes.size != before
        }
        if (removedAny || multiBufferNeedsClear) {
            clearMultiBufferIfIdle()
        }
    }

    private fun clearMultiBufferIfIdle() {
        // Never invoke renderMultiBufferedLayer while a front-buffered stroke is active,
        // because CanvasFrontBufferedRenderer.renderMultiBufferedLayer() commits & clears the front buffer.
        if (!isStrokeInProgress() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            multiBufferNeedsClear = false
            activeRendererQ()?.renderMultiBufferedLayer(emptyList())
        } else {
            multiBufferNeedsClear = true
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
                val snapshots = synchronized(pendingLock) {
                    if (pendingStrokes.isEmpty()) emptyList()
                    else pendingStrokes.map { it.frame }
                }
                for (frame in snapshots) {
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
