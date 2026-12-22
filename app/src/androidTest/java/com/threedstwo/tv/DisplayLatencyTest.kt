package com.threedstwo.tv

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Log
import android.view.View
import android.view.ViewGroup
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.threedstwo.tv.core.layout.ScreenLayout
import com.threedstwo.tv.core.layout.ViewMode
import com.threedstwo.tv.core.ntr.JpegPacketizer
import com.threedstwo.tv.core.ntr.NtrConstants
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.session.ConnectionState
import com.threedstwo.tv.core.settings.AppSettings
import com.threedstwo.tv.core.settings.RenderSyncMode
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.locks.LockSupport

/**
 * Black-box latency: every top-screen JPEG carries its number as 8 black/white bars; screenshots of
 * what SurfaceFlinger is really showing are matched with the time that frame was SENT. Unlike the
 * HUD numbers this includes the compositor's buffer queue, where v0.1.0 hid 2-3 frames of lag.
 *
 * Second, independent source: SurfaceFlinger's own record of when each buffer of our SurfaceView was
 * handed to it and when it was presented (the queueing part alone).
 *
 * Emulator milliseconds are not Chromecast milliseconds: use them to compare render modes/builds.
 * Results are logged with tag 3DS2TV-LAT (printed by CI).
 */
@RunWith(AndroidJUnit4::class)
class DisplayLatencyTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    private fun jpeg(screen: Screen, code: Int): ByteArray {
        // Framebuffer orientation: 240 wide; bar i covers native x = i*50 until (i+1)*50.
        val bmp = Bitmap.createBitmap(240, if (screen == Screen.TOP) 400 else 320, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val white = Paint().apply { color = Color.WHITE }
        for (bit in 0 until 8) if (code shr bit and 1 == 1) c.drawRect(0f, bit * 50f, 240f, bit * 50f + 50f, white)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
        return out.toByteArray()
    }

    private val top = Array(256) { jpeg(Screen.TOP, it) }
    private val bottom = Array(4) { jpeg(Screen.BOTTOM, it * 37) }

    private class Result(val shots: List<Double>, val queue: List<Double>, val hud: String, val fps: Double, val health: String)

    private fun List<Double>.show(): String {
        if (isEmpty()) return "      n/a"
        val s = sorted()
        fun q(p: Double) = s[((s.size - 1) * p).toInt()]
        return String.format(Locale.US, "p50 %5.1f p95 %5.1f ms (%d)", q(0.5), q(0.95), s.size)
    }

    /** What the TV shows now. API 34 TV emulators return a black display capture, but can capture the window. */
    private fun capture(activity: android.app.Activity): Bitmap? =
        if (Build.VERSION.SDK_INT >= 34) inst.uiAutomation.takeScreenshot(activity.window) else inst.uiAutomation.takeScreenshot()

    /** present - queued of the last ~120 buffers of the SurfaceView, according to SurfaceFlinger. */
    private fun compositorQueueMs(): List<Double> {
        val script = "L=\$(dumpsys SurfaceFlinger --list | grep 'SurfaceView.*StreamActivity.*BLAST' | tail -1 | " +
            "sed -E 's/^RequestedLayerState\\{//; s/ parentId=.*//')\necho \"layer \$L\"\ndumpsys SurfaceFlinger --latency \"\$L\"\n"
        val (out, stdin) = inst.uiAutomation.executeShellCommandRw("sh")
        android.os.ParcelFileDescriptor.AutoCloseOutputStream(stdin).use { it.write(script.toByteArray()) }
        val lines = android.os.ParcelFileDescriptor.AutoCloseInputStream(out).bufferedReader().readLines()
        Log.i(TAG, "SurfaceFlinger: ${lines.take(3)} ... ${lines.size} lines")
        return lines.mapNotNull { line ->
            val v = line.trim().split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
            if (v.size == 3 && v[0] > 0 && v[1] in (v[0] + 1)..(v[0] + 1_000_000_000L)) (v[1] - v[0]) / 1e6 else null
        }
    }

