package com.threedstwo.tv.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.threedstwo.tv.R

/** Programmatic 10-foot Android TV UI kit (D-pad / gamepad first, high contrast, zero external deps). */
object Ui {
    fun dp(ctx: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics).toInt()

    fun column(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
    }

    fun scroll(ctx: Context, child: View): ScrollView = ScrollView(ctx).apply {
        isFillViewport = true
        clipChildren = false
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        addView(child)
    }

    fun card(ctx: Context, padDp: Float = 22f): LinearLayout = column(ctx).apply {
        setBackgroundResource(R.drawable.card_bg)
        val p = dp(ctx, padDp)
        setPadding(p, p, p, p)
    }

    fun title(ctx: Context, text: String, size: Float = 32f) = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text))
        setPadding(0, 0, 0, dp(ctx, 4f))
    }

    fun text(ctx: Context, text: String, size: Float = 16f, color: Int = R.color.text_dim) = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(ctx.getColor(color))
        setPadding(0, dp(ctx, 3f), 0, dp(ctx, 3f))
    }

    fun pill(
        ctx: Context,
        text: String,
        bgRes: Int = R.drawable.pill_off_bg,
        colorRes: Int = R.color.text_dim,
        sizeSp: Float = 13f,
    ): TextView = TextView(ctx).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(colorRes))
        setBackgroundResource(bgRes)
        setPadding(dp(ctx, 12f), dp(ctx, 5f), dp(ctx, 12f), dp(ctx, 5f))
    }

    /** Subtle hardware-accelerated focus scale & elevation for Android TV ergonomics. */
    fun attachTvFocus(view: View, scale: Float = 1.018f, onFocus: ((Boolean) -> Unit)? = null) {
        val elevFocused = dp(view.context, 8f).toFloat()
        view.setOnFocusChangeListener { v, hasFocus ->
            v.animate()
                .scaleX(if (hasFocus) scale else 1f)
                .scaleY(if (hasFocus) scale else 1f)
                .setDuration(110)
                .start()
            v.elevation = if (hasFocus) elevFocused else 0f
            onFocus?.invoke(hasFocus)
        }
    }

    /** Consistent TV top header with title, subtitle and right-aligned navigation hint. */
    fun pageHeader(ctx: Context, title: String, subtitle: String, hint: String = "ATRÁS para volver"): LinearLayout {
        val bar = row(ctx).apply {
            setPadding(0, 0, 0, dp(ctx, 18f))
        }
        val left = column(ctx).apply {
            addView(title(ctx, title, 32f))
            addView(text(ctx, subtitle, 15f, R.color.text_dim))
        }
        bar.addView(left, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (hint.isNotEmpty()) {
            bar.addView(pill(ctx, hint, R.drawable.pill_off_bg, R.color.text_dim, 13f))
        }
        return bar
    }

    /** Primary high-contrast CTA button (e.g. "Conectar ahora"). */
    fun primaryButton(ctx: Context, label: String, onClick: () -> Unit): Button = Button(ctx).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text))
        setBackgroundResource(R.drawable.cta_bg)
        gravity = Gravity.CENTER
        val ph = dp(ctx, 22f)
        val pv = dp(ctx, 14f)
        setPadding(ph, pv, ph, pv)
        isFocusable = true
        isFocusableInTouchMode = false
        setOnClickListener { onClick() }
        attachTvFocus(this, 1.025f) { focused ->
            setTextColor(ctx.getColor(if (focused) R.color.cta_text_focused else R.color.text))
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(ctx, 10f)
        }
    }

    fun button(ctx: Context, label: String, onClick: () -> Unit): Button = Button(ctx).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text))
        setBackgroundResource(R.drawable.row_bg)
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        val ph = dp(ctx, 20f)
        val pv = dp(ctx, 13f)
        setPadding(ph, pv, ph, pv)
        isFocusable = true
        isFocusableInTouchMode = false
        setOnClickListener { onClick() }
        attachTvFocus(this, 1.018f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(ctx, 8f)
        }
    }

    /** Compact focusable pill chip (e.g. recent console IPs). */
    fun chip(ctx: Context, label: String, onClick: () -> Unit): Button = Button(ctx).apply {
        text = label
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(ctx.getColor(R.color.text))
        setBackgroundResource(R.drawable.chip_bg)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(ctx, 14f), dp(ctx, 7f), dp(ctx, 14f), dp(ctx, 7f))
        isFocusable = true
        isFocusableInTouchMode = false
        setOnClickListener { onClick() }
        attachTvFocus(this, 1.04f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(ctx, 8f)
        }
    }

    /** Rich 10-foot navigation card with icon badge, title, subtitle and chevron. */
    fun navCard(
        ctx: Context,
        icon: String,
        title: String,
        subtitle: String,
        onClick: () -> Unit,
    ): LinearLayout {
        val card = row(ctx).apply {
            setBackgroundResource(R.drawable.row_bg)
            val ph = dp(ctx, 20f)
            val pv = dp(ctx, 16f)
            setPadding(ph, pv, ph, pv)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(ctx, 10f)
            }
        }
        val iconView = TextView(ctx).apply {
            text = icon
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.pill_value_bg)
            val size = dp(ctx, 48f)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(ctx, 16f) }
        }
        val textCol = column(ctx).apply {
            addView(TextView(ctx).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ctx.getColor(R.color.text))
            })
            addView(TextView(ctx).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(ctx.getColor(R.color.text_dim))
                setPadding(0, dp(ctx, 2f), 0, 0)
            })
        }
        val chevron = TextView(ctx).apply {
            text = "›"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            setTextColor(ctx.getColor(R.color.accent))
            setPadding(dp(ctx, 12f), 0, 0, 0)
        }
        card.addView(iconView)
        card.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(chevron)
        attachTvFocus(card, 1.02f)
        return card
    }
}

