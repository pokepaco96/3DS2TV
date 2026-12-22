package com.threedstwo.tv.core

import com.threedstwo.tv.core.session.FramePacer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FramePacerTest {
    @Test fun tellsLateReportsFromLostOnes() {
        val p = FramePacer(timeoutNanos = 50)
        val late = p.onQueued(0)
        assertTrue(p.canDraw(50))
        p.onLatched(late)
        assertEquals(1, p.timedOutReports)
        assertEquals(1, p.lateReports)
        p.onQueued(100)
        assertTrue(p.canDraw(150)) // this one never comes
        p.onLatched(p.onQueued(160))
        assertEquals(2, p.timedOutReports)
        assertEquals(1, p.lateReports)
    }

    private val ms = 1_000_000L

    private class Outcome(val maxQueued: Int, val meanMs: Double, val p95Ms: Double, val shown: Int)

    /**
     * 0.1 ms simulation of the last stage: frames arrive every [arrivalMs], drawing takes 3 ms and the
     * compositor shows ONE queued buffer per 16.7 ms refresh, in order (SurfaceView + SurfaceFlinger).
     * [missEvery] makes it skip a refresh now and then. [pacer] null = post every frame at once (v0.1.0).
     */
    private fun simulate(pacer: FramePacer?, arrivalMs: Double, missEvery: Int = 0, seconds: Int = 10): Outcome {
        val step = 100_000L
        val refresh = 16_666_667L
        val queue = ArrayDeque<Pair<Long, Long>>() // token, arrival time of the content
        val latencies = mutableListOf<Double>()
        var newest = -1L; var drawnNewest = -1L
        var nextArrival = 0.0; var nextRefresh = 7 * ms; var refreshes = 0
        var drawEnds = -1L; var drawing = 0L to 0L; var maxQueued = 0
        var now = 0L
        while (now < seconds * 1000 * ms) {
            if (now >= nextArrival * ms) { newest = now; nextArrival += arrivalMs }
            if (now >= nextRefresh) {
                nextRefresh += refresh
                refreshes++
                if (missEvery == 0 || refreshes % missEvery != 0) queue.removeFirstOrNull()?.let { (token, arrived) ->
                    latencies += (now - arrived) / 1e6
                    pacer?.onLatched(token)
                }
            }
            if (drawEnds in 0..now && queue.size < 2) { // a third pending buffer would block the renderer
                queue.addLast(drawing)
                maxQueued = maxOf(maxQueued, queue.size)
                drawEnds = -1
            }
            if (drawEnds < 0 && newest > drawnNewest && pacer?.canDraw(now) != false) {
                drawing = (pacer?.onQueued(now) ?: 0L) to newest
                drawnNewest = newest
                drawEnds = now + 3 * ms
            }
            now += step
        }
        latencies.sort()
        return Outcome(maxQueued, latencies.average(), latencies[(latencies.size * 0.95).toInt()], latencies.size)
    }

    @Test fun neverMoreThanOneFrameWaitsEvenWhenBothScreensExceedTheRefreshRate() {
        val before = simulate(null, arrivalMs = 11.1) // top + bottom = 90 fps on a 60 Hz TV
        val after = simulate(FramePacer(), arrivalMs = 11.1)
        assertEquals(1, after.maxQueued)
        assertTrue("frames shown: ${after.shown}", after.shown >= 595) // still every refresh
        assertTrue("mean ${after.meanMs} ms", after.meanMs < 30)
        assertTrue("queueing cost ${before.meanMs} vs ${after.meanMs} ms", before.meanMs > after.meanMs + 15)
    }

    @Test fun aSingleScreenIsDrawnAsSoonAsItArrives() {
        val r = simulate(FramePacer(), arrivalMs = 20.0)
        assertEquals(500.0, r.shown.toDouble(), 3.0) // no frame skipped
        assertTrue("mean ${r.meanMs} ms", r.meanMs < 20)
    }

    @Test fun aMissedRefreshDoesNotLeaveLagBehind() {
        val r = simulate(FramePacer(), arrivalMs = 11.1, missEvery = 50)
        assertEquals(1, r.maxQueued)
        assertTrue("p95 ${r.p95Ms} ms", r.p95Ms < 45)
    }

    @Test fun lostCallbackOnlyDelaysOneTimeout() {
        val p = FramePacer(timeoutNanos = 50 * ms)
        assertTrue(p.canDraw(0))
        p.onQueued(0)
        assertFalse(p.canDraw(49 * ms))
        assertEquals(1 * ms, p.remainingNanos(49 * ms))
        assertTrue(p.canDraw(50 * ms))
        assertTrue(p.feedbackAlive)
    }

    @Test fun lateCallbackOfAnOlderFrameDoesNotReleaseTheCurrentOne() {
        val p = FramePacer(timeoutNanos = 50 * ms)
        val old = p.onQueued(0)
        assertTrue(p.canDraw(60 * ms))
        val current = p.onQueued(60 * ms)
        p.onLatched(old)
        assertFalse(p.canDraw(61 * ms))
        p.onLatched(current)
        assertTrue(p.canDraw(62 * ms))
    }

    @Test fun givesUpOnFeedbackThatNeverComesAndRetriesAfterReset() {
        val p = FramePacer(timeoutNanos = 50 * ms, maxTimeouts = 3)
        var t = 0L
        repeat(3) {
            assertTrue(p.feedbackAlive)
            p.onQueued(t)
            t += 50 * ms
            assertTrue(p.canDraw(t))
        }
        assertFalse(p.feedbackAlive)
        p.reset()
        assertTrue(p.feedbackAlive)
        assertTrue(p.canDraw(t))
    }

    @Test fun occasionalTimeoutsNeverDisableFeedback() {
        val p = FramePacer(timeoutNanos = 50 * ms, maxTimeouts = 3)
        var t = 0L
        repeat(20) {
            p.onQueued(t); t += 50 * ms; p.canDraw(t) // lost
            p.onLatched(p.onQueued(t)); t += 16 * ms // fine
        }
        assertTrue(p.feedbackAlive)
    }
}