    private fun measure(mode: RenderSyncMode, view: ViewMode, totalFps: Int): Result {
        val settings = AppSettings(
            consoleIp = "", connectMode = ConnectMode.PASSIVE, inputRedirection = false, syncMode = mode,
            layout = AppSettings().layout.copy(viewMode = view),
        )
        ThreeDsTvApp.of(ctx).saveSettings(settings)
        val sentAt = AtomicLongArray(256)
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sender = Thread({
            val target = InetSocketAddress(InetAddress.getByName("127.0.0.1"), NtrConstants.DEFAULT_VIEWER_PORT)
            DatagramSocket().use { udp ->
                val period = 1_000_000_000L / totalFps
                var next = System.nanoTime()
                var n = 0
                var topId = 0
                var bottomId = 0
                while (running.get()) {
                    // NTR-HR with priority factor 2: top, top, bottom...
                    val isTop = view == ViewMode.TOP_ONLY || n % 3 != 2
                    val packets = if (isTop) {
                        JpegPacketizer.packetize(top[topId and 0xFF], Screen.TOP, topId and 0xFF)
                    } else {
                        JpegPacketizer.packetize(bottom[bottomId % 4], Screen.BOTTOM, bottomId and 0xFF)
                    }
                    for (p in packets) try { udp.send(DatagramPacket(p, p.size, target)) } catch (_: java.io.IOException) {}
                    if (isTop) sentAt.set(topId++ and 0xFF, System.nanoTime()) else bottomId++
                    n++
                    next += period
                    while (true) {
                        val wait = next - System.nanoTime()
                        if (wait <= 0) break
                        LockSupport.parkNanos(wait)
                    }
                }
            }
        }, "latency-sender")
        val activity = inst.startActivitySync(Intent(ctx, StreamActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            sender.start()
            val deadline = System.currentTimeMillis() + 30_000
            while ((SessionProbe.state != ConnectionState.STREAMING || SessionProbe.surfaceWidth == 0) && System.currentTimeMillis() < deadline) Thread.sleep(50)
            assertTrue("streaming, got ${SessionProbe.state}", SessionProbe.state == ConnectionState.STREAMING)
            // A mark outside the video: a screenshot without it is a failed capture, not a black frame.
            inst.runOnMainSync {
                activity.addContentView(View(activity).apply { setBackgroundColor(Color.MAGENTA) }, ViewGroup.LayoutParams(MARK, MARK))
            }
            Thread.sleep(3500) // "console found" toast gone, compositor queue in steady state

            val shot = checkNotNull(capture(activity))
            val placement = ScreenLayout.compute(shot.width, shot.height, settings.layout).first { it.screen == Screen.TOP }
            val toSurface = placement.nativeToSurface()
            val xs = IntArray(8) { toSurface.mapX(it * 50f + 25f, 120f).toInt() }
            val ys = IntArray(8) { toSurface.mapY(it * 50f + 25f, 120f).toInt() }
            // Written by the shell: app files are deleted when Gradle uninstalls the app after the tests.
            shell("mkdir -p $SHOTS")
            shell("screencap -p $SHOTS/$mode-$view.png")
            val latencies = mutableListOf<Double>()
            val codes = mutableSetOf<Int>()
            val outliers = mutableListOf<String>()
            var lastCode = -1
            var failedCaptures = 0
            val framesBefore = SessionProbe.presentedFrames
            val decodedBefore = SessionProbe.decodedFrames
            val timedOutBefore = SessionProbe.timedOutLatchReports
            val lateBefore = SessionProbe.lateLatchReports
            val start = System.nanoTime()
            while (System.nanoTime() - start < 6_000_000_000L) {
                val t0 = System.nanoTime()
                val hw = capture(activity) ?: continue
                val t1 = System.nanoTime()
                val bmp = if (hw.config == Bitmap.Config.HARDWARE) hw.copy(Bitmap.Config.ARGB_8888, false) else hw
                var code = 0
                val mark = bmp.getPixel(MARK / 2, MARK / 2)
                if (Color.red(mark) < 128 || Color.green(mark) > 127) {
                    failedCaptures++
                    Thread.sleep(23)
                    continue
                }
                val levels = IntArray(8) { Color.green(bmp.getPixel(xs[it], ys[it])) }
                for (i in 0 until 8) if (levels[i] > 127) code = code or (1 shl i)
                codes += code
                val sent = sentAt.get(code)
                val age = ((t0 + t1) / 2 - sent) / 1e6
                if (sent != 0L && age in 0.0..1000.0) latencies += age
                if (age !in 0.0..100.0) {
                    outliers += String.format(Locale.US, "+%.0f ms: frame %d after %d, age %.0f ms, capture %.0f ms, bars %s",
                        (t0 - start) / 1e6, code, lastCode, age, (t1 - t0) / 1e6, levels.joinToString(","))
                }
                lastCode = code
                Thread.sleep(23)
            }
            val seconds = (System.nanoTime() - start) / 1e9
            val fps = (SessionProbe.presentedFrames - framesBefore) / seconds
            val health = String.format(Locale.US, "%.0f fps decoded, %d reports over 50 ms (%d arrived later), %d failed captures",
                (SessionProbe.decodedFrames - decodedBefore) / seconds, SessionProbe.timedOutLatchReports - timedOutBefore,
                SessionProbe.lateLatchReports - lateBefore, failedCaptures)
            val readable = codes.size >= 20
            // A frozen image shows the same frame with growing age; a misread one jumps back and forth.
            if (readable) outliers.take(25).forEach { Log.i(TAG, "slow sample $mode $view $it") }
            if (!readable) Log.w(TAG, "frame numbers not readable on a ${shot.width}x${shot.height} screenshot: $codes")
            val queue = compositorQueueMs()
            assertTrue("no latency source worked", readable || queue.size >= 20)
            val hud = ThreeDsTvApp.of(ctx).lastStats?.let {
                String.format(Locale.US, "p50 %.1f p95 %.1f ms (%s)", it.receiveToDisplayMsAvg, it.receiveToDisplayP95Ms,
                    if (it.displayLatencyMeasured) "measured" else "until posted")
            }
            return Result(if (readable) latencies else emptyList(), queue, hud ?: "n/a", fps, health)
        } finally {
            running.set(false)
            sender.join(2000)
            activity.finish()
            val deadline = System.currentTimeMillis() + 10_000
            while (SessionProbe.state != ConnectionState.DISCONNECTED && System.currentTimeMillis() < deadline) Thread.sleep(50)
        }
    }

    /** Diagnosis: what surrounds every report that took more than 40 ms, and how evenly draws happened. */
    private fun dumpDraws(label: String) {
        data class Draw(val posted: Long, val reported: Long, val handled: Long)
        val draws = (0 until SessionProbe.LOG).map { Draw(SessionProbe.postedAt.get(it), SessionProbe.reportedAt.get(it), SessionProbe.handledAt.get(it)) }
            .filter { it.posted != 0L }.sortedBy { it.posted }.takeLast(300).dropLast(3)
        if (draws.size < 50) return
        fun ms(a: Long, b: Long) = (b - a) / 1e6
        val gaps = draws.zipWithNext { a, b -> ms(a.posted, b.posted) }.sorted()
        val rep = draws.filter { it.reported != 0L }.map { ms(it.posted, it.reported) }.sorted()
        val han = draws.filter { it.handled != 0L }.map { ms(it.reported, it.handled) }.sorted()
        fun q(l: List<Double>, p: Double) = if (l.isEmpty()) -1.0 else l[((l.size - 1) * p).toInt()]
        Log.i(TAG, String.format(Locale.US, "draws %s: %d, gap p50 %.1f p95 %.1f max %.1f, under 2 ms %d | report p50 %.1f p95 %.1f max %.1f, missing %d | handling p50 %.1f p95 %.1f max %.1f",
            label, draws.size, q(gaps, .5), q(gaps, .95), gaps.last(), gaps.count { it < 2 }, q(rep, .5), q(rep, .95), q(rep, 1.0),
            draws.count { it.reported == 0L }, q(han, .5), q(han, .95), q(han, 1.0)))
        var shown = 0
        for (i in 1 until draws.size - 1) {
            val d = draws[i]
            if (d.reported != 0L && ms(d.posted, d.reported) < 40 || shown++ >= 12) continue
            Log.i(TAG, String.format(Locale.US, "late report %s: %.1f ms after the previous draw, %.1f after its report; report %.1f, next draw %.1f, next report %.1f",
                label, ms(draws[i - 1].posted, d.posted), ms(draws[i - 1].reported, d.posted),
                ms(d.posted, d.reported), ms(d.posted, draws[i + 1].posted), ms(d.posted, draws[i + 1].reported)))
        }
    }

    @Test fun compareWithAndWithoutCompositorReports() {
        org.junit.Assume.assumeTrue(Build.VERSION.SDK_INT >= 34)
        for (round in 1..2) for (blind in listOf(false, true)) {
            SessionProbe.ignoreLatchReports = blind
            try {
                val label = "round $round " + if (blind) "ignored" else "used"
                val r = measure(RenderSyncMode.IMMEDIATE, ViewMode.BOTH, 90)
                Log.i(TAG, "reports $label: queued->presented ${r.queue.show()} | HUD ${r.hud} | ${r.fps.toInt()} fps drawn, ${r.health}")
                dumpDraws(label)
            } finally {
                SessionProbe.ignoreLatchReports = false
            }
        }
    }

    @Test fun reportSentToVisibleLatency() {
        // The system hint "Viewing full screen" would cover the stream.
        shell("settings put secure immersive_mode_confirmations confirmed")
        for ((view, fps) in listOf(ViewMode.TOP_ONLY to 50, ViewMode.BOTH to 90)) {
            for (mode in RenderSyncMode.entries) {
                val r = measure(mode, view, fps)
                Log.i(TAG, String.format(Locale.US, "API %d %-8s %3d fps in  %-17s sent->visible %s | queued->presented %s | HUD %s | %.0f fps drawn, %s | %s",
                    Build.VERSION.SDK_INT, view, fps, mode, r.shots.show(), r.queue.show(), r.hud, r.fps, r.health, BuildConfig.GIT_COMMIT.take(7)))
                // v0.1.0 kept the queue full with both screens on: 31 ms here, at every moment.
                // Before Android 14 nothing reports when a frame is taken, so one late refresh can still
                // leave a frame queued: there the numbers are only logged.
                if (Build.VERSION.SDK_INT >= 34 && r.queue.size >= 60) {
                    val median = r.queue.sorted()[r.queue.size / 2]
                    assertTrue("$mode $view: frames wait $median ms in the compositor", median < 25)
                }
            }
        }
    }

    private fun shell(cmd: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(cmd)).use { it.readBytes() }
    }

    private companion object {
        const val TAG = "3DS2TV-LAT"
        const val MARK = 16
        const val SHOTS = "/sdcard/Pictures/3ds2tv"
    }
}
