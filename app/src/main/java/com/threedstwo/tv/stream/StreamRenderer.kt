package com.threedstwo.tv.stream

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.threedstwo.tv.AppLog
import com.threedstwo.tv.SessionProbe
import com.threedstwo.tv.core.layout.LayoutSettings
import com.threedstwo.tv.core.layout.Placement
import com.threedstwo.tv.core.layout.ScreenLayout
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.session.FramePacer
import com.threedstwo.tv.core.session.WindowStats
import com.threedstwo.tv.core.settings.RenderSyncMode

/**
 * Render thread drawing the latest decoded screens on a SurfaceView with the GPU
 * (lockHardwareCanvas on API 26+, software canvas before).
 *
 * The compositor shows EVERY buffer posted to a SurfaceView, in order, one per refresh. Posting each
 * screen as soon as it is decoded exceeds 60 buffers/s with both screens on, fills that queue and adds
 * 2-3 refreshes of lag that no in-app timer sees. Hence we never draw while another frame is still
 * waiting to be shown ([FramePacer]), in either mode:
 *  - [RenderSyncMode.IMMEDIATE]: draw as soon as a frame is decoded.
 *  - [RenderSyncMode.VSYNC_LOW_LATENCY]: draw on Choreographer ticks, both screens together.
 * The compositor reports each frame it takes on Android 14+ (Chromecast con Google TV). Older versions
 * have no such report, so IMMEDIATE paces two screens by vsync there.
 */
class StreamRenderer(private val buffers: ScreenBuffers) : SurfaceHolder.Callback {
    @Volatile private var holder: SurfaceHolder? = null
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile var layout: LayoutSettings = LayoutSettings()
        set(v) { field = v; recompute() }
    @Volatile var smooth = false
        set(v) { field = v; requestRender() }
    @Volatile var syncMode: RenderSyncMode = RenderSyncMode.IMMEDIATE
        set(v) { field = v; requestRender() }
    /** Touch cursor in native bottom-screen coords, or null when hidden. */
    @Volatile var cursor: Pair<Float, Float>? = null
        set(v) { field = v; requestRender() }
    @Volatile var cursorPressed = false
        set(v) {
            if (field != v) {
                field = v
                requestRender()
            }
        }

    @Volatile var placements: List<Placement> = emptyList()
        private set

    private val signal = Object()
    /** Held while drawing on the surface; surfaceDestroyed waits on it. Separate from buffers.lock so the decoder never waits for vsync. */
    private val surfaceLock = Object()
    private val drawBmp = arrayOfNulls<android.graphics.Bitmap>(Screen.entries.size)
    private val drawInfo = arrayOfNulls<com.threedstwo.tv.core.ntr.VideoFrameInfo>(Screen.entries.size)
    private var dirty = true
    private var frameScheduled = false
    @Volatile private var running = false
    private var handlerThread: HandlerThread? = null
    @Volatile private var renderHandler: Handler? = null
    private var choreographer: Choreographer? = null
    @Volatile private var surfaceView: SurfaceView? = null
    private val pacer = FramePacer()
    /** A draw was due but the previous frame was still waiting (render thread only). */
    private var overdue = false

    @Volatile var presentedFrames = 0L
        private set
    val timedOutLatchReports get() = pacer.timedOutReports
    val lateLatchReports get() = pacer.lateReports
    /** Last packet of a frame -> taken by the compositor ([latencyIsMeasured]) or just posted to it. */
    val receiveToDisplayMs = WindowStats(240)
    /** True if [receiveToDisplayMs] includes the time queued in the system compositor (Android 14+). */
    @Volatile var latencyIsMeasured = false
        private set
    /** Time the render thread spends recording and handing over one frame. */
    val drawMs = WindowStats(240)

