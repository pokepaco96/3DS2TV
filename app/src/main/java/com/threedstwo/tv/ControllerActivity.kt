package com.threedstwo.tv

import android.app.Activity
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.threedstwo.tv.core.input.Action
import com.threedstwo.tv.core.input.ButtonMapping
import com.threedstwo.tv.core.input.InputMapper
import com.threedstwo.tv.core.input.MappingPreset
import com.threedstwo.tv.core.input.PadControl
import com.threedstwo.tv.core.input.StickSettings
import com.threedstwo.tv.core.settings.AppSettings
import com.threedstwo.tv.core.settings.CursorStick
import com.threedstwo.tv.input.GamepadTracker
import com.threedstwo.tv.ui.OptionList
import com.threedstwo.tv.ui.Ui
import java.util.Locale

/** Controller selection, remapping, sticks, touch cursor and a live tester. */
class ControllerActivity : Activity(), InputManager.InputDeviceListener {
    private lateinit var s: AppSettings
    private lateinit var options: OptionList
    private lateinit var devicesText: TextView
    private lateinit var testText: TextView
    private val tracker = GamepadTracker()
    private var testing = false
    private var comboStart = 0L
    private val app get() = ThreeDsTvApp.of(this)
    private val main = Handler(Looper.getMainLooper())

