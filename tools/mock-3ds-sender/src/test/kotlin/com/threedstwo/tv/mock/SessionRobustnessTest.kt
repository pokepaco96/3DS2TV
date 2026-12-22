package com.threedstwo.tv.mock

import com.threedstwo.tv.core.ntr.JpegPacketizer
import com.threedstwo.tv.core.ntr.RemotePlayRequest
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.ntr.VideoFrameInfo
import com.threedstwo.tv.core.session.CheckItem
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.session.ConnectionChecklist
import com.threedstwo.tv.core.session.ConnectionState
import com.threedstwo.tv.core.session.NtrSession
import com.threedstwo.tv.core.session.SessionConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Negative / regression tests found in the continuation audit (docs/CONTINUATION_AUDIT.md).
 * Uses several loopback addresses (127.0.0.1/.2/.3) as different hosts.
 */
class SessionRobustnessTest {
    private val cleanups = mutableListOf<() -> Unit>()
    @After fun tearDown() = cleanups.reversed().forEach { runCatching { it() } }

    private fun freeUdpPort() = DatagramSocket(0).use { it.localPort }
    private fun freeTcpPort() = ServerSocket(0).use { it.localPort }

    private class Rec : NtrSession.Listener {
        val states = CopyOnWriteArrayList<ConnectionState>()
        val frames = AtomicInteger()
        val learned = AtomicReference<String>()
        val controlUpdateFailures = CopyOnWriteArrayList<String>()
        override fun onStateChanged(state: ConnectionState, detail: String?) { states += state }
        override fun onVideoFrame(info: VideoFrameInfo, data: ByteArray, length: Int) { frames.incrementAndGet() }
        override fun onConsoleAddressLearned(ip: String) { learned.set(ip) }
        override fun onControlUpdateFailed(reason: String) { controlUpdateFailures += reason }
    }

    private fun waitFor(ms: Long = 6000, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }

    private fun console(addr: String = "127.0.0.1", configure: FakeNtrConsole.() -> Unit = {}) =
        FakeNtrConsole(controlPort = freeTcpPort(), bindAddress = addr, fps = 60).apply(configure)
            .also { it.start(); cleanups += { it.stop() } }

    private fun session(
        rec: Rec, consoleIp: String?, controlPort: Int, mode: ConnectMode = ConnectMode.ACTIVE,
        port: Int = freeUdpPort(), maxAttempts: Int = 3,
    ) = NtrSession(
        SessionConfig(
            consoleIp = consoleIp, mode = mode, request = RemotePlayRequest(viewerPort = port), controlPort = controlPort,
            bindAddress = "127.0.0.1", videoTimeoutMs = 800, firstFrameRetryMs = 600, firstFrameTimeoutMs = 1500,
            maxReconnectAttempts = maxAttempts, heartbeatIntervalMs = 100,
        ),
        rec,
    ).also { s -> s.start(); cleanups += { s.stop() } }

    private fun checklist(s: NtrSession, framesSeen: Int) = ConnectionChecklist.evaluate(
        ConnectionChecklist.Inputs(
            s.config.mode, s.state, s.diagnostics, s.assemblerStats.framesCompleted,
            s.state == ConnectionState.STREAMING, framesSeen.toLong(), true, s.consoleIp(), null,
        ),
    )

    @Test fun tcpRepliesFragmentedByteByByteAreParsed() {
        val c = console { fragmentTcpReplies = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        assertTrue("heartbeat replies parsed", waitFor { s.diagnostics.tcpReplies >= 3 })
        assertEquals(0L, s.diagnostics.tcpProtocolErrors)
    }

    @Test fun badMagicReplyIsReportedAndVideoContinues() {
        val c = console { badMagicReplies = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.diagnostics.tcpProtocolErrors > 0 })
        assertTrue(waitFor { s.state == ConnectionState.STREAMING && rec.frames.get() > 20 })
    }

