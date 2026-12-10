package com.threedstwo.tv.core.settings

import com.threedstwo.tv.core.input.ButtonMapping
import com.threedstwo.tv.core.input.MappingPreset
import com.threedstwo.tv.core.input.PadControl
import com.threedstwo.tv.core.layout.LayoutSettings
import com.threedstwo.tv.core.ntr.NtrConstants
import com.threedstwo.tv.core.ntr.RemotePlayRequest
import com.threedstwo.tv.core.session.ConnectMode

/** Abstraction over SharedPreferences so persistence is unit-testable on the JVM. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putAll(values: Map<String, String>)
}

class MemoryStore(private val map: MutableMap<String, String> = mutableMapOf()) : KeyValueStore {
    override fun getString(key: String) = map[key]
    override fun putAll(values: Map<String, String>) { map.putAll(values) }
}

enum class ScalingFilter(val label: String) { NEAREST("Píxel nítido (nearest)"), BILINEAR("Suave (bilineal)") }

enum class CursorStick(val label: String) { RIGHT_STICK("Stick derecho"), LEFT_STICK("Stick izquierdo"), DPAD("Cruceta") }

/**
 * Decoder bitmap color depth. 3DS JPEGs are opaque (no alpha), so RGB_565 cuts decode & GPU upload
 * bandwidth in half while keeping crisp visuals.
 */
enum class ColorFormat(val label: String) {
    RGB_565("Rápido 16-bit (menos lag)"),
    ARGB_8888("Máxima fidelidad 32-bit"),
}

/**
 * How the renderer presents decoded frames on the TV surface:
 * - IMMEDIATE draws and posts right after decode (minimum glass-to-glass latency: 5.9–7.5 ms measured
 *   on Chromecast with Google TV; still coalesces frames arriving while a draw is in flight).
 * - VSYNC_LOW_LATENCY aligns with Choreographer so TOP+BOTTOM arriving in the same 16.6 ms refresh
 *   window are composited together in one draw (smoother dual-screen pacing, may add up to 1 vsync).
 */
enum class RenderSyncMode(val label: String) {
    IMMEDIATE("Inmediato (menor latencia)"),
    VSYNC_LOW_LATENCY("VSync (suavidad 2 pantallas)"),
}

