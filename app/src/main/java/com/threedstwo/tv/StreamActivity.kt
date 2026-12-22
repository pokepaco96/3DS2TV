package com.threedstwo.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.threedstwo.tv.core.input.Action
import com.threedstwo.tv.core.input.InputFrame
import com.threedstwo.tv.core.input.InputMapper
import com.threedstwo.tv.core.input.InputRedirectionSender
import com.threedstwo.tv.core.input.PadControl
import com.threedstwo.tv.core.input.PadSnapshot
import com.threedstwo.tv.core.input.StickMath
import com.threedstwo.tv.core.input.StickSettings
import com.threedstwo.tv.core.layout.Arrangement
import com.threedstwo.tv.core.layout.Rotation
import com.threedstwo.tv.core.layout.TouchCursor
import com.threedstwo.tv.core.layout.ViewMode
import com.threedstwo.tv.core.ntr.FrameMailbox
import com.threedstwo.tv.core.ntr.PacketKind
import com.threedstwo.tv.core.ntr.Screen
import com.threedstwo.tv.core.ntr.VideoFrameInfo
import com.threedstwo.tv.core.session.CheckItem
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.session.ConnectionChecklist
import com.threedstwo.tv.core.session.ConnectionState
import com.threedstwo.tv.core.session.NtrSession
import com.threedstwo.tv.core.session.RateMeter
import com.threedstwo.tv.core.session.SessionConfig
import com.threedstwo.tv.core.session.SessionDiagnostics
import com.threedstwo.tv.core.session.StreamStats
import com.threedstwo.tv.core.settings.AppSettings
import com.threedstwo.tv.core.settings.ColorFormat
import com.threedstwo.tv.core.settings.CursorStick
import com.threedstwo.tv.core.settings.RenderSyncMode
import com.threedstwo.tv.core.settings.PerformanceProfile
import com.threedstwo.tv.core.session.AdaptiveQuality
import com.threedstwo.tv.core.settings.ScalingFilter
import com.threedstwo.tv.input.GamepadTracker
import com.threedstwo.tv.net.NetworkInfo
import com.threedstwo.tv.stream.AudioPlayer
import com.threedstwo.tv.stream.FrameDecoder
import com.threedstwo.tv.stream.ScreenBuffers
import com.threedstwo.tv.stream.StreamRenderer
import com.threedstwo.tv.ui.OptionList
import com.threedstwo.tv.ui.Ui
import java.util.Locale

/**
 * Full-screen session: NTR-HR video -> decode -> compose on the TV; gamepad -> Luma3DS input redirection.
 */
class StreamActivity : Activity(), InputManager.InputDeviceListener {
    private lateinit var app: ThreeDsTvApp
    @Volatile private var settings: AppSettings = AppSettings()
    private val main = Handler(Looper.getMainLooper())

    // pipeline
    private var session: NtrSession? = null
    private val mailbox = FrameMailbox()
    private val buffers = ScreenBuffers()
    private val renderer = StreamRenderer(buffers)
    private var decoder: FrameDecoder? = null
    private val audio = AudioPlayer()
    private var sender: InputRedirectionSender? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // input
    private val tracker = GamepadTracker()
    private val remoteHeld = mutableSetOf<PadControl>()
    private val cursor = TouchCursor()
    private var cursorMode = false
    private var lastActions = InputMapper.AppActions(false, false, false)
    private var comboStart = 0L
    private var lastTickNanos = 0L

    // views
    private lateinit var surface: SurfaceView
    private lateinit var statusPanel: LinearLayout
    private lateinit var statusBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var statusRetryBtn: View
    private lateinit var hud: TextView
    private lateinit var toast: TextView
    private lateinit var menuScroll: ScrollView
    private lateinit var menu: OptionList
    private lateinit var menuStatusPill: TextView
    private lateinit var menuResumeBtn: View
    private var menuVisible = false

    // metrics
    private val fpsTop = RateMeter()
    private val fpsBottom = RateMeter()
    private val fpsShown = RateMeter()
    private val kbps = RateMeter()
    @Volatile private var framesTop = 0L
    @Volatile private var framesBottom = 0L

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var networkLost = false

