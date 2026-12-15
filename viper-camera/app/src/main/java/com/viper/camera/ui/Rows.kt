package com.viper.camera.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/** Small builders for the setup panel. Plain framework widgets keep the app light. */
internal object Palette {
    val GREEN = Color.parseColor("#3DDC6A")
    val GREEN_DIM = Color.parseColor("#1F7A3A")
    val TEXT = Color.parseColor("#C8D8C8")
    val TEXT_DIM = Color.parseColor("#6F806F")
    val LINE = Color.parseColor("#1C2A1C")
    val PANEL = Color.parseColor("#F2050805")
    val AMBER = Color.parseColor("#E0A030")
    val RED = Color.parseColor("#E04040")
    val MONO: Typeface = Typeface.MONOSPACE
}

internal fun Context.dp(v: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).roundToInt()

internal fun Context.text(s: String, size: Float = 13f, color: Int = Palette.TEXT, bold: Boolean = false) =
    TextView(this).apply {
        text = s
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        typeface = if (bold) Typeface.create(Palette.MONO, Typeface.BOLD) else Palette.MONO
    }

internal fun Context.sectionHeader(title: String, note: String? = null): View =
    LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(18f), 0, dp(6f))
        addView(text(title, 12f, Palette.GREEN, bold = true).apply { letterSpacing = 0.12f })
        if (note != null) addView(text(note, 11f, Palette.TEXT_DIM))
        addView(View(context).apply { setBackgroundColor(Palette.LINE) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)).apply { topMargin = dp(6f) })
    }

/** A labelled slider over [min]..[max] in [steps] increments, reporting real values. */
internal class SliderRow(
    ctx: Context,
    label: String,
    private val min: Float,
    private val max: Float,
    private val steps: Int,
    initial: Float,
    private val format: (Float) -> String,
    private val onChange: (Float) -> Unit,
) {
    private val valueText = ctx.text("", 12f, Palette.GREEN)
    private val title = ctx.text(label, 12f)
    private val bar = SeekBar(ctx).apply { max = steps }
    val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(4f), 0, ctx.dp(2f))
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(valueText)
        })
        addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(36f)))
    }

    init {
        set(initial)
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                val v = valueOf(p)
                valueText.text = format(v)
                if (fromUser) onChange(v)
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })
    }

    private fun valueOf(p: Int) = min + (max - min) * p / steps

    fun set(v: Float) {
        val p = (((v - min) / (max - min)) * steps).roundToInt().coerceIn(0, steps)
        bar.progress = p
        valueText.text = format(valueOf(p))
    }

    fun setEnabled(on: Boolean) {
        bar.isEnabled = on
        title.alpha = if (on) 1f else 0.4f
        valueText.alpha = if (on) 1f else 0.4f
    }
}

internal class SwitchRow(ctx: Context, label: String, initial: Boolean, onChange: (Boolean) -> Unit) {
    val switch = Switch(ctx).apply {
        text = label
        isChecked = initial
        setTextColor(Palette.TEXT)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        typeface = Palette.MONO
        minHeight = ctx.dp(40f)
        setOnCheckedChangeListener { _, c -> onChange(c) }
    }
    val view: View get() = switch
}

internal class ChoiceRow(
    ctx: Context,
    label: String,
    options: List<String>,
    initial: Int,
    private val onChange: (Int) -> Unit,
) {
    private var current = initial
    private val spinner = Spinner(ctx, Spinner.MODE_DROPDOWN)
    val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, ctx.dp(4f), 0, ctx.dp(2f))
        addView(ctx.text(label, 12f))
        addView(spinner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ctx.dp(44f)))
    }

    init {
        spinner.adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, options) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getView(position, convertView, parent), Palette.GREEN)
            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View =
                style(super.getDropDownView(position, convertView, parent), Palette.TEXT).apply {
                    setPadding(ctx.dp(12f), ctx.dp(12f), ctx.dp(12f), ctx.dp(12f))
                }
            private fun style(v: View, color: Int) = (v as TextView).apply {
                setTextColor(color); typeface = Palette.MONO
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
        }
        spinner.setPopupBackgroundDrawable(GradientDrawable().apply {
            setColor(Color.parseColor("#0B120B")); setStroke(ctx.dp(1f), Palette.GREEN_DIM)
        })
        if (initial in options.indices) spinner.setSelection(initial, false)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos != current) { current = pos; onChange(pos) }
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    fun setEnabled(on: Boolean) { spinner.isEnabled = on; view.alpha = if (on) 1f else 0.4f }
}

internal fun Context.button(label: String, onClick: () -> Unit): Button = Button(this).apply {
    text = label
    isAllCaps = false
    typeface = Palette.MONO
    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    setTextColor(Palette.GREEN)
    background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        setStroke(dp(1f), Palette.GREEN_DIM)
        cornerRadius = dp(3f).toFloat()
    }
    stateListAnimator = null
    minHeight = dp(40f)
    setPadding(dp(12f), 0, dp(12f), 0)
    gravity = Gravity.CENTER
    setOnClickListener { onClick() }
}

internal fun Context.buttonRow(vararg buttons: Button): View = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    setPadding(0, dp(6f), 0, dp(4f))
    buttons.forEachIndexed { i, b ->
        addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            if (i > 0) leftMargin = dp(8f)
        })
    }
}