/**
 * Structured two-column TV settings/menu list.
 * Each focusable row shows "Label (+ optional subtitle)" on the left and a crisp value badge
 * ("◀ value ▶" or "● ACTIVADO / ○ DESACTIVADO") on the right. Supports ENTER and D-pad LEFT/RIGHT.
 */
class OptionList(private val ctx: Context, val container: LinearLayout) {
    private val refreshers = mutableListOf<() -> Unit>()

    fun header(text: String) {
        container.addView(
            TextView(ctx).apply {
                this.text = text.uppercase(java.util.Locale.getDefault())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(typeface, Typeface.BOLD)
                letterSpacing = 0.08f
                setTextColor(ctx.getColor(R.color.accent))
                setPadding(Ui.dp(ctx, 4f), Ui.dp(ctx, 20f), 0, Ui.dp(ctx, 4f))
            },
        )
    }

    fun note(text: String) {
        container.addView(
            Ui.text(ctx, text, 14f, R.color.text_dim).apply {
                setPadding(Ui.dp(ctx, 6f), Ui.dp(ctx, 4f), Ui.dp(ctx, 6f), Ui.dp(ctx, 4f))
            },
        )
    }

    fun action(label: String, subtitle: String? = null, primary: Boolean = false, onClick: () -> Unit): View {
        if (primary) {
            return Ui.primaryButton(ctx, label, onClick).also { container.addView(it) }
        }
        val row = baseRow(label, subtitle)
        row.addView(
            TextView(ctx).apply {
                text = "›"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setTextColor(ctx.getColor(R.color.accent))
                setPadding(Ui.dp(ctx, 10f), 0, 0, 0)
            },
        )
        row.setOnClickListener { onClick() }
        container.addView(row)
        return row
    }

    fun <T> choice(
        label: String,
        values: List<T>,
        get: () -> T,
        name: (T) -> String = { it.toString() },
        subtitle: String? = null,
        set: (T) -> Unit,
    ): View {
        val row = baseRow(label, subtitle)
        val badge = Ui.pill(ctx, "", R.drawable.pill_value_bg, R.color.text, 14f)
        row.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = Ui.dp(ctx, 12f)
        })
        fun refresh() {
            badge.text = "◀  ${name(get())}  ▶"
        }
        fun step(delta: Int) {
            if (values.isEmpty()) return
            val i = values.indexOf(get())
            val next = if (i < 0) {
                if (delta >= 0) 0 else values.lastIndex
            } else {
                (i + delta + values.size) % values.size
            }
            set(values[next])
            refresh()
        }
        row.setOnClickListener { step(1) }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { step(1); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { step(-1); true }
                else -> false
            }
        }
        refresh()
        refreshers += ::refresh
        container.addView(row)
        return row
    }

    fun toggle(label: String, get: () -> Boolean, subtitle: String? = null, set: (Boolean) -> Unit): View {
        val row = baseRow(label, subtitle)
        val badge = Ui.pill(ctx, "", R.drawable.pill_off_bg, R.color.text_dim, 13f)
        row.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = Ui.dp(ctx, 12f)
        })
        fun refresh() {
            val on = get()
            badge.text = if (on) "● ACTIVADO" else "○ DESACTIVADO"
            badge.setBackgroundResource(if (on) R.drawable.pill_on_bg else R.drawable.pill_off_bg)
            badge.setTextColor(ctx.getColor(if (on) R.color.ok else R.color.text_dim))
        }
        fun flip() {
            set(!get())
            refresh()
        }
        row.setOnClickListener { flip() }
        row.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_LEFT -> { flip(); true }
                else -> false
            }
        }
        refresh()
        refreshers += ::refresh
        container.addView(row)
        return row
    }

    fun intRange(
        label: String,
        range: IntProgression,
        get: () -> Int,
        suffix: String = "",
        subtitle: String? = null,
        set: (Int) -> Unit,
    ) = choice(label, range.toList(), get, { "$it$suffix" }, subtitle, set)

    fun refreshAll() = refreshers.forEach { it() }

    private fun baseRow(label: String, subtitle: String?): LinearLayout {
        val row = Ui.row(ctx).apply {
            setBackgroundResource(R.drawable.row_bg)
            val ph = Ui.dp(ctx, 18f)
            val pv = Ui.dp(ctx, 12f)
            setPadding(ph, pv, ph, pv)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Ui.dp(ctx, 7f)
            }
        }
        val textCol = Ui.column(ctx).apply {
            addView(TextView(ctx).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(ctx.getColor(R.color.text))
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(ctx).apply {
                    text = subtitle
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setTextColor(ctx.getColor(R.color.text_dim))
                    setPadding(0, Ui.dp(ctx, 2f), 0, 0)
                })
            }
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        Ui.attachTvFocus(row, 1.015f)
        return row
    }
}
