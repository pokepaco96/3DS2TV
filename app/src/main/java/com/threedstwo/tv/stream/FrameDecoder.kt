package com.threedstwo.tv.stream

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import com.threedstwo.tv.AppLog
import com.threedstwo.tv.core.ntr.Downsample
import com.threedstwo.tv.core.ntr.JpegHeader
import com.threedstwo.tv.core.ntr.FrameMailbox
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.settings.ColorFormat
import com.threedstwo.tv.core.session.WindowStats

/**
 * Decoder thread: takes the newest JPEG per screen from [FrameMailbox], decodes it with
 * BitmapFactory (Skia's libjpeg-turbo) INTO A REUSED BITMAP (inBitmap, no per-frame allocation)
 * and publishes it to [ScreenBuffers].
 */
class FrameDecoder(
    private val mailbox: FrameMailbox,
    private val buffers: ScreenBuffers,
) {
    @Volatile var colorFormat: ColorFormat = ColorFormat.RGB_565
    @Volatile private var running = false
    private var thread: Thread? = null
    val decodeMs = WindowStats(240)
    @Volatile var decoded = 0L
        private set
    @Volatile var errors = 0L
        private set
    /** Frames rejected by the header check (never decoded). */
    @Volatile var headerRejects = 0L
        private set

    // even/odd downsample reconstruction state (rare console option)
    private val halfPrev = arrayOfNulls<IntArray>(2)
    private var halfCurr: IntArray? = null
    private var fullTmp: IntArray? = null

    fun start() {
        running = true
        thread = Thread({ loop() }, "jpeg-decoder").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    /** Stops the thread; the mailbox stays usable so a new decoder can be started (activity restart). */
    fun stop() {
        running = false
        mailbox.wakeUp()
        thread?.join(300)
    }

    private fun loop() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {
        }
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inScaled = false
        }
        while (running) {
            val f = mailbox.take(250) ?: continue
            try {
                val info = f.info
                // 33 ns header check (docs/OPTIMIZATION.md): reject a frame whose JPEG does not match the
                // NTR header BEFORE decoding. One decode per frame, and the fallback below can never
                // allocate more than the expected 240x800 bitmap.
                val dims = JpegHeader.dimensions(f.data, f.length)
                if (dims == JpegHeader.INVALID || JpegHeader.width(dims) != info.jpegWidth || JpegHeader.height(dims) != info.jpegHeight) {
                    errors++
                    headerRejects++
                    if (headerRejects % 50 == 1L) {
                        val got = if (dims == JpegHeader.INVALID) "inválida" else "${JpegHeader.width(dims)}x${JpegHeader.height(dims)}"
                        AppLog.w("JPEG descartado antes de decodificar: cabecera $got, esperado ${info.jpegWidth}x${info.jpegHeight}")
                    }
                    continue
                }
                val cfg = if (colorFormat == ColorFormat.RGB_565 && info.downsample != 2) {
                    Bitmap.Config.RGB_565
                } else {
                    Bitmap.Config.ARGB_8888
                }
                opts.inPreferredConfig = cfg
                val back = buffers.acquire(info.screen, info.jpegWidth, info.jpegHeight, cfg)
                opts.inBitmap = back
                val t0 = System.nanoTime()
                val bmp = try {
                    BitmapFactory.decodeByteArray(f.data, 0, f.length, opts)
                } catch (e: IllegalArgumentException) {
                    // inBitmap not reusable (unexpected dimensions/config): decode into a new bitmap
                    opts.inBitmap = null
                    BitmapFactory.decodeByteArray(f.data, 0, f.length, opts)
                }
                if (bmp == null || bmp.width != info.jpegWidth || bmp.height != info.jpegHeight) {
                    errors++
                    if (errors % 50 == 1L) AppLog.w("JPEG inválido o con tamaño inesperado (${bmp?.width}x${bmp?.height})")
                    buffers.cancel(info.screen)
                    continue
                }
                val out = if (info.downsample == 2) mergeEvenOdd(bmp, info.screen, info.frameId % 2 == 1) else bmp
                decodeMs.add((System.nanoTime() - t0) / 1e6)
                decoded++
                buffers.publish(info.screen, out, info, f.receivedAtNanos)
            } catch (e: Exception) {
                errors++
                buffers.cancel(f.info.screen)
                AppLog.e("Error decodificando frame", e)
            } finally {
                mailbox.release(f)
            }
        }
    }

    private fun mergeEvenOdd(half: Bitmap, screen: Screen, evenOdd: Boolean): Bitmap {
        val hw = half.width
        val h = half.height
        val w = hw * 2
        val n = hw * h
        val curr = (halfCurr?.takeIf { it.size == n } ?: IntArray(n)).also { halfCurr = it }
        half.getPixels(curr, 0, hw, 0, 0, hw, h)
        val prev = halfPrev[screen.ordinal]?.takeIf { it.size == n } ?: curr.copyOf()
        val full = (fullTmp?.takeIf { it.size == w * h } ?: IntArray(w * h)).also { fullTmp = it }
        Downsample.mergeEvenOdd(curr, prev, full, evenOdd, w, h)
        // Keep this half for the next merge without allocating a new array every frame.
        val keep = halfPrev[screen.ordinal]?.takeIf { it.size == n } ?: IntArray(n)
        System.arraycopy(curr, 0, keep, 0, n)
        halfPrev[screen.ordinal] = keep
        val target = buffers.acquire(screen, w, h, Bitmap.Config.ARGB_8888)
        target.setPixels(full, 0, w, 0, 0, w, h)
        return target
    }
}