    private fun update(f: (AppSettings) -> AppSettings) {
        s = f(s)
        app.saveSettings(s)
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
                "Mandos y pantalla táctil",
                "Configura botones, sticks, cursor virtual y comprueba tu mando en directo",
            ),
        )
        val m = OptionList(this, col)
        options = m

        m.header("Mandos detectados")
        val devCard = Ui.card(this, 16f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(this@ControllerActivity, 6f)
                bottomMargin = Ui.dp(this@ControllerActivity, 6f)
            }
        }
        devicesText = Ui.text(this, "", 15f, R.color.text)
        devCard.addView(devicesText)
        col.addView(devCard)

        val firstRow = m.choice("Mando principal", listOf("") + gamepads().map { it.descriptor }, { s.preferredController }, { d ->
            if (d.isEmpty()) "El primero que pulse un botón" else gamepads().firstOrNull { it.descriptor == d }?.name ?: "(desconectado)"
        }) { v -> update { it.copy(preferredController = v) } }

        m.action(
            "🎮  Probar mando en vivo",
            subtitle = "Salir con BACK del mando de TV o manteniendo Select + Start 1 s",
            primary = true,
        ) { setTesting(true) }

        testText = Ui.text(this, "", 16f, R.color.text).apply {
            typeface = Typeface.MONOSPACE
            setBackgroundResource(R.drawable.panel_bg)
            val p = Ui.dp(context, 20f)
            setPadding(p, p, p, p)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(this@ControllerActivity, 10f)
            }
        }
        col.addView(testText)

        m.header("Mapeo de botones")
        m.choice("Perfil", MappingPreset.entries, { s.mappingPreset }, { it.label }) { v ->
            update { it.copy(mappingPreset = v, mapping = ButtonMapping.preset(v)) }
            m.refreshAll()
        }
        m.action("Intercambiar A/B y X/Y", subtitle = "Alterna distribución Nintendo ↔ Xbox rápidamente") {
            update { it.copy(mapping = it.mapping.swapFaceButtons()) }
            m.refreshAll()
        }
        m.note("Pulsa ◀ ▶ (o OK) sobre cada control para cambiar su función en la 3DS.")
        for (c in PadControl.entries) {
            m.choice(c.label, Action.entries, { s.mapping.actionFor(c) }, { it.label }) { v -> update { it.copy(mapping = it.mapping.with(c, v)) } }
        }
        m.note("Menú de 3DS2TV: control asignado a \"Abrir menú\" (por defecto L3), Select+Start 1 s, o BACK del mando de TV.")

        m.header("Sticks")
        m.intRange("Zona muerta Circle Pad", 0..50 step 5, { (s.circleDeadzone * 100).toInt().roundTo5() }, " %") { v -> update { it.copy(circleDeadzone = v / 100f) } }
        m.intRange("Sensibilidad Circle Pad", 50..200 step 10, { (s.circleSensitivity * 100).toInt().roundTo10() }, " %") { v -> update { it.copy(circleSensitivity = v / 100f) } }
        m.intRange("Zona muerta C-Stick", 0..50 step 5, { (s.cStickDeadzone * 100).toInt().roundTo5() }, " %") { v -> update { it.copy(cStickDeadzone = v / 100f) } }
        m.intRange("Sensibilidad C-Stick", 50..200 step 10, { (s.cStickSensitivity * 100).toInt().roundTo10() }, " %") { v -> update { it.copy(cStickSensitivity = v / 100f) } }

        m.header("Pantalla táctil (cursor virtual)")
        m.toggle("Permitir cursor táctil", { s.touchCursorEnabled }) { v -> update { it.copy(touchCursorEnabled = v) } }
        m.choice("Mover cursor con", CursorStick.entries, { s.cursorStick }, { it.label }) { v -> update { it.copy(cursorStick = v) } }
        m.choice("Botón para tocar", PadControl.entries, { s.touchButton }, { it.label }) { v -> update { it.copy(touchButton = v) } }
        m.intRange("Velocidad del cursor", 100..800 step 50, { s.cursorSpeed.roundTo50() }, " px/s") { v -> update { it.copy(cursorSpeed = v) } }
        m.note("Activa/desactiva el cursor con el control asignado (por defecto R3) o desde el menú en juego.")

        m.header("Seguridad y mando de TV")
        m.toggle(
            "Permitir botón HOME de la 3DS",
            { s.allowHome },
            subtitle = "Desactivado por defecto para evitar salir del juego por accidente",
        ) { v -> update { it.copy(allowHome = v) } }
        m.toggle(
            "Usar mando de TV como control básico",
            { s.tvRemoteAsPad },
            subtitle = "Cruceta = cruceta 3DS, OK = A (BACK sigue abriendo el menú)",
        ) { v -> update { it.copy(tvRemoteAsPad = v) } }
        m.toggle(
            "Input Redirection activado",
            { s.inputRedirection },
            subtitle = "Actívalo también en la 3DS: Rosalina (L+↓+Select) → Start InputRedirection",
        ) { v -> update { it.copy(inputRedirection = v) } }

        setContentView(Ui.scroll(this, col))
        refreshDevices()
        firstRow.requestFocus()
    }

    private fun Int.roundTo5() = (this + 2) / 5 * 5
    private fun Int.roundTo10() = (this + 5) / 10 * 10
    private fun Int.roundTo50() = ((this + 25) / 50 * 50).coerceIn(100, 800)

    private fun gamepads(): List<InputDevice> =
        InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter { GamepadTracker.isGameController(it) }

    private fun refreshDevices() {
        val all = InputDevice.getDeviceIds().toList().mapNotNull { InputDevice.getDevice(it) }.filter { !it.isVirtual }
        val pads = all.filter { GamepadTracker.isGameController(it) }
        val others = all.filter { !GamepadTracker.isGameController(it) }
        devicesText.text = buildString {
            if (pads.isEmpty()) {
                append("Ningún mando reconocido. Empareja uno en Ajustes de Google TV → Mandos remotos y accesorios.")
            } else {
                pads.forEach { append("✔ ").append(GamepadTracker.describe(it)).append('\n') }
            }
            if (others.isNotEmpty()) {
                if (isNotEmpty() && !endsWith('\n')) append('\n')
                append("Otros dispositivos de entrada (no usables como mando):\n")
                others.forEach { append("· ").append(GamepadTracker.describe(it)).append('\n') }
            }
        }.trimEnd()
    }

    private val testerTicker = object : Runnable {
        override fun run() {
            if (!testing) return
            val held = tracker.snapshot().effectiveHeld()
            if (PadControl.SELECT in held && PadControl.START in held) {
                if (comboStart == 0L) comboStart = SystemClock.uptimeMillis()
                else if (SystemClock.uptimeMillis() - comboStart >= 1000L) {
                    comboStart = 0L
                    setTesting(false)
                    return
                }
            } else {
                comboStart = 0L
            }
            main.postDelayed(this, 50)
        }
    }

    private fun setTesting(on: Boolean) {
        testing = on
        comboStart = 0L
        main.removeCallbacks(testerTicker)
        tracker.reset()
        tracker.preferredDescriptor = s.preferredController
        testText.visibility = if (on) View.VISIBLE else View.GONE
        testText.text = if (on) "Pulsa botones y mueve los sticks del mando…" else ""
        if (on) {
            testText.requestFocus()
            main.post(testerTicker)
        }
    }

    private fun renderTest() {
        val pad = tracker.snapshot()
        val r = InputMapper.map(pad, s.mapping, StickSettings(s.circleDeadzone, s.circleSensitivity),
            StickSettings(s.cStickDeadzone, s.cStickSensitivity), s.allowHome, false, null)
        val f = r.frame
        fun fmt(v: Float) = String.format(Locale.US, "%+.2f", v)
        testText.text = buildString {
            append("Mando: ${tracker.activeDeviceName ?: "—"} (${GamepadTracker.describeAxes(tracker.axisLayout)})\n")
            append("Controles: ${pad.effectiveHeld().joinToString { it.name }.ifEmpty { "—" }}\n")
            append("Stick izq ${fmt(pad.leftX)}, ${fmt(pad.leftY)}   Stick der ${fmt(pad.rightX)}, ${fmt(pad.rightY)}\n")
            append("Gatillos ${fmt(pad.leftTrigger)} / ${fmt(pad.rightTrigger)}   HAT ${fmt(pad.hatX)}, ${fmt(pad.hatY)}\n\n")
            append("→ 3DS: ${f.pressed.joinToString { it.name }.ifEmpty { "—" }}")
            if (f.zl) append(" ZL")
            if (f.zr) append(" ZR")
            if (f.home) append(" HOME")
            append("\n→ Circle Pad 0x%03X,0x%03X   C-Stick 0x%02X,0x%02X".format(f.circleX, f.circleY, f.cStickX, f.cStickY))
            if (r.app.openMenu) append("\n→ (abrir menú 3DS2TV)")
            if (r.app.toggleTouchCursor) append("\n→ (cursor táctil)")
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (testing) {
            if (GamepadTracker.isGameControllerEvent(event) && tracker.onKey(event)) {
                renderTest(); return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                if (event.action == KeyEvent.ACTION_UP) setTesting(false)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (testing && tracker.onMotion(event)) {
            renderTest(); return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    override fun onResume() {
        super.onResume()
        getSystemService(InputManager::class.java)?.registerInputDeviceListener(this, main)
        refreshDevices()
    }

    override fun onPause() {
        main.removeCallbacks(testerTicker)
        getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(this)
        super.onPause()
    }

    override fun onInputDeviceAdded(deviceId: Int) = refreshDevices()
    override fun onInputDeviceRemoved(deviceId: Int) {
        tracker.onDeviceRemoved(deviceId)
        refreshDevices()
    }
    override fun onInputDeviceChanged(deviceId: Int) = refreshDevices()
}