    @Test fun hugeDataLenIsRejectedWithoutAllocating() {
        val c = console { hugeDataLenReplies = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.diagnostics.tcpProtocolErrors > 0 })
        assertTrue(waitFor { rec.frames.get() > 20 })
    }

    @Test fun consoleClosingTcpAfterCommandKeepsVideo() {
        val c = console { closeTcpAfterCommand = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        val before = rec.frames.get()
        Thread.sleep(1500)
        assertTrue("video keeps flowing without TCP", rec.frames.get() > before + 30)
        assertEquals(ConnectionState.STREAMING, s.state)
    }

    @Test fun ignoredFirstCommandIsResent() {
        val c = console { ignoreFirstCommands = 1 }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        assertTrue(s.diagnostics.remotePlayCommands >= 2)
        assertTrue(c.commands.size >= 2)
    }

    @Test fun datagramsWithoutCompleteFramesNeverCountAsStreaming() {
        val c = console { dropEndPackets = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort, maxAttempts = 1)
        assertTrue(waitFor(10000) { s.state == ConnectionState.ERROR })
        assertFalse(rec.states.contains(ConnectionState.STREAMING))
        assertEquals(0, rec.frames.get())
        assertTrue(s.diagnostics.videoPackets > 0)
        assertTrue(s.stateDetail!!.contains("ningún frame completo"))
        val items = checklist(s, 0)
        assertEquals(CheckItem.Status.OK, items.first { it.label.startsWith("Paquetes UDP") }.status)
        assertTrue(items.first { it.label.startsWith("Frames JPEG") }.status != CheckItem.Status.OK)
        assertTrue(items.first { it.label.startsWith("Imagen") }.status != CheckItem.Status.OK)
    }

    @Test fun duplicatedPacketsDoNotDuplicateFrames() {
        val c = console { duplicatePackets = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { rec.frames.get() > 30 })
        Thread.sleep(300)
        assertTrue(s.assemblerStats.duplicatePackets > 0)
        assertTrue("frames ≤ frames sent", rec.frames.get() <= c.framesSent.get())
    }

    @Test fun videoFromAnotherHostIsIgnoredAndDiagnosed() {
        // The user typed 127.0.0.2 but the console that streams to us is 127.0.0.3.
        val port = freeUdpPort()
        val other = console("127.0.0.3")
        other.streamTo(InetAddress.getByName("127.0.0.1"), port)
        val rec = Rec()
        val s = session(rec, "127.0.0.2", freeTcpPort(), port = port, maxAttempts = 1)
        assertTrue(waitFor { s.diagnostics.foreignNtrPackets > 10 })
        assertEquals("127.0.0.3", s.diagnostics.lastForeignSource)
        assertEquals(0, rec.frames.get())
        assertFalse(rec.states.contains(ConnectionState.STREAMING))
        val udp = checklist(s, 0).first { it.label.startsWith("Paquetes UDP") }
        assertEquals(CheckItem.Status.FAILED, udp.status)
        assertTrue(udp.hint!!.contains("127.0.0.3"))
    }

    @Test fun passiveModeIsNotHijackedByIncompleteStrayVideo() {
        val port = freeUdpPort()
        val rec = Rec()
        val s = session(rec, null, freeTcpPort(), ConnectMode.PASSIVE, port)
        // Intruder at 127.0.0.3 keeps sending the first packet of frames that never complete.
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val intruder = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.3"), 0))
        cleanups += { stop.set(true); intruder.close() }
        val first = JpegPacketizer.packetize(ByteArray(5000) { 7 }, Screen.TOP, 1)[0]
        Thread {
            while (!stop.get()) {
                runCatching { intruder.send(DatagramPacket(first, first.size, InetSocketAddress("127.0.0.1", port))) }
                Thread.sleep(10)
            }
        }.apply { isDaemon = true; start() }
        Thread.sleep(300)
        assertNull("no lock without a complete frame", s.consoleIp())
        val real = console("127.0.0.1")
        real.streamTo(InetAddress.getByName("127.0.0.1"), port)
        assertTrue(waitFor(8000) { s.state == ConnectionState.STREAMING })
        assertEquals("127.0.0.1", rec.learned.get())
        assertEquals("127.0.0.1", s.consoleIp())
    }

    @Test fun udpPortAlreadyInUseGivesClearError() {
        val port = freeUdpPort()
        val busy = DatagramSocket(InetSocketAddress(port))
        cleanups += { busy.close() }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", freeTcpPort(), port = port)
        assertTrue(waitFor { s.state == ConnectionState.ERROR })
        assertTrue(s.stateDetail!!.contains("puerto UDP $port"))
    }

    @Test fun stopIsFastEvenWhileConnecting() {
        val rec = Rec()
        // TEST-NET-1 (RFC 5737) is never routed on a LAN: connect() blocks until timeout or fails fast.
        val s = NtrSession(
            SessionConfig(consoleIp = "192.0.2.1", request = RemotePlayRequest(viewerPort = freeUdpPort()),
                bindAddress = "127.0.0.1", connectTimeoutMs = 5000),
            rec,
        )
        s.start()
        Thread.sleep(300)
        val t0 = System.nanoTime()
        s.stop()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("stop took $ms ms", ms < 1200)
        assertEquals(ConnectionState.DISCONNECTED, s.state)
    }

    @Test fun invalidIpInActiveModeIsAnError() {
        val rec = Rec()
        val s = session(rec, "300.1.1.1", freeTcpPort())
        assertEquals(ConnectionState.ERROR, s.state)
    }

    @Test fun updateRequestReconnectsTcpAfterMidStreamDrop() {
        val c = console { closeTcpAfterCommand = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING && s.diagnostics.tcpDroppedDuringStream })
        assertFalse(s.controlConnected)

        c.closeTcpAfterCommand = false
        s.updateRequest(RemotePlayRequest(jpegQuality = 65, qosMbps = 10, priorityFactor = 2))
        assertTrue("reconnected TCP and delivered 901", waitFor { c.commands.any { it.args[1] == 65 } && s.controlConnected })
        assertFalse(s.diagnostics.tcpDroppedDuringStream)
        assertEquals(ConnectionState.STREAMING, s.state)
    }

    @Test fun updateRequestWithoutTcpNotifiesFailureWithoutStoppingVideo() {
        val port = freeUdpPort()
        val c = console("127.0.0.1")
        c.streamTo(InetAddress.getByName("127.0.0.1"), port)
        val rec = Rec()
        // Control port has no listener: video streams without TCP.
        val s = session(rec, "127.0.0.1", freeTcpPort(), port = port)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING && rec.frames.get() > 10 })
        assertFalse(s.controlConnected)

        val before = rec.frames.get()
        s.updateRequest(RemotePlayRequest(jpegQuality = 60, qosMbps = 10))
        assertTrue("listener notified of TCP failure", waitFor { rec.controlUpdateFailures.isNotEmpty() })
        assertTrue("video keeps streaming", waitFor { rec.frames.get() > before + 10 })
        assertEquals(ConnectionState.STREAMING, s.state)
    }

    @Test fun nonBlockingStopReturnsImmediatelyAndFreesThePort() {
        val c = console()
        val port = freeUdpPort()
        val s = session(Rec(), "127.0.0.1", c.boundControlPort, port = port)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        val t0 = System.nanoTime()
        s.stop(join = false)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("stop(join=false) took $ms ms", ms < 50)
        // the port is immediately reusable by the next session
        val rec2 = Rec()
        val s2 = session(rec2, "127.0.0.1", c.boundControlPort, port = port)
        assertTrue(waitFor { s2.state == ConnectionState.STREAMING && rec2.frames.get() > 5 })
    }

    @Test fun restartSurvivesThePortBeingReleasedLate() {
        // Android 12: closing the old socket frees the port only when its receive thread has left the
        // kernel, so stop() + start() ("Reconectar ahora") could hit EADDRINUSE and stay in ERROR.
        val c = console()
        val port = freeUdpPort()
        val old = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        cleanups += { old.close() }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort, port = port)
        Thread.sleep(200)
        old.close()
        assertTrue("got ${s.state} ${s.stateDetail}", waitFor { s.state == ConnectionState.STREAMING && rec.frames.get() > 5 })
        assertFalse(rec.states.contains(ConnectionState.ERROR))
    }

    @Test fun concurrentSettingsUpdatesAreNeverLost() {
        val c = console()
        val s = session(Rec(), "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        // hammer updates from another thread; the LAST one must reach the console
        for (q in 30..90) s.updateRequest(RemotePlayRequest(jpegQuality = q))
        assertTrue(waitFor { c.commands.lastOrNull()?.args?.get(1) == 90 })
        assertTrue(waitFor { !s.requestPending && s.lastSentRequest?.jpegQuality == 90 })
    }

    @Test fun inputEventToSendLatencyIsMeasuredAndSmall() {
        val c = FakeNtrConsole(controlPort = freeTcpPort(), inputPort = 0, bindAddress = "127.0.0.1").also { it.start(); cleanups += { it.stop() } }
        val sender = com.threedstwo.tv.core.input.InputRedirectionSender("127.0.0.1", c.boundInputPort, keepAliveMs = 16)
        sender.start()
        cleanups += { sender.stop() }
        repeat(200) { i ->
            sender.update(com.threedstwo.tv.core.input.InputFrame(circleX = 0x800 + i), System.nanoTime())
            Thread.sleep(2)
        }
        val p = sender.eventToSendMs.percentiles()!!
        println("input event->send on JVM: p50=%.3f ms p95=%.3f ms p99=%.3f ms (n=%d)".format(p.p50, p.p95, p.p99, p.count))
        assertTrue(p.count > 150)
        assertTrue("p95 ${p.p95} ms", p.p95 < 5.0)
    }

    @Test fun qualityChangeWithRealisticFrameIdResetKeepsStreaming() {
        // The fake console now resets per-screen frame ids on every 901 (like NTR-HR).
        val c = console()
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING && rec.frames.get() > 30 })
        repeat(3) { k ->
            val before = rec.frames.get()
            s.updateRequest(RemotePlayRequest(jpegQuality = 60 + k * 10))
            assertTrue("frames keep flowing after change $k", waitFor(3000) { rec.frames.get() > before + 30 })
        }
        assertEquals(ConnectionState.STREAMING, s.state)
    }

    @Test fun jitterCorruptionAndSlowTcpDoNotBreakTheSession() {
        val c = console { jitterMs = 8; corruptProbability = 0.02; tcpReplyDelayMs = 150; reorder = true }
        val rec = Rec()
        val s = session(rec, "127.0.0.1", c.boundControlPort)
        assertTrue(waitFor(8000) { s.state == ConnectionState.STREAMING && rec.frames.get() > 40 })
        assertEquals(0L, s.diagnostics.tcpProtocolErrors)
    }

    @Test fun refusedTcpWithStreamingConsoleIsReported() {
        val port = freeUdpPort()
        // Real case seen on hardware: console already streaming, TCP 8000 refused (nothing listening).
        val c = console()
        c.streamTo(InetAddress.getByName("127.0.0.1"), port)
        val rec = Rec()
        val s = session(rec, "127.0.0.1", freeTcpPort(), port = port)
        assertTrue(waitFor { s.state == ConnectionState.STREAMING })
        assertNull(s.lastSentRequest) // nothing ever reached the console
        assertTrue(waitFor { s.diagnostics.tcpConnects + s.diagnostics.tcpFailures > 0 })
    }
}
