package com.threedstwo.tv.core

import com.threedstwo.tv.core.input.Action
import com.threedstwo.tv.core.input.MappingPreset
import com.threedstwo.tv.core.input.PadControl
import com.threedstwo.tv.core.layout.Arrangement
import com.threedstwo.tv.core.layout.Rotation
import com.threedstwo.tv.core.layout.ViewMode
import com.threedstwo.tv.core.settings.AppSettings
import com.threedstwo.tv.core.settings.ColorFormat
import com.threedstwo.tv.core.settings.MemoryStore
import com.threedstwo.tv.core.settings.RenderSyncMode
import com.threedstwo.tv.core.settings.ScalingFilter
import com.threedstwo.tv.core.settings.StreamPreset
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.util.Ipv4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    @Test fun defaultsWhenEmpty() {
        val fresh = AppSettings.load(MemoryStore())
        assertEquals(com.threedstwo.tv.core.settings.PerformanceProfile.ULTRA_LOW_LATENCY.applyTo(AppSettings()), fresh)
        assertEquals(70, fresh.jpegQuality)
        assertEquals(10, fresh.qosMbps)
    }

    @Test fun roundTrip() {
        val s = AppSettings(
            consoleIp = "192.168.1.50", recentIps = "192.168.1.50,192.168.1.40",
            connectMode = ConnectMode.PASSIVE, jpegQuality = 70, qosMbps = 12,
            topPriority = false, priorityFactor = 3, autoSingleScreenPriority = false,
            filter = ScalingFilter.BILINEAR, colorFormat = ColorFormat.ARGB_8888,
            syncMode = RenderSyncMode.IMMEDIATE, showHud = true, hudCompact = false,
            audioEnabled = true, audioVolume = 40,
            mappingPreset = MappingPreset.XBOX_LABELS,
            mapping = com.threedstwo.tv.core.input.ButtonMapping.preset(MappingPreset.XBOX_LABELS).with(PadControl.R3, Action.TOUCH),
            layout = AppSettings().layout.copy(viewMode = ViewMode.BOTTOM_ONLY, arrangement = Arrangement.HORIZONTAL,
                bottomFirst = true, topRotation = Rotation.R270, bottomRotation = Rotation.R90, gap = 20, integerScale = true),
            circleDeadzone = 0.3f, cursorSpeed = 500, profile = com.threedstwo.tv.core.settings.PerformanceProfile.QUALITY, adaptiveQuality = false, touchButton = PadControl.L1, tvRemoteAsPad = true, preferredController = "abc",
        )
        val store = MemoryStore()
        s.save(store)
        assertEquals(s, AppSettings.load(store))
    }

    @Test fun corruptValuesFallBackOrClamp() {
        val store = MemoryStore(
            mutableMapOf(
                "jpegQuality" to "999",
                "viewMode" to "NOPE",
                "circleDeadzone" to "NaN",
                "showHud" to "maybe",
                "colorFormat" to "INVALID",
                "syncMode" to "BROKEN",
                "hudCompact" to "nah",
                "autoSingleScreenPriority" to "nope",
            ),
        )
        val s = AppSettings.load(store)
        assertEquals(100, s.jpegQuality)
        assertEquals(ViewMode.BOTH, s.layout.viewMode)
        assertEquals(0.15f, s.circleDeadzone)
        assertFalse(s.showHud)
        assertEquals(ColorFormat.RGB_565, s.colorFormat)
        assertEquals(RenderSyncMode.VSYNC_LOW_LATENCY, s.syncMode)
        assertTrue(s.hudCompact)
        assertTrue(s.autoSingleScreenPriority)
    }

    @Test fun presetsApplyAndDetectCustom() {
        val low = AppSettings().withPreset(StreamPreset.LOW_LATENCY)
        assertEquals(StreamPreset.LOW_LATENCY, low.activePreset())
        assertEquals(65, low.jpegQuality)
        assertEquals(10, low.qosMbps)
        assertEquals(2, low.priorityFactor)

        val high = low.withPreset(StreamPreset.HIGH_QUALITY)
        assertEquals(StreamPreset.HIGH_QUALITY, high.activePreset())
        assertEquals(85, high.jpegQuality)

        val custom = high.copy(jpegQuality = 77)
        assertEquals(StreamPreset.CUSTOM, custom.activePreset())
    }

    @Test fun autoSingleScreenPriorityOptimizesNtrRequest() {
        val base = AppSettings(topPriority = true, priorityFactor = 2, autoSingleScreenPriority = true)
        val topOnly = base.copy(layout = base.layout.copy(viewMode = ViewMode.TOP_ONLY)).remotePlayRequest()
        assertTrue(topOnly.topScreenPriority)
        assertEquals(0, topOnly.priorityFactor)

        val bottomOnly = base.copy(layout = base.layout.copy(viewMode = ViewMode.BOTTOM_ONLY)).remotePlayRequest()
        assertFalse(bottomOnly.topScreenPriority)
        assertEquals(0, bottomOnly.priorityFactor)

        val both = base.copy(layout = base.layout.copy(viewMode = ViewMode.BOTH)).remotePlayRequest()
        assertTrue(both.topScreenPriority)
        assertEquals(2, both.priorityFactor)

        val disabled = base.copy(
            autoSingleScreenPriority = false,
            layout = base.layout.copy(viewMode = ViewMode.BOTTOM_ONLY),
        ).remotePlayRequest()
        assertTrue(disabled.topScreenPriority)
        assertEquals(2, disabled.priorityFactor)
    }

    @Test fun recentIpsRememberedDeduplicatedAndBounded() {
        var s = AppSettings()
        for (ip in listOf("192.168.1.10", "192.168.1.20", "192.168.1.30", "192.168.1.40", "192.168.1.50")) {
            s = s.rememberConsoleIp(ip)
        }
        assertEquals(listOf("192.168.1.50", "192.168.1.40", "192.168.1.30", "192.168.1.20"), s.recentIpList())
        s = s.rememberConsoleIp("192.168.1.30")
        assertEquals(listOf("192.168.1.30", "192.168.1.50", "192.168.1.40", "192.168.1.20"), s.recentIpList())
    }

    @Test fun ipValidation() {
        assertTrue(Ipv4.isValidHostAddress("192.168.1.20"))
        assertFalse(Ipv4.isValidHostAddress("192.168.1.256"))
        assertFalse(Ipv4.isValidHostAddress("192.168.1"))
        assertFalse(Ipv4.isValidHostAddress("192.168.01.2"))
        assertFalse(Ipv4.isValidHostAddress("127.0.0.1"))
        assertFalse(Ipv4.isValidHostAddress("192.168.1.255"))
        assertFalse(Ipv4.isValidHostAddress("3ds.local"))
        assertTrue(Ipv4.sameSubnet("192.168.1.20", "192.168.1.30", 24))
        assertFalse(Ipv4.sameSubnet("192.168.1.20", "192.168.2.30", 24))
        assertTrue(Ipv4.isPrivate("10.0.0.5"))
    }

    @Test fun ipMaskingForReports() {
        assertEquals("consola 192.168.x.x, tv 10.0.x.x:8001", Ipv4.mask("consola 192.168.1.50, tv 10.0.0.7:8001"))
        assertEquals("versión 0.1.0 build 999.1", Ipv4.mask("versión 0.1.0 build 999.1"))
    }

    @Test fun defaultIpPrefixUsesLocalSubnetOrFallback() {
        assertEquals("192.168.1.", Ipv4.defaultPrefix(null))
        assertEquals("192.168.1.", Ipv4.defaultPrefix("invalid"))
        assertEquals("192.168.1.", Ipv4.defaultPrefix("8.8.8.8"))
        assertEquals("192.168.1.", Ipv4.defaultPrefix("192.168.1.42"))
        assertEquals("192.168.0.", Ipv4.defaultPrefix("192.168.0.15"))
        assertEquals("10.0.0.", Ipv4.defaultPrefix("10.0.0.7"))
    }
}
