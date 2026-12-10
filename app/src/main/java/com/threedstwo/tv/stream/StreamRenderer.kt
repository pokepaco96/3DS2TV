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
import android.view.SurfaceHolder
import com.threedstwo.tv.AppLog
import com.threedstwo.tv.core.layout.LayoutSettings
import com.threedstwo.tv.core.layout.Placement
import com.threedstwo.tv.core.layout.ScreenLayout
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.session.RunningAverage
import com.threedstwo.tv.core.settings.RenderSyncMode
import com.threedstwo.tv.core.session.WindowStats

/**
 * Render thread drawing the latest decoded screens on a SurfaceView with the GPU
 * (lockHardwareCanvas on API 26+, software canvas before).
 *
 * In [RenderSyncMode.VSYNC_LOW_LATENCY], presentation is aligned to Choreographer on a dedicated
 * high-priority HandlerThread: TOP and BOTTOM screens arriving within the same 16.6 ms refresh
 * window are composited together in a single draw call, keeping SurfaceFlinger's BufferQueue at
 * depth 1 (avoiding 16-33 ms of hidden triple-buffer lag) and delivering smooth pacing.
 */
class StreamRenderer(private val buffers: ScreenBuffers) : SurfaceHolder.Callback {
    @Volatile private var holder: SurfaceHolder? = null
    @Volatile private var width = 0
    @Volatile private var height = 0
    @Volatile var layout: LayoutSettings = LayoutSettings()
        set(v) { field = v; recompute() }
    @Volatile var smooth = false
        set(v) { field = v; requestRender() }
    @Volatile var syncMode: RenderSyncMode = RenderSyncMode.VSYNC_LOW_LATENCY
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

    @Volatile var presentedFrames = 0L
        private set
    val receiveToDisplayMs = WindowStats(240)
    /** Time the render thread spends from dequeuing the surface buffer to posting it (includes vsync wait). */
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
        if (syncMode == RenderSyncMode.VSYNC_LOW_LATENCY && ch != null) {
            ch.postFrameCallback(vsyncCallback)
        } else {
            performRender()
        }
    }

    init {
        buffers.listener = { requestRender() }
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
        synchronized(signal) {
            frameScheduled = false
            if (!running || !dirty) return
            dirty = false
        }
        drawOnce()
        // If another frame arrived while drawOnce() was running, schedule the next refresh immediately.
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
            // Dequeue the surface buffer first WITHOUT buffers.lock, so the decoder keeps publishing
            // meanwhile and we then draw the newest frame for both screens together.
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
            val now = System.nanoTime()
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
                        receiveToDisplayMs.add((now - slot.frontReceivedAt) / 1e6)
                    }
                }
            }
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
        }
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
