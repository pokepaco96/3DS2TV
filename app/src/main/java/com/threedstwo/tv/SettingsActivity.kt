package com.threedstwo.tv

import android.app.Activity
import android.os.Bundle
import com.threedstwo.tv.core.layout.Arrangement
import com.threedstwo.tv.core.layout.Rotation
import com.threedstwo.tv.core.layout.ViewMode
import com.threedstwo.tv.core.settings.PerformanceProfile
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.settings.AppSettings
import com.threedstwo.tv.core.settings.ColorFormat
import com.threedstwo.tv.core.settings.RenderSyncMode
import com.threedstwo.tv.core.settings.ScalingFilter
import com.threedstwo.tv.core.settings.StreamPreset
import com.threedstwo.tv.ui.OptionList
import com.threedstwo.tv.ui.Ui

class SettingsActivity : Activity() {
    private lateinit var s: AppSettings
    private val app get() = ThreeDsTvApp.of(this)

    private enum class HudDisplay(val label: String) {
        OFF("Desactivado"),
        COMPACT("Compacto (1 línea)"),
        FULL("Completo + checklist"),
    }

    private fun update(f: (AppSettings) -> AppSettings) {
        s = f(s)
        app.saveSettings(s)
    }

    private fun hudDisplay(): HudDisplay = when {
        !s.showHud -> HudDisplay.OFF
        s.hudCompact -> HudDisplay.COMPACT
        else -> HudDisplay.FULL
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = app.loadSettings()
        val col = Ui.column(this).apply {
            val ph = Ui.dp(context, 72f)
            val pv = Ui.dp(context, 34f)
            setPadding(ph, pv, ph, pv)
        }
        col.addView(
            Ui.pageHeader(
                this,
                "Imagen y rendimiento",
                "Optimiza baja latencia, FPS, pantallas y parámetros de NTR-HR",
            ),
        )
        val m = OptionList(this, col)

        m.header("Rendimiento y baja latencia")
        val firstRow = m.choice(
            "Perfil de rendimiento",
            StreamPreset.SELECTABLE,
            { s.activePreset() },
            { it.label },
            subtitle = "Baja latencia reduce el peso JPEG y evita saturar el Wi-Fi de 2,4 GHz de la 3DS",
        ) { p ->
            update { it.withPreset(p) }
            m.refreshAll()
        }
        m.choice(
            "Sincronización TV",
            RenderSyncMode.entries,
            { s.syncMode },
            { it.label },
            subtitle = "VSync combina pantalla sup.+inf. en 1 dibujado y evita cola oculta en SurfaceFlinger",
        ) { v -> update { it.copy(syncMode = v) } }
        m.choice(
            "Modo de color del decodificador",
            ColorFormat.entries,
            { s.colorFormat },
            { it.label },
            subtitle = "16-bit (RGB565) reduce a la mitad el ancho de banda de memoria y GPU",
        ) { v -> update { it.copy(colorFormat = v) } }
        m.toggle(
            "Turbo en pantalla única",
            { s.autoSingleScreenPriority },
            subtitle = "En Solo superior / Solo inferior pide factor 0 a NTR-HR (hasta ~2× FPS)",
        ) { v -> update { it.copy(autoSingleScreenPriority = v) } }

        m.header("Pantallas")
        m.choice("Mostrar", ViewMode.entries, { s.layout.viewMode }, { it.label }) { v -> update { it.copy(layout = it.layout.copy(viewMode = v)) } }
        m.choice("Diseño con ambas", Arrangement.entries, { s.layout.arrangement }, { it.label }) { v -> update { it.copy(layout = it.layout.copy(arrangement = v)) } }
        m.toggle("Inferior primero (orden inverso)", { s.layout.bottomFirst }) { v -> update { it.copy(layout = it.layout.copy(bottomFirst = v)) } }
        m.choice("Rotación superior", Rotation.entries, { s.layout.topRotation }, { "${it.degrees}°" }) { v -> update { it.copy(layout = it.layout.copy(topRotation = v)) } }
        m.choice("Rotación inferior", Rotation.entries, { s.layout.bottomRotation }, { "${it.degrees}°" }) { v -> update { it.copy(layout = it.layout.copy(bottomRotation = v)) } }
        m.choice("Tamaño superior", listOf(50, 75, 100, 125, 150, 200), { (s.layout.topScale * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(topScale = v / 100f)) } }
        m.choice("Tamaño inferior", listOf(50, 75, 100, 125, 150, 200), { (s.layout.bottomScale * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(bottomScale = v / 100f)) } }
        m.intRange("Separación entre pantallas", 0..64 step 4, { s.layout.gap }, " px") { v -> update { it.copy(layout = it.layout.copy(gap = v)) } }
        m.choice("Filtro de escalado", ScalingFilter.entries, { s.filter }, { it.label }) { v -> update { it.copy(filter = v) } }
        m.toggle("Escalado entero (píxel perfecto)", { s.layout.integerScale }) { v -> update { it.copy(layout = it.layout.copy(integerScale = v)) } }
        m.choice("Margen de pantalla (overscan)", listOf(100, 95, 90, 85), { (s.layout.fill * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(fill = v / 100f)) } }
        m.note("La imagen nunca se estira: se conserva la proporción exacta de cada pantalla con bandas negras.")

        m.header("Streaming NTR-HR (ajuste manual)")
        m.choice(
            "Modo de conexión",
            ConnectMode.entries,
            { s.connectMode },
            { if (it == ConnectMode.ACTIVE) "Activo (TCP 8000)" else "Pasivo (desde 3DS)" },
        ) { v -> update { it.copy(connectMode = v) } }
        m.choice("Perfil de rendimiento", PerformanceProfile.entries, { s.profile }, { it.label }) { v -> update { v.applyTo(it) }; m.refreshAll() }
        m.note("Ultra baja latencia: JPEG 70, 10 Mbps, audio ≤60 ms. Equilibrado: 80, 12 Mbps. Calidad: 90, 16 Mbps. Menos calidad = frames más pequeños = menos pérdidas Wi-Fi y más FPS en la 3DS.")
        m.toggle("Calidad adaptativa (según pérdidas)", { s.adaptiveQuality }) { v -> update { it.copy(adaptiveQuality = v) } }
        m.intRange(
            "Calidad JPEG",
            30..100 step 5,
            { s.jpegQuality },
            subtitle = "Recomendado 65–80 para menos lag y más FPS",
        ) { v ->
            update { it.copy(jpegQuality = v, profile = PerformanceProfile.CUSTOM) }
            m.refreshAll()
        }
        m.intRange(
            "Ancho de banda (QoS)",
            4..20,
            { s.qosMbps },
            " Mbps",
            subtitle = "Recomendado 10–14 Mbps en Wi-Fi 2,4 GHz para evitar saturación",
        ) { v ->
            update { it.copy(qosMbps = v, profile = PerformanceProfile.CUSTOM) }
            m.refreshAll()
        }
        m.toggle("Prioridad pantalla superior", { s.topPriority }) { v ->
            update { it.copy(topPriority = v) }
            m.refreshAll()
        }
        m.intRange(
            "Factor de prioridad",
            0..4,
            { s.priorityFactor },
            subtitle = "Frames prioritarios por cada frame secundario (0 = solo la prioritaria)",
        ) { v ->
            update { it.copy(priorityFactor = v) }
            m.refreshAll()
        }
        m.choice("Puerto UDP de vídeo", listOf(8001, 8002, 8003, 8004), { s.viewerPort }) { v -> update { it.copy(viewerPort = v) } }
        m.intRange("Reintentos de reconexión", 1..20, { s.maxReconnectAttempts }) { v -> update { it.copy(maxReconnectAttempts = v) } }

        m.header("Audio DSP (experimental, NTR-HR 0.3.8+)")
        m.toggle(
            "Pedir audio DSP a la consola",
            { s.audioEnabled },
            subtitle = "Solo juegos DSP (CSND no soportado). El audio no bloquea el vídeo",
        ) { v -> update { it.copy(audioEnabled = v) } }
        m.intRange("Volumen en 3DS2TV", 0..100 step 10, { s.audioVolume }, " %") { v -> update { it.copy(audioVolume = v) } }

        m.header("HUD y restablecer")
        m.choice("HUD durante el juego", HudDisplay.entries, { hudDisplay() }, { it.label }) { d ->
            update {
                when (d) {
                    HudDisplay.OFF -> it.copy(showHud = false)
                    HudDisplay.COMPACT -> it.copy(showHud = true, hudCompact = true)
                    HudDisplay.FULL -> it.copy(showHud = true, hudCompact = false)
                }
            }
        }
        m.action("Restablecer todos los ajustes", subtitle = "Conserva tu IP de la consola y recientes") {
            val ip = s.consoleIp
            val recent = s.recentIps
            s = AppSettings(consoleIp = ip, recentIps = recent)
            app.saveSettings(s)
            m.refreshAll()
        }
        setContentView(Ui.scroll(this, col))
        firstRow.requestFocus()
    }
}