    private var softwareFallbackLogged = false
    private val values = FloatArray(9)
    /** Per-screen matrix cache: recomputed only when the placement or the bitmap size changes (no per-frame allocation). */
    private val matrices = Array(Screen.entries.size) { Matrix() }
    private val matPlacement = arrayOfNulls<Placement>(Screen.entries.size)
    private val matW = IntArray(Screen.entries.size)
    private val matH = IntArray(Screen.entries.size)
    private val paint = Paint()
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.WHITE
    }
    private val cursorFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC38BDF8.toInt() }

    private val vsyncCallback = Choreographer.FrameCallback { performRender() }

    private val scheduleRunnable = Runnable {
        if (!running) {
            synchronized(signal) { frameScheduled = false }
            return@Runnable
        }
        val ch = choreographer
        if (ch != null && alignToVsync()) {
            ch.postFrameCallback(vsyncCallback)
        } else {
            performRender()
        }
    }

    private val retryRunnable = Runnable { scheduleIfDirty() }

    init {
        buffers.listener = { requestRender() }
    }

    fun attach(view: SurfaceView) {
        surfaceView = view
        view.holder.addCallback(this)
    }

    private fun canTrackLatch() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && surfaceView != null

    /** Whether the compositor really tells us when it takes each frame. */
    private fun hasFeedback() = canTrackLatch() && pacer.feedbackAlive && !SessionProbe.ignoreLatchReports

    private fun alignToVsync() = when {
        syncMode == RenderSyncMode.VSYNC_LOW_LATENCY -> true
        hasFeedback() -> false
        // Blind: one 3DS screen (59.8 fps) cannot outrun a 60 Hz TV, two together do.
        else -> placements.size > 1
    }

    fun start() {
        synchronized(signal) {
            if (running) return
            running = true
            dirty = true
            frameScheduled = false
        }
        val ht = HandlerThread("renderer", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        val h = Handler(ht.looper)
        handlerThread = ht
        renderHandler = h
        h.post {
            choreographer = try {
                Choreographer.getInstance()
            } catch (_: Throwable) {
                null
            }
            requestRender()
        }
    }

    fun stop() {
        val h = renderHandler
        val ht = handlerThread
        synchronized(signal) {
            running = false
            frameScheduled = false
        }
        h?.post {
            try {
                choreographer?.removeFrameCallback(vsyncCallback)
            } catch (_: Throwable) {
            }
            choreographer = null
        }
        ht?.quitSafely()
        try {
            ht?.join(1000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        handlerThread = null
        renderHandler = null
    }

    fun requestRender() {
        val h: Handler
        synchronized(signal) {
            dirty = true
            if (!running || frameScheduled) return
            h = renderHandler ?: return
            frameScheduled = true
        }
        h.post(scheduleRunnable)
    }

    private fun performRender() {
        var waitNanos = -1L
        synchronized(signal) {
            frameScheduled = false
            if (!running || !dirty) return
            val now = System.nanoTime()
            if (hasFeedback() && !pacer.canDraw(now)) waitNanos = pacer.remainingNanos(now) else dirty = false
        }
        overdue = waitNanos >= 0
        if (overdue) {
            // Still dirty: onFrameLatched() draws the newest content. The timer only covers a lost report.
            renderHandler?.let {
                it.removeCallbacks(retryRunnable)
                it.postDelayed(retryRunnable, waitNanos / 1_000_000 + 1)
            }
            return
        }
        drawOnce()
        scheduleIfDirty()
    }

    /** Schedules a draw if content arrived that is not on its way to the screen yet. */
    private fun scheduleIfDirty() {
        val h: Handler?
        synchronized(signal) {
            if (running && dirty && !frameScheduled) {
                h = renderHandler
                if (h != null) frameScheduled = true
            } else {
                h = null
            }
        }
        h?.post(scheduleRunnable)
    }

    private fun recompute() {
        placements = ScreenLayout.compute(width, height, layout)
        requestRender()
    }

    fun placementFor(screen: Screen) = placements.firstOrNull { it.screen == screen }

    override fun surfaceCreated(h: SurfaceHolder) {
        pacer.reset()
        holder = h
        hintRefreshRate(h)
        requestRender()
    }

    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) {
        holder = h
        width = w
        height = hgt
        hintRefreshRate(h)
        AppLog.i("Superficie ${w}x$hgt")
        recompute()
    }

    override fun surfaceDestroyed(h: SurfaceHolder) {
        // Block until the render thread is done with this surface.
        synchronized(surfaceLock) { holder = null }
    }

    private fun hintRefreshRate(h: SurfaceHolder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                h.surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            } catch (_: Throwable) {
            }
        }
    }

    private fun drawOnce() {
        val drawStart = System.nanoTime()
        synchronized(surfaceLock) {
            val h = holder ?: return
            // This only starts recording: HWUI dequeues the buffer after unlockCanvasAndPost(), so a full
            // queue would block there, with the content already chosen. The pacer keeps it from filling.
            val canvas: Canvas = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) h.lockHardwareCanvas() else h.lockCanvas()
            } catch (e: Exception) {
                if (!softwareFallbackLogged) {
                    softwareFallbackLogged = true
                    AppLog.w("lockHardwareCanvas no disponible (${e.message}); usando canvas por software")
                }
                try { h.lockCanvas() } catch (_: Exception) { null }
            } ?: return
            var hadNew = false
            val receivedAt = LongArray(buffers.slots.size) // 0 = nothing new for that screen
            // Short critical section: pick the current fronts and mark them in use.
            synchronized(buffers.lock) {
                for (i in buffers.slots.indices) {
                    val slot = buffers.slots[i]
                    drawBmp[i] = slot.front
                    drawInfo[i] = slot.frontInfo
                    slot.inUse = slot.front
                    if (slot.fresh && slot.front != null) {
                        slot.fresh = false
                        hadNew = true
                        receivedAt[i] = slot.frontReceivedAt
                    }
                }
            }
            var tracked = false
            try {
                canvas.drawColor(Color.BLACK)
                paint.isFilterBitmap = smooth
                for (p in placements) {
                    val bmp = drawBmp[p.screen.ordinal] ?: continue
                    val info = drawInfo[p.screen.ordinal] ?: continue
                    // jpeg dims may differ from bitmap dims only for even/odd reconstruction (full width bitmap)
                    val idx = p.screen.ordinal
                    val matrix = matrices[idx]
                    if (matPlacement[idx] !== p || matW[idx] != bmp.width || matH[idx] != info.jpegHeight) {
                        p.jpegToSurface(bmp.width, info.jpegHeight).toMatrixValues(values)
                        matrix.setValues(values)
                        matPlacement[idx] = p
                        matW[idx] = bmp.width
                        matH[idx] = info.jpegHeight
                    }
                    canvas.drawBitmap(bmp, matrix, paint)
                }
                drawCursor(canvas)
                tracked = trackLatch(receivedAt)
            } finally {
                try {
                    // The hardware canvas copies bitmap contents here, so the bitmaps stay
                    // marked in use until it returns.
                    h.unlockCanvasAndPost(canvas)
                } catch (e: Exception) {
                    AppLog.e("unlockCanvasAndPost falló", e)
                }
                synchronized(buffers.lock) {
                    for (i in buffers.slots.indices) buffers.slots[i].inUse = null
                    java.util.Arrays.fill(drawBmp, null)
                }
            }
            if (hadNew) {
                presentedFrames++
                drawMs.add((System.nanoTime() - drawStart) / 1e6)
            }
            if (!tracked) {
                latencyIsMeasured = false
                addLatency(receivedAt)
            }
        }
    }

    private fun addLatency(receivedAt: LongArray) {
        val now = System.nanoTime()
        for (t in receivedAt) if (t != 0L) receiveToDisplayMs.add((now - t) / 1e6)
    }

    /** Asks the compositor to report when it takes the frame about to be posted. */
    private fun trackLatch(receivedAt: LongArray): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val view = surfaceView ?: return false
        val h = renderHandler ?: return false
        val token = pacer.onQueued(System.nanoTime())
        val i = (token % SessionProbe.LOG).toInt()
        SessionProbe.reportedAt.set(i, 0)
        SessionProbe.handledAt.set(i, 0)
        SessionProbe.postedAt.set(i, System.nanoTime())
        return try {
            view.applyTransactionToFrame(
                SurfaceControl.Transaction().addTransactionCommittedListener({ SessionProbe.reportedAt.set(i, System.nanoTime()); h.post(it) }) { onFrameLatched(token, receivedAt) },
            )
            true
        } catch (e: IllegalStateException) { // the surface has just gone away
            pacer.onLatched(token)
            false
        }
    }

    private fun onFrameLatched(token: Long, receivedAt: LongArray) {
        SessionProbe.handledAt.set((token % SessionProbe.LOG).toInt(), System.nanoTime())
        latencyIsMeasured = true
        addLatency(receivedAt)
        pacer.onLatched(token)
        if (overdue) performRender() // at once: waiting for another tick would halve the frame rate
    }

    private fun drawCursor(canvas: Canvas) {
        val c = cursor ?: return
        val p = placementFor(Screen.BOTTOM) ?: return
        val m = p.nativeToSurface()
        val x = m.mapX(c.first, c.second)
        val y = m.mapY(c.first, c.second)
        val r = (p.width.coerceAtMost(p.height) / 40f).coerceAtLeast(10f)
        if (cursorPressed) canvas.drawCircle(x, y, r, cursorFill)
        canvas.drawCircle(x, y, r, cursorPaint)
        canvas.drawLine(x - r * 1.6f, y, x - r * 0.5f, y, cursorPaint)
        canvas.drawLine(x + r * 0.5f, y, x + r * 1.6f, y, cursorPaint)
        canvas.drawLine(x, y - r * 1.6f, x, y - r * 0.5f, cursorPaint)
        canvas.drawLine(x, y + r * 0.5f, x, y + r * 1.6f, cursorPaint)
    }
}
