package app.overbay.allnotes.ui.ink

import app.overbay.allnotes.model.InkColorToken
import app.overbay.allnotes.model.InkPoint
import app.overbay.allnotes.model.InkToolId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FrontBufferedLayerBridgeStateTest {

    @Test
    fun deferredClearFlushesAfterEraserFinishesWithoutGhostStroke() {
        val state = WetToDryBridgeState<String>(staleTimeoutMs = 450L)
        state.onDryKeyUpdated("k0")
        state.recordCommit("stroke-1", nowMs = 100L)
        assertEquals(listOf("stroke-1"), state.snapshotFrames())

        // Compose updates dry strokes to k1; flush should be scheduled
        assertTrue(state.onDryKeyUpdated("k1"))

        // Choreographer flush runs while an eraser gesture is active -> pending cleared, multi-buffer clear deferred
        assertFalse(state.flushConfirmed(isStrokeInProgress = true))
        assertEquals(emptyList(), state.snapshotFrames())

        // Even if the eraser deletes the stroke and dry key advances to k2, deferred clear keeps flush schedulable
        assertTrue(state.onDryKeyUpdated("k2"))

        // When eraser lifts, consumeDeferredClear fires once and clears the multi-buffer
        assertTrue(state.consumeDeferredClear(isStrokeInProgress = false))
        assertFalse(state.consumeDeferredClear(isStrokeInProgress = false))
    }

    @Test
    fun staleCommitPurgesAndDefersWhenBusy() {
        val state = WetToDryBridgeState<String>(staleTimeoutMs = 450L)
        state.onDryKeyUpdated("k0")
        state.recordCommit("orphan-stroke", nowMs = 100L)

        // Not stale yet
        assertFalse(state.purgeStale(nowMs = 400L, isStrokeInProgress = false))
        assertEquals(listOf("orphan-stroke"), state.snapshotFrames())

        // Stale while another gesture is active -> removes entry and defers clear
        assertFalse(state.purgeStale(nowMs = 600L, isStrokeInProgress = true))
        assertEquals(emptyList(), state.snapshotFrames())

        // Cleared once idle
        assertTrue(state.consumeDeferredClear(isStrokeInProgress = false))
    }

    @Test
    fun wetStrokeDeltaTrackerPreservesMidpointContinuity() {
        val tracker = WetStrokeDeltaTracker()
        val p0 = InkPoint(x = 0.1f, y = 10f)
        val p1 = InkPoint(x = 0.3f, y = 20f)
        val p2 = InkPoint(x = 0.5f, y = 30f)

        val start = tracker.begin(
            firstPoint = p0,
            tool = InkToolId.PEN,
            colorToken = InkColorToken.AUTO_INK,
            widthDp = 3f,
            isDark = false,
            density = 2f,
            contentWidthPx = 100f
        )
        assertTrue(start.isStartDot)
        assertEquals(10f, start.startMidX, 0.01f)
        assertEquals(20f, start.startMidY, 0.01f)

        val move1 = tracker.append(
            deltaPoints = listOf(p1),
            tool = InkToolId.PEN,
            colorToken = InkColorToken.AUTO_INK,
            widthDp = 3f,
            isDark = false,
            density = 2f,
            contentWidthPx = 100f
        )
        assertFalse(move1.isStartDot)
        assertEquals(10f, move1.startMidX, 0.01f)
        assertEquals(20f, move1.startMidY, 0.01f)
        assertEquals(p0, move1.prevPoint)

        // Next batch must start exactly at midpoint(p0, p1) = (20px, 30px)
        val move2 = tracker.append(
            deltaPoints = listOf(p2),
            tool = InkToolId.PEN,
            colorToken = InkColorToken.AUTO_INK,
            widthDp = 3f,
            isDark = false,
            density = 2f,
            contentWidthPx = 100f
        )
        assertEquals(20f, move2.startMidX, 0.01f)
        assertEquals(30f, move2.startMidY, 0.01f)
        assertEquals(p1, move2.prevPoint)
    }
}
