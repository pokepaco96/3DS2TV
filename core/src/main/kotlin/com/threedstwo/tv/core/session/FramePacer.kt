package com.threedstwo.tv.core.session

/**
 * Closed-loop pacing: at most ONE drawn frame may be waiting for the system compositor.
 *
 * A SurfaceView shows every posted buffer, in order, for at least one refresh. Posting faster than the
 * TV refreshes (top 60 fps + bottom 30 fps on a 60 Hz TV) therefore fills its queue and every later
 * frame is shown 2-3 refreshes late, forever. So we post the next frame only after the compositor has
 * taken ("latched") the previous one; whatever arrives meanwhile replaces the content still to be
 * drawn. With one screen below the refresh rate frames are drawn the moment they arrive.
 *
 * Android-free so it can be tested against a simulated compositor. Thread-safe.
 */
class FramePacer(
    /** A callback later than this is considered lost (hidden surface, output change...). */
    private val timeoutNanos: Long = 50_000_000L,
    private val maxTimeouts: Int = 5,
) {
    /** False once [maxTimeouts] callbacks in a row were lost: the caller must pace some other way. */
    @get:Synchronized var feedbackAlive = true
        private set
    /** Times a report did not come within [timeoutNanos], and how many of those came later (compositor stalled). */
    @get:Synchronized var timedOutReports = 0L
        private set
    @get:Synchronized var lateReports = 0L
        private set
    private var timedOutToken = -1L
    private var lastToken = 0L
    private var queuedAt = 0L
    private var waiting = false
    private var timeouts = 0

    @Synchronized fun canDraw(nowNanos: Long): Boolean {
        if (!waiting) return true
        if (nowNanos - queuedAt < timeoutNanos) return false
        waiting = false
        timedOutReports++
        timedOutToken = lastToken
        if (++timeouts >= maxTimeouts) feedbackAlive = false
        return true
    }

    /** Time until [canDraw] stops waiting for a lost callback. */
    @Synchronized fun remainingNanos(nowNanos: Long): Long =
        if (waiting) (queuedAt + timeoutNanos - nowNanos).coerceAtLeast(0) else 0

    /** Call right before posting a frame; pass the returned token to [onLatched]. */
    @Synchronized fun onQueued(nowNanos: Long): Long {
        waiting = true
        queuedAt = nowNanos
        return ++lastToken
    }

    @Synchronized fun onLatched(token: Long) {
        timeouts = 0
        if (token == timedOutToken) lateReports++
        if (token == lastToken) waiting = false
    }

    /** New surface: nothing is queued and feedback gets another chance. */
    @Synchronized fun reset() {
        waiting = false
        timeouts = 0
        feedbackAlive = true
    }
}
