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
import com.threedstwo.tv.core.settings.PerformanceProfile
import com.threedstwo.tv.core.settings.RenderSyncMode
import com.threedstwo.tv.core.settings.ScalingFilter
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.util.Ipv4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {
    @Test fun defaultsWhenEmpty() {
        val fresh = AppSettings.load(MemoryStore())
        assertEquals(PerformanceProfile.ULTRA_LOW_LATENCY.applyTo(AppSettings()), fresh)
        assertEquals(PerformanceProfile.ULTRA_LOW_LATENCY, fresh.profile)
        assertEquals(70, fresh.jpegQuality)
        assertEquals(16, fresh.qosMbps)
        assertEquals(60, fresh.audioMaxLatencyMs)
        assertEquals(RenderSyncMode.IMMEDIATE, fresh.syncMode)
        assertEquals(ColorFormat.RGB_565, fresh.colorFormat)
    }

    @Test fun roundTrip() {
        val s = AppSettings(
            consoleIp = "192.168.1.50", recentIps = "192.168.1.50,192.168.1.40",
            connectMode = ConnectMode.PASSIVE, jpegQuality = 72, qosMbps = 12,
            topPriority = false, priorityFactor = 3, autoSingleScreenPriority = false,
            filter = ScalingFilter.BILINEAR, colorFormat = ColorFormat.ARGB_8888,
            syncMode = RenderSyncMode.VSYNC_LOW_LATENCY, showHud = true, hudCompact = false,
            audioEnabled = true, audioVolume = 40,
            mappingPreset = MappingPreset.XBOX_LABELS,
            mapping = com.threedstwo.tv.core.input.ButtonMapping.preset(MappingPreset.XBOX_LABELS).with(PadControl.R3, Action.TOUCH),
            layout = AppSettings().layout.copy(viewMode = ViewMode.BOTTOM_ONLY, arrangement = Arrangement.HORIZONTAL,
                bottomFirst = true, topRotation = Rotation.R270, bottomRotation = Rotation.R90, gap = 20, integerScale = true),
            circleDeadzone = 0.3f, cursorSpeed = 500, profile = PerformanceProfile.CUSTOM, adaptiveQuality = false, touchButton = PadControl.L1, tvRemoteAsPad = true, preferredController = "abc",
        )
        val store = MemoryStore()
        s.save(store)
        assertEquals(s, AppSettings.load(store))
    }

    @Test fun updatedProfileReachesInstallationsThatSavedTheOldValues() {
        // What v0.1.0 leaves in SharedPreferences: the profile name AND its values of that version.
        val store = MemoryStore()
        AppSettings(profile = PerformanceProfile.ULTRA_LOW_LATENCY, jpegQuality = 70, qosMbps = 10).save(store)
        assertEquals(16, AppSettings.load(store).qosMbps)
        // Manual values are the user's own: never touched.
        AppSettings(profile = PerformanceProfile.CUSTOM, jpegQuality = 55, qosMbps = 10).save(store)
        val custom = AppSettings.load(store)
        assertEquals(55, custom.jpegQuality)
        assertEquals(10, custom.qosMbps)
    }

    @Test fun noProfilePacesPacketsSlowerThanNtrHrDoesByDefault() {
        // NTR-HR waits 1448 B / QoS between packets, so a lower QoS only stretches every frame.
        for (p in PerformanceProfile.SELECTABLE) assertTrue("$p", p.qosMbps in 16..18)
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
        assertEquals(PerformanceProfile.CUSTOM, s.profile)
        assertEquals(ViewMode.BOTH, s.layout.viewMode)
        assertEquals(0.15f, s.circleDeadzone)
        assertFalse(s.showHud)
        assertEquals(ColorFormat.RGB_565, s.colorFormat)
        assertEquals(RenderSyncMode.IMMEDIATE, s.syncMode)
        assertTrue(s.hudCompact)
        assertTrue(s.autoSingleScreenPriority)
    }

    @Test fun profilesApplyAndPreserveCustomValues() {
        val low = PerformanceProfile.ULTRA_LOW_LATENCY.applyTo(AppSettings())
        assertEquals(PerformanceProfile.ULTRA_LOW_LATENCY, low.profile)
        assertEquals(70, low.jpegQuality)
        assertEquals(16, low.qosMbps)
        assertEquals(60, low.audioMaxLatencyMs)

        val bal = PerformanceProfile.BALANCED.applyTo(low)
        assertEquals(80, bal.jpegQuality)
        assertEquals(16, bal.qosMbps)
        assertEquals(100, bal.audioMaxLatencyMs)

        val qual = PerformanceProfile.QUALITY.applyTo(bal)
        assertEquals(90, qual.jpegQuality)
        assertEquals(18, qual.qosMbps)
        assertEquals(150, qual.audioMaxLatencyMs)

        val custom = qual.copy(jpegQuality = 77, profile = PerformanceProfile.CUSTOM)
        assertEquals(PerformanceProfile.CUSTOM, custom.profile)
        assertTrue(custom.profileSummary().contains("77"))
        assertEquals(listOf(PerformanceProfile.ULTRA_LOW_LATENCY, PerformanceProfile.BALANCED, PerformanceProfile.QUALITY), PerformanceProfile.SELECTABLE)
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
