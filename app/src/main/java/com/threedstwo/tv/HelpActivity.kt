package com.threedstwo.tv

import android.app.Activity
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import com.threedstwo.tv.ui.Ui

/** Structured, D-pad-scrollable on-TV guide based on docs/SETUP_3DS.md. */
class HelpActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.column(this).apply {
            val ph = Ui.dp(context, 72f)
            val pv = Ui.dp(context, 34f)
            setPadding(ph, pv, ph, pv)
        }
        col.addView(
            Ui.pageHeader(
                this,
                "Cómo preparar la New 3DS",
                "Usa ▲ ▼ con el mando para recorrer los pasos",
            ),
        )
        val steps = listOf(
            "Consola compatible" to "Necesitas una New 3DS, New 3DS XL o New 2DS XL con Luma3DS actualizado (3ds.hacks.guide). Las 3DS/2DS originales no están soportadas por NTR-HR.",
            "Instalar NTR-HR" to "Instala NTR-HR (github.com/xzn/ntr-hr, Releases) siguiendo su README. En New 3DS usa la versión normal (NO Mode3).",
            "Misma red local" to "Conecta la 3DS a la misma red Wi-Fi que este Chromecast, sin red de invitados ni aislamiento de clientes. Para menor lag, acerca la 3DS al router o usa Ethernet en el Chromecast.",
            "Arrancar NTR-HR y ver IP" to "Abre BootNTRSelector para arrancar NTR-HR y pulsa X+Y para abrir su menú. En Remote Play verás la IP de la consola.",
            "Activar Input Redirection (opcional)" to "Para jugar con un mando emparejado al Chromecast: abre Rosalina (L + ↓ + Select) → Miscellaneous options → Start InputRedirection.",
            "Conectar desde 3DS2TV" to "Escribe la IP de la 3DS en la pantalla de inicio y pulsa Conectar ahora. 3DS2TV pedirá a NTR-HR el modo JPEG por UDP y aplicará el perfil de rendimiento elegido.",
            "Modo pasivo (alternativa)" to "Si TCP 8000 no responde, en NTR-HR (X+Y → Remote Play) pon Viewer IP = la IP de este Chromecast, formato JPEG y protocolo UDP, e inicia Remote Play.",
            "Consejos para menos lag y más FPS" to "Activa el modo juego de la TV. Usa el perfil Ultra baja latencia con Sincronización TV en Inmediato y color de 16 bits. Si te basta la pantalla superior, muestra solo esa: con Turbo la 3DS le dedica toda la Wi-Fi.",
            "Limitaciones conocidas" to "Los juegos de DS/DSiWare/GBA no se pueden emitir. El audio requiere NTR-HR 0.3.8+ y juegos con audio DSP (CSND no soportado). Si Pokémon USUM se cuelga al cargar, activa Input Redirection o Debugger en Rosalina.",
        )

        var firstCard: View? = null
        steps.forEachIndexed { idx, (heading, bodyText) ->
            val card = Ui.row(this).apply {
                setBackgroundResource(R.drawable.row_bg)
                val ph = Ui.dp(context, 18f)
                val pv = Ui.dp(context, 14f)
                setPadding(ph, pv, ph, pv)
                isFocusable = true
                isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dp(this@HelpActivity, 8f)
                }
            }
            val num = Ui.pill(this, String.format(java.util.Locale.US, "%02d", idx + 1), R.drawable.pill_value_bg, R.color.accent, 14f).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = Ui.dp(this@HelpActivity, 16f)
                }
            }
            val textCol = Ui.column(this).apply {
                addView(
                    TextView(this@HelpActivity).apply {
                        text = heading
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(getColor(R.color.text))
                    },
                )
                addView(Ui.text(this@HelpActivity, bodyText, 15f, R.color.text_dim))
            }
            card.addView(num)
            card.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            Ui.attachTvFocus(card, 1.012f)
            col.addView(card)
            if (firstCard == null) firstCard = card
        }

        col.addView(
            Ui.primaryButton(this, "◀  Volver") { finish() }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Ui.dp(this@HelpActivity, 18f)
                }
            },
        )
        setContentView(Ui.scroll(this, col))
        firstCard?.requestFocus()
    }
}
