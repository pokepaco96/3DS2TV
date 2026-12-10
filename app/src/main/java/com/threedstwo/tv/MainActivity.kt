package com.threedstwo.tv

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.threedstwo.tv.core.session.ConnectMode
import com.threedstwo.tv.core.settings.StreamPreset
import com.threedstwo.tv.core.util.Ipv4
import com.threedstwo.tv.input.GamepadTracker
import com.threedstwo.tv.net.NetworkInfo
import com.threedstwo.tv.ui.OptionList
import com.threedstwo.tv.ui.Ui

/** Home dashboard for Android TV: quick connect, recent IPs, performance presets and main navigation. */
class MainActivity : Activity(), InputManager.InputDeviceListener {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private lateinit var ipField: EditText
    private lateinit var connectBtn: View
    private lateinit var recentRow: LinearLayout
    private lateinit var quickOptions: OptionList
    private lateinit var presetNote: TextView
    private lateinit var info: TextView
    private lateinit var status: TextView
    private lateinit var netBadge: TextView
    private lateinit var padBadge: TextView
    private val main = Handler(Looper.getMainLooper())
    private val app get() = ThreeDsTvApp.of(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val page = Ui.column(this).apply {
            val ph = Ui.dp(context, 48f)
            val pv = Ui.dp(context, 30f)
            setPadding(ph, pv, ph, pv)
        }

        // Top bar: brand + live status badges
        val topBar = Ui.row(this).apply { setPadding(0, 0, 0, Ui.dp(context, 22f)) }
        val brandCol = Ui.column(this)
        val titleRow = Ui.row(this)
        titleRow.addView(Ui.title(this, "3DS2TV", 38f))
        titleRow.addView(
            Ui.pill(this, "v${BuildInfo.versionName(this)}", R.drawable.pill_value_bg, R.color.accent, 12f).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = Ui.dp(this@MainActivity, 12f)
                }
            },
        )
        brandCol.addView(titleRow)
        brandCol.addView(Ui.text(this, "New Nintendo 3DS (NTR-HR) en tu televisor · mandos vía Luma3DS", 15f, R.color.text_dim))
        topBar.addView(brandCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val badges = Ui.row(this)
        netBadge = Ui.pill(this, "Comprobando red…", R.drawable.pill_off_bg, R.color.text_dim, 13f)
        padBadge = Ui.pill(this, "Sin mando", R.drawable.pill_off_bg, R.color.text_dim, 13f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = Ui.dp(this@MainActivity, 10f)
            }
        }
        badges.addView(netBadge)
        badges.addView(padBadge)
        topBar.addView(badges)
        page.addView(topBar)

        // Two-column dashboard
        val body = Ui.row(this).apply { gravity = Gravity.TOP }

        // Left: Quick Connect hero card
        val leftCard = Ui.card(this, 24f)
        leftCard.addView(
            TextView(this).apply {
                text = "CONEXIÓN RÁPIDA"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.08f
                setTextColor(getColor(R.color.accent))
            },
        )
        leftCard.addView(
            Ui.text(this, "IP de la New 3DS (menú NTR-HR con X+Y → Remote Play)", 15f, R.color.text_dim)
                .apply { setPadding(0, Ui.dp(context, 8f), 0, Ui.dp(context, 6f)) },
        )
        ipField = EditText(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = "192.168.1.50"
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_GO
            setBackgroundResource(R.drawable.input_bg)
            val ph = Ui.dp(context, 18f)
            val pv = Ui.dp(context, 12f)
            setPadding(ph, pv, ph, pv)
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.text_dim))
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    connect(); true
                } else false
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) post { setSelection(text.length) }
            }
        }
        leftCard.addView(ipField, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        recentRow = Ui.row(this).apply {
            setPadding(0, Ui.dp(context, 10f), 0, 0)
            visibility = View.GONE
        }
        leftCard.addView(recentRow)

        connectBtn = Ui.primaryButton(this, "▶  Conectar ahora") { connect() }
        leftCard.addView(connectBtn)

        val quickCol = Ui.column(this).apply { setPadding(0, Ui.dp(context, 6f), 0, 0) }
        quickOptions = OptionList(this, quickCol)
        quickOptions.choice(
            "Perfil de rendimiento",
            StreamPreset.SELECTABLE,
            { app.loadSettings().activePreset() },
            { it.label },
        ) { p ->
            app.saveSettings(app.loadSettings().withPreset(p))
            refresh()
        }
        quickOptions.choice(
            "Modo de conexión",
            ConnectMode.entries,
            { app.loadSettings().connectMode },
            { if (it == ConnectMode.ACTIVE) "Activo (TCP 8000)" else "Pasivo (desde 3DS)" },
        ) { mode ->
            app.saveSettings(app.loadSettings().copy(connectMode = mode))
            refresh()
        }
        leftCard.addView(quickCol)

        presetNote = Ui.text(this, "", 13f, R.color.text_dim).apply { setPadding(Ui.dp(context, 4f), Ui.dp(context, 8f), 0, 0) }
        leftCard.addView(presetNote)

        status = Ui.text(this, "", 15f, R.color.warn).apply { setPadding(Ui.dp(context, 4f), Ui.dp(context, 6f), 0, 0) }
        leftCard.addView(status)

        // Right: Navigation tiles + live network info card
        val rightCol = Ui.column(this).apply { setPadding(Ui.dp(context, 28f), 0, 0, 0) }
        rightCol.addView(
            Ui.navCard(
                this,
                "⚙",
                "Imagen y rendimiento",
                "Pantallas, perfiles baja latencia, VSync, 16-bit, calidad JPEG y QoS",
            ) { startActivity(Intent(this, SettingsActivity::class.java)) },
        )
        rightCol.addView(
            Ui.navCard(
                this,
                "🎮",
                "Mandos y pantalla táctil",
                "Mapeo de botones, sticks, cursor táctil y probador en vivo",
            ) { startActivity(Intent(this, ControllerActivity::class.java)) },
        )
        rightCol.addView(
            Ui.navCard(
                this,
                "📊",
                "Diagnóstico y prueba de red",
                "Prueba de conexión (12 s), métricas de sesión y exportación de logs",
            ) { startActivity(Intent(this, DiagnosticsActivity::class.java)) },
        )
        rightCol.addView(
            Ui.navCard(
                this,
                "❓",
                "Cómo preparar la New 3DS",
                "Guía rápida para Luma3DS, NTR-HR (JPEG UDP) y Rosalina",
            ) { startActivity(Intent(this, HelpActivity::class.java)) },
        )

        val infoCard = Ui.card(this, 16f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(this@MainActivity, 12f)
            }
        }
        info = Ui.text(this, "", 13f, R.color.text_dim)
        infoCard.addView(info)
        rightCol.addView(infoCard)

        body.addView(leftCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.08f))
        body.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(body)

        setContentView(Ui.scroll(this, page))
    }

    private fun defaultIpPrefix(): String = Ipv4.defaultPrefix(NetworkInfo.local(this)?.ip)

    override fun onResume() {
        super.onResume()
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(this, main)
        // Hardware lab (debug builds only): `am start ... --ez lab_autostart true` opens the stream directly.
        if (BuildConfig.DEBUG && intent.getBooleanExtra(LabHooks.EXTRA_AUTOSTART, false)) {
            intent.removeExtra(LabHooks.EXTRA_AUTOSTART)
            startActivity(Intent(this, StreamActivity::class.java))
            return
        }
        val s = app.loadSettings()
        if (ipField.text.isNullOrBlank()) {
            val initial = s.consoleIp.ifBlank { defaultIpPrefix() }
            ipField.setText(initial)
            ipField.setSelection(initial.length)
        }
        refresh()
        val currentIp = ipField.text.toString().trim()
        if (Ipv4.isValidHostAddress(currentIp)) connectBtn.requestFocus() else ipField.requestFocus()
    }

    override fun onPause() {
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(this)
        super.onPause()
    }

    private fun refresh() {
        val s = app.loadSettings()
        quickOptions.refreshAll()
        refreshRecentChips(s.recentIpList())
        refreshBadges()

        val preset = s.activePreset()
        presetNote.text = buildString {
            append("${preset.summary}  ·  ${s.colorFormat.label}  ·  ${s.syncMode.label}")
        }

        val local = NetworkInfo.local(this)
        info.text = buildString {
            if (local == null) {
                append("Sin red Wi-Fi/Ethernet. Conecta el Chromecast a la misma red local que la 3DS.")
            } else {
                append("Viewer IP (Chromecast): ${local.ip}/${local.prefixLength} (${local.transport})\n")
                append("Puertos locales: TCP 8000 → 3DS  ·  UDP ${s.viewerPort} ← vídeo JPEG  ·  UDP 4950 → mandos\n")
                append("Input Redirection: ${if (s.inputRedirection) "activado (actívalo también en Rosalina)" else "desactivado"}")
            }
        }
        status.text = ""
    }

    private fun refreshRecentChips(ips: List<String>) {
        recentRow.removeAllViews()
        if (ips.isEmpty()) {
            recentRow.visibility = View.GONE
            return
        }
        recentRow.visibility = View.VISIBLE
        recentRow.addView(
            Ui.text(this, "Recientes:", 13f, R.color.text_dim).apply {
                setPadding(0, 0, Ui.dp(context, 8f), 0)
            },
        )
        for (ip in ips.take(3)) {
            recentRow.addView(
                Ui.chip(this, ip) {
                    ipField.setText(ip)
                    ipField.setSelection(ip.length)
                    connectBtn.requestFocus()
                },
            )
        }
    }

    private fun refreshBadges() {
        val local = NetworkInfo.local(this)
        if (local == null) {
            netBadge.text = "✖ Sin red"
            netBadge.setBackgroundResource(R.drawable.badge_err)
            netBadge.setTextColor(getColor(R.color.error))
        } else {
            netBadge.text = "● ${local.transport} ${local.ip}"
            netBadge.setBackgroundResource(R.drawable.pill_on_bg)
            netBadge.setTextColor(getColor(R.color.ok))
        }
        val pads = InputDevice.getDeviceIds().toList()
            .mapNotNull { InputDevice.getDevice(it) }
            .filter { GamepadTracker.isGameController(it) }
        if (pads.isEmpty()) {
            padBadge.text = "🎮 Sin mando"
            padBadge.setBackgroundResource(R.drawable.pill_off_bg)
            padBadge.setTextColor(getColor(R.color.text_dim))
        } else {
            val label = if (pads.size == 1) (pads.first().name ?: "Mando").take(22) else "${pads.size} mandos"
            padBadge.text = "🎮 $label"
            padBadge.setBackgroundResource(R.drawable.pill_on_bg)
            padBadge.setTextColor(getColor(R.color.ok))
        }
    }

    private fun connect() {
        val s = app.loadSettings()
        val ip = ipField.text.toString().trim()
        val local = NetworkInfo.local(this)
        if (s.connectMode == ConnectMode.PASSIVE && (ip.isEmpty() || ip == defaultIpPrefix() || ip == Ipv4.FALLBACK_PREFIX)) {
            app.saveSettings(s.copy(consoleIp = ""))
            startActivity(Intent(this, StreamActivity::class.java))
            return
        }
        if (!Ipv4.isValidHostAddress(ip)) {
            status.text = "IP no válida. Usa el formato 192.168.1.50 (la ves en el menú NTR-HR con X+Y)."
            ipField.requestFocus()
            return
        }
        if (local != null && !Ipv4.sameSubnet(ip, local.ip, local.prefixLength)) {
            status.text = "Aviso: $ip no está en la subred de este dispositivo (${local.ip}/${local.prefixLength}). Intentando igualmente…"
            AppLog.w(status.text.toString())
        }
        app.saveSettings(s.rememberConsoleIp(ip))
        startActivity(Intent(this, StreamActivity::class.java))
    }

    override fun onInputDeviceAdded(deviceId: Int) = refreshBadges()
    override fun onInputDeviceRemoved(deviceId: Int) = refreshBadges()
    override fun onInputDeviceChanged(deviceId: Int) = refreshBadges()
}