data class AppSettings(
    val consoleIp: String = "",
    val recentIps: String = "",
    val connectMode: ConnectMode = ConnectMode.ACTIVE,
    val jpegQuality: Int = 70,
    val qosMbps: Int = 10,
    val topPriority: Boolean = true,
    val priorityFactor: Int = 2,
    /**
     * When true and showing only one screen (TOP_ONLY / BOTTOM_ONLY), automatically requests
     * priorityFactor = 0 for that screen so NTR-HR stops encoding/sending the hidden screen
     * (up to ~2x FPS and half the Wi-Fi bandwidth/lag).
     */
    val autoSingleScreenPriority: Boolean = true,
    val viewerPort: Int = NtrConstants.DEFAULT_VIEWER_PORT,
    val layout: LayoutSettings = LayoutSettings(),
    val filter: ScalingFilter = ScalingFilter.NEAREST,
    val colorFormat: ColorFormat = ColorFormat.RGB_565,
    val syncMode: RenderSyncMode = RenderSyncMode.IMMEDIATE,
    val showHud: Boolean = false,
    /** When [showHud] is enabled, true shows a sleek 1-line bar; false shows full metrics + checklist. */
    val hudCompact: Boolean = true,
    val audioEnabled: Boolean = false,
    val audioVolume: Int = 100,
    val inputRedirection: Boolean = true,
    val mappingPreset: MappingPreset = MappingPreset.POSITIONAL,
    val mapping: ButtonMapping = ButtonMapping.preset(MappingPreset.POSITIONAL),
    val circleDeadzone: Float = 0.15f,
    val circleSensitivity: Float = 1.0f,
    val cStickDeadzone: Float = 0.20f,
    val cStickSensitivity: Float = 1.0f,
    val allowHome: Boolean = false,
    val touchCursorEnabled: Boolean = true,
    val cursorStick: CursorStick = CursorStick.RIGHT_STICK,
    /** Native bottom-screen pixels per second at full deflection. */
    val cursorSpeed: Int = 300,
    /** While the touch cursor is active this control "touches" the screen (instead of its normal action). */
    val touchButton: PadControl = PadControl.R1,
    val tvRemoteAsPad: Boolean = false,
    /** Descriptor of the preferred controller (InputDevice.getDescriptor), empty = first available. */
    val preferredController: String = "",
    val maxReconnectAttempts: Int = 8,
    val profile: PerformanceProfile = PerformanceProfile.ULTRA_LOW_LATENCY,
    /** Lower/raise the JPEG quality sent to NTR-HR from measured frame loss (needs the TCP channel). */
    val adaptiveQuality: Boolean = true,
) {
    val audioMaxLatencyMs: Int get() = profile.audioMaxLatencyMs

    /** Summary line for the currently selected profile or manual quality/QoS values. */
    fun profileSummary(): String = if (profile != PerformanceProfile.CUSTOM) {
        profile.summary
    } else {
        "JPEG $jpegQuality · $qosMbps Mbps · Audio ≤${audioMaxLatencyMs} ms"
    }

    fun remotePlayRequest(): RemotePlayRequest {
        val (effectiveTopPriority, effectiveFactor) = if (autoSingleScreenPriority) {
            when (layout.viewMode) {
                com.threedstwo.tv.core.layout.ViewMode.TOP_ONLY -> true to 0
                com.threedstwo.tv.core.layout.ViewMode.BOTTOM_ONLY -> false to 0
                com.threedstwo.tv.core.layout.ViewMode.BOTH -> topPriority to priorityFactor
            }
        } else {
            topPriority to priorityFactor
        }
        return RemotePlayRequest(
            topScreenPriority = effectiveTopPriority,
            priorityFactor = effectiveFactor,
            jpegQuality = jpegQuality,
            qosMbps = qosMbps,
            viewerPort = viewerPort,
            audio = audioEnabled,
        ).clamped()
    }

    /** Up to 4 most-recently used valid console IPs (newest first). */
    fun recentIpList(): List<String> = recentIps.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .take(4)

    /** Records [ip] at the head of [recentIps] (max 4 entries). */
    fun rememberConsoleIp(ip: String): AppSettings {
        val clean = ip.trim()
        if (clean.isEmpty()) return copy(consoleIp = "")
        val updated = (listOf(clean) + recentIpList().filterNot { it == clean }).take(4)
        return copy(consoleIp = clean, recentIps = updated.joinToString(","))
    }

    fun save(store: KeyValueStore) {
        store.putAll(
            mapOf(
                "consoleIp" to consoleIp,
                "recentIps" to recentIps,
                "connectMode" to connectMode.name,
                "jpegQuality" to jpegQuality.toString(),
                "qosMbps" to qosMbps.toString(),
                "topPriority" to topPriority.toString(),
                "priorityFactor" to priorityFactor.toString(),
                "autoSingleScreenPriority" to autoSingleScreenPriority.toString(),
                "viewerPort" to viewerPort.toString(),
                "viewMode" to layout.viewMode.name,
                "arrangement" to layout.arrangement.name,
                "bottomFirst" to layout.bottomFirst.toString(),
                "topRotation" to layout.topRotation.name,
                "bottomRotation" to layout.bottomRotation.name,
                "gap" to layout.gap.toString(),
                "topScale" to layout.topScale.toString(),
                "bottomScale" to layout.bottomScale.toString(),
                "fill" to layout.fill.toString(),
                "integerScale" to layout.integerScale.toString(),
                "filter" to filter.name,
                "colorFormat" to colorFormat.name,
                "syncMode" to syncMode.name,
                "showHud" to showHud.toString(),
                "hudCompact" to hudCompact.toString(),
                "audioEnabled" to audioEnabled.toString(),
                "audioVolume" to audioVolume.toString(),
                "inputRedirection" to inputRedirection.toString(),
                "mappingPreset" to mappingPreset.name,
                "mapping" to mapping.serialize(),
                "circleDeadzone" to circleDeadzone.toString(),
                "circleSensitivity" to circleSensitivity.toString(),
                "cStickDeadzone" to cStickDeadzone.toString(),
                "cStickSensitivity" to cStickSensitivity.toString(),
                "allowHome" to allowHome.toString(),
                "touchCursorEnabled" to touchCursorEnabled.toString(),
                "cursorStick" to cursorStick.name,
                "cursorSpeed" to cursorSpeed.toString(),
                "touchButton" to touchButton.name,
                "tvRemoteAsPad" to tvRemoteAsPad.toString(),
                "preferredController" to preferredController,
                "maxReconnectAttempts" to maxReconnectAttempts.toString(),
                "profile" to profile.name,
                "adaptiveQuality" to adaptiveQuality.toString(),
            ),
        )
    }

    companion object {
        private inline fun <reified E : Enum<E>> KeyValueStore.enum(key: String, def: E): E =
            getString(key)?.let { v -> enumValues<E>().firstOrNull { it.name == v } } ?: def

        private fun KeyValueStore.int(key: String, def: Int, range: IntRange) =
            getString(key)?.toIntOrNull()?.coerceIn(range) ?: def

        private fun KeyValueStore.float(key: String, def: Float, min: Float, max: Float) =
            getString(key)?.toFloatOrNull()?.takeIf { !it.isNaN() }?.coerceIn(min, max) ?: def

        private fun KeyValueStore.bool(key: String, def: Boolean) = getString(key)?.toBooleanStrictOrNull() ?: def

        fun load(store: KeyValueStore): AppSettings {
            val d = AppSettings()
            val dl = d.layout
            val preset = store.enum("mappingPreset", d.mappingPreset)
            val loaded = AppSettings(
                consoleIp = store.getString("consoleIp") ?: d.consoleIp,
                recentIps = store.getString("recentIps") ?: d.recentIps,
                connectMode = store.enum("connectMode", d.connectMode),
                jpegQuality = store.int("jpegQuality", d.jpegQuality, NtrConstants.JPEG_QUALITY_MIN..NtrConstants.JPEG_QUALITY_MAX),
                qosMbps = store.int("qosMbps", d.qosMbps, NtrConstants.QOS_MBPS_MIN..NtrConstants.QOS_MBPS_MAX),
                topPriority = store.bool("topPriority", d.topPriority),
                priorityFactor = store.int("priorityFactor", d.priorityFactor, 0..8),
                autoSingleScreenPriority = store.bool("autoSingleScreenPriority", d.autoSingleScreenPriority),
                viewerPort = store.int("viewerPort", d.viewerPort, 1024..65535),
                layout = LayoutSettings(
                    viewMode = store.enum("viewMode", dl.viewMode),
                    arrangement = store.enum("arrangement", dl.arrangement),
                    bottomFirst = store.bool("bottomFirst", dl.bottomFirst),
                    topRotation = store.enum("topRotation", dl.topRotation),
                    bottomRotation = store.enum("bottomRotation", dl.bottomRotation),
                    gap = store.int("gap", dl.gap, 0..120),
                    topScale = store.float("topScale", dl.topScale, 0.5f, 2f),
                    bottomScale = store.float("bottomScale", dl.bottomScale, 0.5f, 2f),
                    fill = store.float("fill", dl.fill, 0.5f, 1f),
                    integerScale = store.bool("integerScale", dl.integerScale),
                ),
                filter = store.enum("filter", d.filter),
                colorFormat = store.enum("colorFormat", d.colorFormat),
                syncMode = store.enum("syncMode", d.syncMode),
                showHud = store.bool("showHud", d.showHud),
                hudCompact = store.bool("hudCompact", d.hudCompact),
                audioEnabled = store.bool("audioEnabled", d.audioEnabled),
                audioVolume = store.int("audioVolume", d.audioVolume, 0..100),
                inputRedirection = store.bool("inputRedirection", d.inputRedirection),
                mappingPreset = preset,
                mapping = ButtonMapping.deserialize(store.getString("mapping"), ButtonMapping.preset(preset)),
                circleDeadzone = store.float("circleDeadzone", d.circleDeadzone, 0f, 0.6f),
                circleSensitivity = store.float("circleSensitivity", d.circleSensitivity, 0.5f, 2f),
                cStickDeadzone = store.float("cStickDeadzone", d.cStickDeadzone, 0f, 0.6f),
                cStickSensitivity = store.float("cStickSensitivity", d.cStickSensitivity, 0.5f, 2f),
                allowHome = store.bool("allowHome", d.allowHome),
                touchCursorEnabled = store.bool("touchCursorEnabled", d.touchCursorEnabled),
                cursorStick = store.enum("cursorStick", d.cursorStick),
                cursorSpeed = store.int("cursorSpeed", d.cursorSpeed, 50..1000),
                touchButton = store.enum("touchButton", d.touchButton),
                tvRemoteAsPad = store.bool("tvRemoteAsPad", d.tvRemoteAsPad),
                preferredController = store.getString("preferredController") ?: d.preferredController,
                maxReconnectAttempts = store.int("maxReconnectAttempts", d.maxReconnectAttempts, 1..50),
                // Existing users without a saved profile key keep their manual quality/QoS as CUSTOM.
                profile = store.enum("profile", if (store.getString("jpegQuality") == null) d.profile else PerformanceProfile.CUSTOM),
                adaptiveQuality = store.bool("adaptiveQuality", d.adaptiveQuality),
            )
            // A fresh install starts on the recommended low-latency profile; existing users keep their values.
            return if (store.getString("jpegQuality") == null) PerformanceProfile.ULTRA_LOW_LATENCY.applyTo(loaded) else loaded
        }

    }
}