    private enum class HudDisplay(val label: String) {
        OFF("Desactivado"),
        COMPACT("Compacto (1 línea)"),
        FULL("Completo + checklist"),
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = ThreeDsTvApp.of(this)
        settings = app.loadSettings()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // HDMI game mode (ALLM): asks the TV to skip its own image processing, which adds lag we cannot see.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.setPreferMinimalPostProcessing(true)
        buildViews()
        applyVisualSettings()
        tracker.preferredDescriptor = settings.preferredController
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !menuVisible) hideSystemUi()
    }

    // ------------------------------------------------------------------ views

    private fun buildViews() {
        val root = FrameLayout(this)
        surface = SurfaceView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            // Android batches joystick MotionEvents to the next vsync (up to ~16 ms of input lag).
            // Unbuffered dispatch delivers each stick/trigger change immediately (API 30+).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_JOYSTICK)
            }
        }
        renderer.attach(surface)
        root.addView(surface, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        hud = TextView(this).apply {
            setTextColor(getColor(R.color.text))
            setBackgroundResource(R.drawable.hud_bg)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(Ui.dp(context, 14f), Ui.dp(context, 8f), Ui.dp(context, 14f), Ui.dp(context, 8f))
            visibility = View.GONE
        }
        root.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            setMargins(Ui.dp(this@StreamActivity, 28f), Ui.dp(this@StreamActivity, 20f), Ui.dp(this@StreamActivity, 28f), 0)
        })

        statusPanel = Ui.column(this).apply {
            setBackgroundResource(R.drawable.panel_bg)
            val p = Ui.dp(context, 28f)
            setPadding(p, p, p, p)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        statusBadge = Ui.pill(this, "CONECTANDO", R.drawable.pill_value_bg, R.color.accent, 13f)
        statusPanel.addView(statusBadge)
        statusText = Ui.text(this, "", 18f, R.color.text).apply {
            gravity = Gravity.START
            setPadding(0, Ui.dp(context, 14f), 0, Ui.dp(context, 14f))
        }
        statusPanel.addView(statusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        statusRetryBtn = Ui.primaryButton(this, "↻  Reintentar conexión") { restartSession() }
        statusPanel.addView(statusRetryBtn)
        statusPanel.addView(Ui.button(this, "⚙  Abrir menú de ajustes") { showMenu(true) })
        statusPanel.addView(Ui.button(this, "◀  Volver al inicio") { finish() })
        root.addView(statusPanel, FrameLayout.LayoutParams(Ui.dp(this, 660f), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        toast = Ui.text(this, "", 16f, R.color.text).apply {
            setBackgroundResource(R.drawable.panel_bg)
            setTypeface(typeface, Typeface.BOLD)
            val ph = Ui.dp(context, 22f)
            val pv = Ui.dp(context, 12f)
            setPadding(ph, pv, ph, pv)
            visibility = View.GONE
        }
        root.addView(toast, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = Ui.dp(this@StreamActivity, 36f)
        })

        val menuCol = Ui.column(this).apply {
            setBackgroundResource(R.drawable.panel_bg)
            val p = Ui.dp(context, 22f)
            setPadding(p, p, p, p)
        }
        menuScroll = Ui.scroll(this, menuCol).apply { visibility = View.GONE }
        root.addView(menuScroll, FrameLayout.LayoutParams(Ui.dp(this, 560f), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
            setMargins(0, Ui.dp(this@StreamActivity, 22f), Ui.dp(this@StreamActivity, 24f), Ui.dp(this@StreamActivity, 22f))
        })
        menu = OptionList(this, menuCol)
        buildMenu()
        setContentView(root)
        hideSystemUi()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    private fun update(change: (AppSettings) -> AppSettings) {
        settings = change(settings)
        app.saveSettings(settings)
        applyVisualSettings()
    }

    private fun applyVisualSettings() {
        renderer.layout = settings.layout
        renderer.smooth = settings.filter == ScalingFilter.BILINEAR
        renderer.syncMode = settings.syncMode
        decoder?.colorFormat = settings.colorFormat
        if (cursorMode && settings.layout.viewMode == ViewMode.TOP_ONLY) {
            // Never send touches at a position the user cannot see.
            cursorMode = false
            renderer.cursor = null
        }
        hud.visibility = if (settings.showHud) View.VISIBLE else View.GONE
        audio.setVolume(settings.audioVolume / 100f)
    }

    private fun hudDisplay(): HudDisplay = when {
        !settings.showHud -> HudDisplay.OFF
        settings.hudCompact -> HudDisplay.COMPACT
        else -> HudDisplay.FULL
    }

    private fun buildMenu() {
        val m = menu
        val header = Ui.row(this).apply { setPadding(0, 0, 0, Ui.dp(context, 8f)) }
        header.addView(Ui.title(this, "3DS2TV", 26f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        menuStatusPill = Ui.pill(this, "● Conectando", R.drawable.pill_value_bg, R.color.accent, 12f)
        header.addView(menuStatusPill)
        m.container.addView(header)

        menuResumeBtn = m.action("▶  Volver al juego", primary = true) { showMenu(false) }

        m.header("Rendimiento y baja latencia")
        m.choice(
            "Perfil de rendimiento",
            PerformanceProfile.SELECTABLE,
            { settings.profile },
            { it.label },
            subtitle = "Ajusta calidad JPEG, QoS y búfer de audio al instante",
        ) { p ->
            update { p.applyTo(it) }
            applyAudio()
            pushRequest(resetAdaptive = true)
            m.refreshAll()
        }
        m.toggle(
            "Calidad adaptativa",
            { settings.adaptiveQuality },
            subtitle = "Ajusta JPEG automáticamente según pérdidas Wi-Fi (requiere TCP)",
        ) { v ->
            update { it.copy(adaptiveQuality = v) }
            pushRequest(resetAdaptive = !v)
        }
        m.choice(
            "Sincronización TV",
            RenderSyncMode.entries,
            { settings.syncMode },
            { it.label },
            subtitle = "Inmediato: menor latencia, sin acumular frames. VSync: un dibujado por refresco",
        ) { v -> update { it.copy(syncMode = v) } }
        m.choice(
            "Modo de color",
            ColorFormat.entries,
            { settings.colorFormat },
            { it.label },
            subtitle = "16-bit acelera la decodificación y reduce ancho de banda GPU",
        ) { v -> update { it.copy(colorFormat = v) } }
        m.toggle(
            "Turbo pantalla única",
            { settings.autoSingleScreenPriority },
            subtitle = "Al ver solo 1 pantalla pide factor 0 a NTR-HR (hasta ~2× FPS)",
        ) { v ->
            update { it.copy(autoSingleScreenPriority = v) }
            if (settings.layout.viewMode != ViewMode.BOTH) pushRequest()
        }

        m.header("Pantallas")
        m.choice("Mostrar", ViewMode.entries, { settings.layout.viewMode }, { it.label }) { v ->
            val prev = settings.layout.viewMode
            update { it.copy(layout = it.layout.copy(viewMode = v)) }
            if (settings.autoSingleScreenPriority && prev != v) pushRequest()
        }
        m.choice("Diseño", Arrangement.entries, { settings.layout.arrangement }, { it.label }) { v -> update { it.copy(layout = it.layout.copy(arrangement = v)) } }
        m.toggle("Inferior primero", { settings.layout.bottomFirst }) { v -> update { it.copy(layout = it.layout.copy(bottomFirst = v)) } }
        m.choice("Rotación superior", Rotation.entries, { settings.layout.topRotation }, { "${it.degrees}°" }) { v -> update { it.copy(layout = it.layout.copy(topRotation = v)) } }
        m.choice("Rotación inferior", Rotation.entries, { settings.layout.bottomRotation }, { "${it.degrees}°" }) { v -> update { it.copy(layout = it.layout.copy(bottomRotation = v)) } }
        m.choice("Tamaño superior", listOf(50, 75, 100, 125, 150, 200), { (settings.layout.topScale * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(topScale = v / 100f)) } }
        m.choice("Tamaño inferior", listOf(50, 75, 100, 125, 150, 200), { (settings.layout.bottomScale * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(bottomScale = v / 100f)) } }
        m.intRange("Separación", 0..64 step 4, { settings.layout.gap }, " px") { v -> update { it.copy(layout = it.layout.copy(gap = v)) } }
        m.choice("Filtro", ScalingFilter.entries, { settings.filter }, { it.label }) { v -> update { it.copy(filter = v) } }
        m.toggle("Escalado entero", { settings.layout.integerScale }, subtitle = "Píxel perfecto sin escalado fraccional") { v -> update { it.copy(layout = it.layout.copy(integerScale = v)) } }
        m.choice("Margen TV", listOf(100, 95, 90, 85), { (settings.layout.fill * 100).toInt() }, { "$it %" }) { v -> update { it.copy(layout = it.layout.copy(fill = v / 100f)) } }

        m.header("Calidad NTR-HR (ajuste manual)")
        m.intRange("Calidad JPEG", 30..100 step 5, { settings.jpegQuality }) { v ->
            update { it.copy(jpegQuality = v, profile = PerformanceProfile.CUSTOM) }
            pushRequest(resetAdaptive = true)
            m.refreshAll()
        }
        m.intRange("Ancho de banda (QoS)", 4..20, { settings.qosMbps }, " Mbps") { v ->
            update { it.copy(qosMbps = v, profile = PerformanceProfile.CUSTOM) }
            pushRequest()
            m.refreshAll()
        }
        m.toggle("Prioridad pantalla superior", { settings.topPriority }) { v -> update { it.copy(topPriority = v) }; pushRequest() }
        m.intRange("Factor de prioridad", 0..4, { settings.priorityFactor }, subtitle = "0 = solo la pantalla prioritaria") { v -> update { it.copy(priorityFactor = v) }; pushRequest() }

        m.header("Audio (DSP, experimental)")
        m.toggle("Audio en el TV", { settings.audioEnabled }) { v -> update { it.copy(audioEnabled = v) }; applyAudio(); pushRequest() }
        m.intRange("Volumen", 0..100 step 10, { settings.audioVolume }, " %") { v -> update { it.copy(audioVolume = v) } }

        m.header("Controles")
        m.toggle("Input Redirection", { settings.inputRedirection }, subtitle = "Envía el mando a Rosalina (UDP 4950)") { v -> update { it.copy(inputRedirection = v) }; applyInputRedirection() }
        m.toggle("Cursor táctil", { cursorMode }) { v -> setCursorMode(v) }
        m.choice("Mover cursor con", CursorStick.entries, { settings.cursorStick }, { it.label }) { v -> update { it.copy(cursorStick = v) } }
        m.toggle("Mando TV como control", { settings.tvRemoteAsPad }) { v -> update { it.copy(tvRemoteAsPad = v) } }
        m.action("Configurar mando y botones…") { startActivity(Intent(this, ControllerActivity::class.java)) }

        m.header("Sesión y diagnóstico")
        m.choice("HUD de métricas", HudDisplay.entries, { hudDisplay() }, { it.label }) { d ->
            update {
                when (d) {
                    HudDisplay.OFF -> it.copy(showHud = false)
                    HudDisplay.COMPACT -> it.copy(showHud = true, hudCompact = true)
                    HudDisplay.FULL -> it.copy(showHud = true, hudCompact = false)
                }
            }
        }
        m.action("Diagnóstico y logs…") { startActivity(Intent(this, DiagnosticsActivity::class.java)) }
        m.action("↻  Reconectar ahora") { restartSession(); showMenu(false) }
        m.action("◀  Desconectar y salir") { finish() }
    }

    private fun showMenu(show: Boolean) {
        menuVisible = show
        menuScroll.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            menu.refreshAll()
            sender?.neutralize()
            menuScroll.post { menuResumeBtn.requestFocus() }
        } else {
            surface.requestFocus()
            hideSystemUi()
        }
    }

    private fun showToast(text: String, ms: Long = 2600) {
        toast.text = text
        toast.visibility = View.VISIBLE
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, ms)
    }

    private val hideToast = Runnable { toast.visibility = View.GONE }

    // ------------------------------------------------------------------ lifecycle

    override fun onStart() {
        super.onStart()
        LabHooks.stream = java.lang.ref.WeakReference(this)
        settings = app.loadSettings()
        tracker.preferredDescriptor = settings.preferredController
        applyVisualSettings()
        menu.refreshAll()
        acquireWifiLock()
        logTvGameMode()
        decoder = FrameDecoder(mailbox, buffers).also {
            it.colorFormat = settings.colorFormat
            it.start()
        }
        renderer.start()
        startSession()
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(this, main)
        registerNetworkCallback()
        lastTickNanos = System.nanoTime()
        main.post(tick)
        main.post(hudUpdater)
    }

    override fun onStop() {
        main.removeCallbacks(tick)
        main.removeCallbacks(hudUpdater)
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(this)
        unregisterNetworkCallback()
        stopSession()
        renderer.stop()
        decoder?.stop()
        decoder = null
        releaseWifiLock()
        SessionProbe.state = ConnectionState.DISCONNECTED
        if (LabHooks.stream?.get() === this) LabHooks.stream = null
        super.onStop()
    }

    override fun onPause() {
        // Never leave buttons pressed on the console when we lose focus.
        tracker.reset()
        remoteHeld.clear()
        comboStart = 0L
        sender?.neutralize()
        super.onPause()
    }

    private fun logTvGameMode() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val auto = display?.isMinimalPostProcessingSupported == true
        AppLog.i("TV: modo juego automático por HDMI " + if (auto) "disponible (solicitado)" else "no disponible; actívalo con el mando de la TV")
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(WifiManager::class.java) ?: return
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "3DS2TV:LowLatencyStream").apply {
                setReferenceCounted(false)
                acquire()
            }
            AppLog.i("WifiLock baja latencia activado")
        } catch (e: Exception) {
            AppLog.w("No se pudo activar WifiLock: ${e.message}")
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun boostRealtimeThread(name: String) {
        if (name == "ntr-udp" || name == "input-redirection") {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
        }
    }

    private fun startSession() {
        val ip = settings.consoleIp.takeIf { it.isNotBlank() }
        val cfg = SessionConfig(
            consoleIp = ip,
            mode = settings.connectMode,
            request = run { adaptive.ceiling = settings.jpegQuality; adaptive.reset(settings.jpegQuality); settings.remotePlayRequest() },
            maxReconnectAttempts = settings.maxReconnectAttempts,
        )
        framesTop = 0; framesBottom = 0
        buffers.clear()
        mailbox.clear()
        AppLog.i(
            "Sesión: modo=${cfg.mode} consola=${ip ?: "(aprender)"} UDP=${cfg.viewerPort} " +
                "calidad=${cfg.request.jpegQuality} QoS=${cfg.request.qosMbps}Mbps prio=${cfg.request.priorityFactor} " +
                "audio=${cfg.request.audio} color=${settings.colorFormat} sync=${settings.syncMode}",
        )
        val gen = ++sessionGen
        session = NtrSession(cfg, SessionCallbacks(gen), ::boostRealtimeThread).also { it.start() }
        applyAudio()
        applyInputRedirection()
    }

    private fun stopSession() {
        // Capture the final metrics BEFORE releasing session/sender (they were read after being
        // nulled, so "Última sesión" showed 0 kbit/s and "sin IP de consola"). Rates are not
        // recomputed here: a few-ms interval would give meaningless FPS.
        if (session != null) app.lastStats = buildStats(refreshRates = false)
        sender?.stop()
        sender = null
        sessionGen++ // late callbacks of the old session are ignored from here on
        session?.stop(join = false) // sockets closed now; threads exit on their own (no UI wait)
        session = null
        audio.stop()
    }

    private fun restartSession() {
        stopSession()
        mailbox.clear()
        startSession()
    }

    /** Runtime JPEG quality decided by [adaptive] (never persisted: the setting stays the ceiling). */
    private val adaptive = AdaptiveQuality(ceiling = 80)

    private fun effectiveRequest() = settings.remotePlayRequest().let { r ->
        if (settings.adaptiveQuality) r.copy(jpegQuality = minOf(r.jpegQuality, adaptive.quality)) else r
    }

    private fun pushRequest(resetAdaptive: Boolean = false) {
        val s = session ?: return
        if (settings.connectMode == ConnectMode.PASSIVE) {
            showToast("Modo pasivo: cambia calidad/QoS desde el menú NTR-HR de la 3DS (X+Y).", 4000)
            return
        }
        adaptive.ceiling = settings.jpegQuality
        if (resetAdaptive || !settings.adaptiveQuality) adaptive.reset(settings.jpegQuality)
        s.updateRequest(effectiveRequest())
        if (!s.controlConnected) {
            showToast("Intentando reabrir TCP 8000 para aplicar el cambio en la 3DS…", 2600)
        }
    }

    private fun applyAudio() {
        audio.maxLatencyMs = settings.audioMaxLatencyMs
        if (settings.audioEnabled) audio.start(settings.audioVolume / 100f) else audio.stop()
    }

    private fun applyInputRedirection() {
        val ip = session?.consoleIp() ?: settings.consoleIp.takeIf { it.isNotBlank() }
        if (settings.inputRedirection && ip != null) {
            if (sender?.consoleAddress != ip) {
                sender?.stop()
                sender = try {
                    InputRedirectionSender(ip, onThreadStart = ::boostRealtimeThread).also { it.start() }
                } catch (e: Exception) {
                    AppLog.e("Input redirection", e)
                    null
                }
                AppLog.i("Input Redirection → $ip:${InputFrame.PORT}")
            }
        } else {
            sender?.stop()
            sender = null
        }
    }

    // ------------------------------------------------------------------ session callbacks (background threads)

    /** Generation of the current session: callbacks of a stopped session are ignored (stop() no longer joins its threads). */
    @Volatile private var sessionGen = 0

    private inner class SessionCallbacks(private val gen: Int) : NtrSession.Listener {
        private fun current() = gen == sessionGen

        override fun onStateChanged(state: ConnectionState, detail: String?) {
            if (!current()) return
            AppLog.i("Estado: ${state.label}${detail?.let { " — $it" } ?: ""}")
            main.post { if (current()) renderState(state, detail) }
        }

        override fun onVideoFrame(info: VideoFrameInfo, data: ByteArray, length: Int) {
            if (!current()) return
            if (info.screen == Screen.TOP) framesTop++ else framesBottom++
            // Do not waste CPU decoding or GPU drawing a screen hidden by the current view mode.
            val mode = settings.layout.viewMode
            if (mode == ViewMode.TOP_ONLY && info.screen == Screen.BOTTOM) return
            if (mode == ViewMode.BOTTOM_ONLY && info.screen == Screen.TOP) return
            mailbox.offer(info, data, length)
        }

        override fun onAudioFrame(pcm: ByteArray, offset: Int, silenceFramesBefore: Int) {
            if (current()) audio.write(pcm, offset, silenceFramesBefore)
        }

        override fun onConsoleAddressLearned(ip: String) {
            if (!current()) return
            AppLog.i("Consola detectada en $ip")
            main.post {
                if (!current()) return@post
                update { it.rememberConsoleIp(ip) }
                applyInputRedirection()
                showToast("Consola detectada: $ip")
            }
        }

        override fun onControlUpdateFailed(reason: String) {
            if (!current()) return
            AppLog.w("No se pudo enviar cambio a NTR-HR por TCP 8000: $reason")
            main.post {
                showToast(
                    "Sin canal TCP con NTR-HR ($reason): este ajuste no llegó a la consola. Cámbialo en la 3DS (X+Y → Remote Play).",
                    5000,
                )
            }
        }

        override fun onLog(message: String) = AppLog.i(message)
    }

    private fun renderState(state: ConnectionState, detail: String?) {
        if (state == ConnectionState.STREAMING) {
            statusPanel.visibility = View.GONE
            if (!menuVisible) surface.requestFocus()
            return
        }
        statusPanel.visibility = View.VISIBLE
        val (badgeBg, badgeColor) = when (state) {
            ConnectionState.ERROR -> R.drawable.badge_err to R.color.error
            ConnectionState.RECONNECTING -> R.drawable.badge_warn to R.color.warn
            else -> R.drawable.pill_value_bg to R.color.accent
        }
        statusBadge.text = state.label.uppercase(Locale.getDefault())
        statusBadge.setBackgroundResource(badgeBg)
        statusBadge.setTextColor(getColor(badgeColor))

        val ip = settings.consoleIp.ifBlank { "—" }
        statusText.text = buildString {
            if (state == ConnectionState.CONNECTING || state == ConnectionState.CONNECTED) {
                append("Consola 3DS: $ip  ·  UDP ${settings.viewerPort}")
            }
            detail?.let {
                if (isNotEmpty()) append("\n")
                append(it)
            }
            if (state == ConnectionState.SEARCHING) {
                NetworkInfo.local(this@StreamActivity)?.let {
                    if (isNotEmpty()) append("\n\n")
                    append("Viewer IP para NTR-HR: ${it.ip}  ·  puerto ${settings.viewerPort}")
                }
            }
            if (isNotEmpty()) append("\n\n")
            append(ConnectionChecklist.format(checklist()))
        }
        if (!menuVisible && statusPanel.findFocus() == null) statusRetryBtn.requestFocus()
    }

    private fun checklist(): List<CheckItem> {
        val s = session
        return ConnectionChecklist.evaluate(
            ConnectionChecklist.Inputs(
                mode = settings.connectMode,
                state = s?.state ?: ConnectionState.DISCONNECTED,
                diag = s?.diagnostics ?: SessionDiagnostics(),
                framesCompleted = s?.assemblerStats?.framesCompleted ?: 0,
                recentFrames = s?.state == ConnectionState.STREAMING,
                framesPresented = renderer.presentedFrames,
                inputRedirectionEnabled = settings.inputRedirection,
                inputRedirectionTarget = sender?.consoleAddress,
                unsupported = when (s?.unsupportedKind) {
                    PacketKind.RELIABLE_STREAM -> "Reliable Stream (no soportado): en NTR-HR elige JPEG UDP"
                    PacketKind.VIDEO_LOSSLESS -> "Lossless/Uncompressed (no soportado): en NTR-HR elige JPEG UDP"
                    else -> null
                },
            ),
        )
    }

    // ------------------------------------------------------------------ input

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isGamepad = GamepadTracker.isGameControllerEvent(event)
        if (menuVisible || statusPanel.visibility == View.VISIBLE) {
            if (isGamepad) {
                val c = GamepadTracker.controlFor(code)
                if (c != null && settings.mapping.actionFor(c) == Action.OPEN_MENU && menuVisible) {
                    if (event.action == KeyEvent.ACTION_UP) showMenu(false)
                    return true
                }
                if (code == KeyEvent.KEYCODE_BUTTON_B && event.action == KeyEvent.ACTION_UP && menuVisible) {
                    showMenu(false)
                    return true
                }
            }
            if (code == KeyEvent.KEYCODE_BACK && menuVisible) {
                if (event.action == KeyEvent.ACTION_UP) showMenu(false)
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (isGamepad && tracker.onKey(event)) {
            onPadChanged(eventNanos(event.eventTime))
            return true
        }
        // TV remote / keyboard
        if (settings.tvRemoteAsPad) {
            val c = when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> PadControl.DPAD_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> PadControl.DPAD_DOWN
                KeyEvent.KEYCODE_DPAD_LEFT -> PadControl.DPAD_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> PadControl.DPAD_RIGHT
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> PadControl.EAST // 3DS "A" position
                else -> null
            }
            if (c != null) {
                if (event.action == KeyEvent.ACTION_DOWN) remoteHeld += c else if (event.action == KeyEvent.ACTION_UP) remoteHeld -= c
                onPadChanged()
                return true
            }
        }
        when (code) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (event.action == KeyEvent.ACTION_UP) showMenu(true)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!menuVisible && statusPanel.visibility != View.VISIBLE && tracker.onMotion(event)) {
            onPadChanged(eventNanos(event.eventTime))
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun padSnapshot(): PadSnapshot {
        var p = tracker.snapshot()
        if (remoteHeld.isNotEmpty()) p = p.copy(held = p.held + remoteHeld)
        return p
    }

    /** Evaluates Select+Start 1 s hold timer; returns true if the menu was opened. */
    private fun checkMenuCombo(held: Set<PadControl>): Boolean {
        val combo = PadControl.SELECT in held && PadControl.START in held
        if (combo) {
            val now = SystemClock.uptimeMillis()
            if (comboStart == 0L) {
                comboStart = now
            } else if (now - comboStart >= 1000L) {
                comboStart = 0L
                sender?.neutralize()
                showMenu(true)
                return true
            }
        } else {
            comboStart = 0L
        }
        return false
    }

    /** Maps the current controller state and sends it (called on every input event and every tick). */
    /** Android event time (uptimeMillis, same monotonic clock) -> System.nanoTime() domain. */
    private fun eventNanos(eventUptimeMs: Long): Long =
        System.nanoTime() - (SystemClock.uptimeMillis() - eventUptimeMs).coerceAtLeast(0) * 1_000_000

    private fun onPadChanged(eventNanos: Long = 0L) {
        if (menuVisible || statusPanel.visibility == View.VISIBLE) return
        var pad = padSnapshot()
        val s = settings
        var mapping = s.mapping
        val usesRight = cursorMode && s.cursorStick == CursorStick.RIGHT_STICK
        if (cursorMode) {
            mapping = mapping.with(s.touchButton, Action.TOUCH)
            when (s.cursorStick) {
                CursorStick.LEFT_STICK -> pad = pad.copy(leftX = 0f, leftY = 0f)
                CursorStick.DPAD -> pad = pad.copy(
                    held = pad.held - setOf(PadControl.DPAD_UP, PadControl.DPAD_DOWN, PadControl.DPAD_LEFT, PadControl.DPAD_RIGHT),
                    hatX = 0f, hatY = 0f,
                )
                CursorStick.RIGHT_STICK -> {}
            }
        }
        val r = InputMapper.map(
            pad, mapping,
            StickSettings(s.circleDeadzone, s.circleSensitivity),
            StickSettings(s.cStickDeadzone, s.cStickSensitivity),
            s.allowHome, usesRight, if (cursorMode) cursor.touchPoint() else null,
        )
        // Edge-triggered app actions
        if (r.app.openMenu && !lastActions.openMenu) {
            lastActions = r.app
            sender?.neutralize()
            showMenu(true)
            return
        }
        if (r.app.toggleTouchCursor && !lastActions.toggleTouchCursor) setCursorMode(!cursorMode)
        lastActions = r.app
        if (checkMenuCombo(pad.effectiveHeld())) return

        renderer.cursorPressed = r.app.touchPressed && cursorMode
        sender?.update(r.frame, eventNanos)
    }

    private fun setCursorMode(on: Boolean) {
        if (on && settings.layout.viewMode == ViewMode.TOP_ONLY) {
            showToast("El cursor táctil necesita ver la pantalla inferior")
            return
        }
        if (!settings.touchCursorEnabled && on) return
        cursorMode = on
        renderer.cursor = if (on) cursor.x to cursor.y else null
        showToast(if (on) "Cursor táctil ON: mueve con ${settings.cursorStick.label}, toca con ${settings.touchButton.label}" else "Cursor táctil OFF")
    }

    /** ~60 Hz: moves the touch cursor and checks Select+Start hold combo even when held still. */
    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = ((now - lastTickNanos) / 1e9f).coerceIn(0f, 0.1f)
            lastTickNanos = now
            if (!menuVisible && statusPanel.visibility != View.VISIBLE) {
                val p = padSnapshot()
                if (comboStart != 0L && checkMenuCombo(p.effectiveHeld())) {
                    main.postDelayed(this, 16)
                    return
                }
                if (cursorMode) {
                    val (dx, dy) = when (settings.cursorStick) {
                        CursorStick.RIGHT_STICK -> StickMath.shape(p.rightX, p.rightY, 0.15f, 1f)
                        CursorStick.LEFT_STICK -> StickMath.shape(p.leftX, p.leftY, 0.15f, 1f)
                        CursorStick.DPAD -> {
                            val h = p.effectiveHeld()
                            val x = (if (PadControl.DPAD_RIGHT in h) 1f else 0f) - (if (PadControl.DPAD_LEFT in h) 1f else 0f)
                            val y = (if (PadControl.DPAD_DOWN in h) 1f else 0f) - (if (PadControl.DPAD_UP in h) 1f else 0f)
                            x to y
                        }
                    }
                    if (dx != 0f || dy != 0f) {
                        cursor.move(dx, dy, dt, settings.cursorSpeed.toFloat(), settings.layout.bottomRotation)
                        renderer.cursor = cursor.x to cursor.y
                        onPadChanged()
                    }
                }
            }
            main.postDelayed(this, 16)
        }
    }

    override fun onInputDeviceAdded(deviceId: Int) {
        val d = InputDevice.getDevice(deviceId) ?: return
        if (GamepadTracker.isGameController(d)) {
            AppLog.i("Mando conectado: ${GamepadTracker.describe(d)}")
            showToast("Mando conectado: ${d.name}")
        }
    }

    override fun onInputDeviceRemoved(deviceId: Int) {
        if (tracker.onDeviceRemoved(deviceId)) {
            sender?.neutralize() // release every button on the 3DS immediately
            comboStart = 0L
            AppLog.w("Mando activo desconectado; entradas liberadas")
            showToast("Mando desconectado: botones liberados")
        }
    }

    override fun onInputDeviceChanged(deviceId: Int) {}

    // ------------------------------------------------------------------ network & HUD

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) {
                networkLost = true
                AppLog.w("Red perdida")
                main.post { showToast("Red perdida: esperando reconexión…", 4000) }
            }

            override fun onAvailable(network: Network) {
                AppLog.i("Red disponible")
                if (networkLost) {
                    networkLost = false
                    main.post {
                        val s = session
                        when (s?.state) {
                            ConnectionState.ERROR -> {
                                showToast("Red recuperada: reconectando…")
                                restartSession()
                            }
                            ConnectionState.RECONNECTING -> {
                                showToast("Red recuperada: reintentando…")
                                s.reconnectNow()
                            }
                            else -> {}
                        }
                    }
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            AppLog.e("NetworkCallback", e)
        }
    }

    private fun unregisterNetworkCallback() {
        val cb = netCallback ?: return
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        netCallback = null
    }

    /** Settings chosen in 3DS2TV vs. what was actually written to NTR-HR (it never acknowledges). */
    private fun requestState(s: NtrSession?): String {
        if (s == null) return "—"
        if (s.config.mode == ConnectMode.PASSIVE) return "modo pasivo: ajustes en la 3DS"
        val sent = s.lastSentRequest ?: return "sin TCP: calidad/QoS no aplicadas"
        val base = "calidad ${sent.jpegQuality} · QoS ${sent.qosMbps} Mbps" + if (sent.audio) " · audio" else ""
        val adapt = if (settings.adaptiveQuality) {
            String.format(Locale.US, " · adaptativa (pérdida %.0f %%)", adaptive.lastLossRatio * 100)
        } else {
            ""
        }
        val stateSuffix = when {
            s.requestPending -> " (cambio pendiente)"
            !s.controlConnected -> " (TCP cerrado tras enviar)"
            else -> " escrita en TCP (NTR no confirma)"
        }
        return base + stateSuffix + adapt
    }

    private fun buildStats(refreshRates: Boolean = true): StreamStats {
        val s = session
        val now = System.nanoTime()
        fun rate(m: RateMeter, v: Long) = if (refreshRates) m.update(v, now) else m.rate
        val st = s?.assemblerStats
        val decP = decoder?.decodeMs?.percentiles()
        val r2dP = renderer.receiveToDisplayMs.percentiles()
        val drawP = renderer.drawMs.percentiles()
        val inpP = sender?.eventToSendMs?.percentiles()
        val audioState = when {
            !settings.audioEnabled -> "desactivado"
            audio.error != null -> "error: ${audio.error}"
            (s?.audioPackets ?: 0) == 0L -> "activado, sin paquetes (¿NTR-HR < 0.3.8 o juego CSND?)"
            else -> "recibiendo · perdidos ${s?.audioFramesLost} · descartados ${audio.droppedFrames}"
        }
        val inputState = when {
            !settings.inputRedirection -> "desactivado"
            sender == null -> "sin IP de consola"
            sender?.lastError != null -> "error: ${sender?.lastError}"
            else -> "→ ${sender?.consoleAddress}:4950 · ${sender?.packetsSent} enviados (UDP sin confirmación)" + if (cursorMode) " · cursor táctil" else ""
        }
        val controller = tracker.activeDeviceName ?: "ninguno activo (pulsa un botón)"
        val transport = when (s?.unsupportedKind) {
            PacketKind.RELIABLE_STREAM -> "Reliable Stream detectado (no soportado)"
            PacketKind.VIDEO_LOSSLESS -> "Lossless detectado (no soportado)"
            else -> "JPEG Compat · UDP ${settings.viewerPort}"
        }
        return StreamStats(
            state = s?.state ?: ConnectionState.DISCONNECTED,
            transport = transport,
            receivedFpsTop = rate(fpsTop, framesTop),
            receivedFpsBottom = rate(fpsBottom, framesBottom),
            displayedFps = rate(fpsShown, renderer.presentedFrames),
            kbps = rate(kbps, st?.bytes ?: 0) * 8 / 1000,
            framesIncomplete = st?.framesIncomplete ?: 0,
            framesDroppedBeforeDecode = mailbox.droppedBeforeDecode,
            framesDecodeErrors = decoder?.errors ?: 0,
            invalidPackets = st?.invalidPackets ?: 0,
            decodeMsAvg = decP?.p50,
            receiveToDisplayMsAvg = r2dP?.p50,
            audio = audioState,
            input = inputState,
            controller = controller,
            framesCompleted = st?.framesCompleted ?: 0,
            controlConnected = s?.controlConnected ?: false,
            decodeP95Ms = decP?.p95,
            drawP95Ms = drawP?.p95,
            receiveToDisplayP95Ms = r2dP?.p95,
            inputSendP50Ms = inpP?.p50,
            inputSendP95Ms = inpP?.p95,
            requestState = requestState(s),
            stalePackets = st?.stalePackets ?: 0,
            displayLatencyMeasured = renderer.latencyIsMeasured,
        )
    }

    private fun updateMenuStatusPill(st: StreamStats) {
        val (text, bg, color) = when {
            st.state == ConnectionState.STREAMING && st.controlConnected ->
                Triple("● ${st.displayedFps.toInt()} fps · TCP OK", R.drawable.pill_on_bg, R.color.ok)
            st.state == ConnectionState.STREAMING && settings.connectMode == ConnectMode.PASSIVE ->
                Triple("● ${st.displayedFps.toInt()} fps · Pasivo", R.drawable.pill_on_bg, R.color.ok)
            st.state == ConnectionState.STREAMING ->
                Triple("⚠ ${st.displayedFps.toInt()} fps · Sin TCP", R.drawable.badge_warn, R.color.warn)
            st.state == ConnectionState.ERROR ->
                Triple("✖ Error", R.drawable.badge_err, R.color.error)
            else ->
                Triple("… ${st.state.label}", R.drawable.pill_value_bg, R.color.accent)
        }
        menuStatusPill.text = text
        menuStatusPill.setBackgroundResource(bg)
        menuStatusPill.setTextColor(getColor(color))
    }

    private var hudTicks = 0

    /** Once per second: adapt the JPEG quality to the measured frame loss (only while TCP control is live). */
    private fun adaptQuality() {
        val s = session ?: return
        if (!settings.adaptiveQuality || s.state != ConnectionState.STREAMING || !s.controlConnected || s.lastSentRequest == null) return
        val st = s.assemblerStats
        val q = adaptive.onWindow(st.framesCompleted, st.framesIncomplete) ?: return
        AppLog.i(String.format(Locale.US, "Calidad adaptativa: %d (pérdida de frames %.0f %%)", q, adaptive.lastLossRatio * 100))
        s.updateRequest(effectiveRequest())
    }

    private val hudUpdater = object : Runnable {
        override fun run() {
            val st = buildStats()
            app.lastStats = st
            if (++hudTicks % 2 == 0) adaptQuality()
            SessionProbe.state = st.state
            SessionProbe.presentedFrames = renderer.presentedFrames
            SessionProbe.decodedFrames = decoder?.decoded ?: 0
            SessionProbe.timedOutLatchReports = renderer.timedOutLatchReports
            SessionProbe.lateLatchReports = renderer.lateLatchReports
            SessionProbe.decodeErrors = decoder?.errors ?: 0
            SessionProbe.surfaceWidth = surface.width
            if (settings.showHud) {
                hud.text = if (settings.hudCompact) {
                    formatCompactStats(st, settings.connectMode)
                } else {
                    formatStats(st) + "\n\n" + ConnectionChecklist.format(checklist())
                }
            }
            if (menuVisible) updateMenuStatusPill(st)
            if (statusPanel.visibility == View.VISIBLE) session?.let { renderState(it.state, it.stateDetail) }
            main.postDelayed(this, 500)
        }
    }

    companion object {
        fun formatCompactStats(st: StreamStats, mode: ConnectMode): String {
            fun f1(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
            val mbps = String.format(Locale.US, "%.1f", st.kbps / 1000.0)
            val loss = String.format(Locale.US, "%.1f%%", st.incompletePercent)
            val tcp = when {
                mode == ConnectMode.PASSIVE -> "PASIVO"
                st.controlConnected -> "TCP OK"
                else -> "SIN TCP"
            }
            return "TOP ${st.receivedFpsTop.toInt()} · BOT ${st.receivedFpsBottom.toInt()} · TV ${st.displayedFps.toInt()} fps  |  " +
                "$mbps Mbps  |  dec ${f1(st.decodeMsAvg)} ms · disp ${f1(st.receiveToDisplayMsAvg)} ms  |  perd $loss  |  $tcp"
        }

        fun formatStats(st: StreamStats): String = buildString {
            fun f(v: Double?) = v?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
            appendLine("Estado: ${st.state.label}  ·  ${st.transport}  ·  TCP ${if (st.controlConnected) "conectado" else "cerrado"}")
            appendLine("FPS recibidos  sup ${f(st.receivedFpsTop)}  inf ${f(st.receivedFpsBottom)}")
            appendLine("FPS mostrados (frames nuevos) ${f(st.displayedFps)}")
            appendLine("Bitrate ${f(st.kbps)} kbit/s")
            appendLine(
                "Frames ok ${st.framesCompleted}  incompletos ${st.framesIncomplete} (${f(st.incompletePercent)}%)  " +
                    "descartados ${st.framesDroppedBeforeDecode}  errores ${st.framesDecodeErrors}",
            )
            appendLine("Decodificación p50 ${f(st.decodeMsAvg)} / p95 ${f(st.decodeP95Ms)} ms  ·  dibujo p95 ${f(st.drawP95Ms)} ms")
            appendLine("Recepción→${if (st.displayLatencyMeasured) "pantalla" else "publicado"} p50 ${f(st.receiveToDisplayMsAvg)} / p95 ${f(st.receiveToDisplayP95Ms)} ms  ·  frames viejos descartados ${st.stalePackets}")
            appendLine("Mando→envío p50 ${f(st.inputSendP50Ms)} / p95 ${f(st.inputSendP95Ms)} ms (solo este dispositivo)")
            appendLine("NTR-HR: ${st.requestState}")
            appendLine("Audio: ${st.audio}")
            appendLine("Input: ${st.input}")
            append("Mando: ${st.controller}")
        }
    }
}
