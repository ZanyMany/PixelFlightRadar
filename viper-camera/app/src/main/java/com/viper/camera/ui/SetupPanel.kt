package com.viper.camera.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.viper.camera.DisplayMode
import com.viper.camera.EyeSettings
import com.viper.camera.NightTint
import com.viper.camera.ScreenOrientation
import com.viper.camera.ViperSettings
import com.viper.camera.capture.ActiveRoute
import com.viper.camera.capture.Backend
import com.viper.camera.capture.CaptureState
import com.viper.camera.capture.ControlKind
import com.viper.camera.capture.HardwareControl
import com.viper.camera.capture.VideoFormat
import kotlin.math.roundToInt

/**
 * The setup screen. It slides over one half of the display while the live picture keeps
 * running underneath, so every adjustment can be judged on the real feed.
 */
class SetupPanel(
    private val ctx: Context,
    private val settings: ViperSettings,
    private val screenWidthMm: Float,
    private val screenHeightMm: Float,
    private val actions: Actions,
) {
    interface Actions {
        fun onSettingsChanged(layoutOnly: Boolean = true)
        fun onBackendChanged(b: Backend)
        fun onFormatSelected(f: VideoFormat)
        fun onControlChanged(id: String, value: Int)
        fun onResetControls()
        fun onRetry()
        fun onResetAll()
        fun onClose()
        fun onSwapSide()
    }

    private val body = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(ctx.dp(16f), ctx.dp(8f), ctx.dp(16f), ctx.dp(24f))
    }
    val view: View = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Palette.PANEL)
        isClickable = true // touches inside the panel never reach the viewer behind it
        addView(header(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(ScrollView(ctx).apply { isFillViewport = true; addView(body) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private val statusText = ctx.text("—", 12f)
    private val deviceText = ctx.text("", 11f, Palette.TEXT_DIM)
    private val retryButton = ctx.button("Reconnect") { actions.onRetry() }
    private val formatBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val hardwareBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val eyeNote = ctx.text("", 11f, Palette.AMBER)
    private val rebuildable = ArrayList<() -> Unit>()

    private var formats: List<VideoFormat> = emptyList()
    private var currentFormat: VideoFormat? = null
    private var controls: List<HardwareControl> = emptyList()

    init {
        buildConnection()
        buildDisplay()
        buildEye("LEFT EYE", settings.left)
        buildEye("RIGHT EYE", settings.right)
        body.addView(ctx.sectionHeader("CAMERA HARDWARE", "Sent to the camera itself. Only controls this camera reports are shown."))
        body.addView(hardwareBox)
        buildDigital()
        buildNightLook()
        body.addView(ctx.sectionHeader("RESET"))
        body.addView(ctx.buttonRow(
            ctx.button("Reset display & digital") { actions.onResetAll() },
        ))
        renderHardware()
        renderFormats()
        updateEyeNote()
    }

    private fun header(): View = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(ctx.dp(16f), ctx.dp(10f), ctx.dp(10f), ctx.dp(6f))
        addView(ctx.text("VIPER // SETUP", 14f, Palette.GREEN, bold = true).apply { letterSpacing = 0.15f },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
            })
        addView(ctx.button("⇄") { actions.onSwapSide() })
        addView(ctx.button("Back to view") { actions.onClose() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = ctx.dp(8f)
            })
    }

    // ---- connection & format ---------------------------------------------------------------

    private fun buildConnection() {
        body.addView(ctx.sectionHeader("USB CAMERA"))
        body.addView(statusText)
        body.addView(deviceText)
        body.addView(ChoiceRow(ctx, "Connection route", Backend.values().map { it.label },
            settings.backend.ordinal) { i ->
            settings.backend = Backend.values()[i]
            actions.onSettingsChanged(layoutOnly = false)
            actions.onBackendChanged(settings.backend)
        }.view)
        body.addView(ctx.buttonRow(retryButton))
        body.addView(ctx.sectionHeader("VIDEO FORMAT", "Resolution and frame rate the camera sends."))
        body.addView(formatBox)
    }

    fun setState(state: CaptureState) {
        val (text, color) = describe(state)
        statusText.text = text
        statusText.setTextColor(color)
        retryButton.text = if (state is CaptureState.NeedsUsbAccess) "Grant USB access" else "Reconnect"
        deviceText.text = when (state) {
            is CaptureState.Streaming -> "${state.deviceName}\nRoute: ${routeText(state.route)}"
            is CaptureState.Connecting -> "${state.deviceName}\nRoute: ${routeText(state.route)}"
            else -> ""
        }
    }

    fun setFormats(list: List<VideoFormat>, current: VideoFormat?) {
        formats = list
        currentFormat = current
        renderFormats()
    }

    private fun renderFormats() {
        formatBox.removeAllViews()
        if (formats.isEmpty()) {
            formatBox.addView(ctx.text("Connect a camera to list its formats.", 11f, Palette.TEXT_DIM))
            return
        }
        val idx = formats.indexOf(currentFormat).coerceAtLeast(0)
        formatBox.addView(ChoiceRow(ctx, "Resolution / frame rate / encoding", formats.map { it.label }, idx) { i ->
            actions.onFormatSelected(formats[i])
        }.view)
        formatBox.addView(ctx.text(
            "MJPEG: full frame rate at high resolution, decoded on the phone.\n" +
                "YUYV: no decoding, but USB 2.0 limits it to small sizes.\n" +
                "HAL: delivered by Android's camera service.", 10f, Palette.TEXT_DIM))
    }

    // ---- display ---------------------------------------------------------------------------

    private fun buildDisplay() {
        body.addView(ctx.sectionHeader("DISPLAY"))
        body.addView(ChoiceRow(ctx, "Layout", DisplayMode.values().map { it.label }, settings.mode.ordinal) { i ->
            settings.mode = DisplayMode.values()[i]
            updateEyeNote()
            actions.onSettingsChanged()
        }.view)
        body.addView(ChoiceRow(ctx, "Picture fit",
            listOf("Fit: whole picture, black bars", "Fill: fill each eye, trim edges"),
            if (settings.fill) 1 else 0) { i ->
            settings.fill = i == 1
            actions.onSettingsChanged()
        }.view)
        val halfMm = screenWidthMm / 2f
        body.addView(SliderRow(ctx, "Image width", 0f, halfMm.roundToInt().toFloat(), (halfMm * 2).roundToInt().coerceAtLeast(10),
            settings.imageWidthMm, { if (it <= 0.01f) "whole half" else "%.1f mm".format(it) }) {
            settings.imageWidthMm = it; actions.onSettingsChanged()
        }.view)
        body.addView(SliderRow(ctx, "Separation (centre to centre)", 0f, screenWidthMm.roundToInt().toFloat(),
            (screenWidthMm * 2).roundToInt().coerceAtLeast(10), settings.separationMm,
            { if (it <= 0.01f) "auto (%.1f mm)".format(halfMm) else "%.1f mm".format(it) }) {
            settings.separationMm = it; actions.onSettingsChanged()
        }.view)
        val vmax = (screenHeightMm / 2f).roundToInt().toFloat()
        body.addView(SliderRow(ctx, "Vertical position (both)", -vmax, vmax, (vmax * 4).roundToInt().coerceAtLeast(10),
            settings.verticalOffsetMm, { "%+.1f mm".format(it) }) {
            settings.verticalOffsetMm = it; actions.onSettingsChanged()
        }.view)
        body.addView(SwitchRow(ctx, "Keep each image inside its half", settings.clipToHalf) {
            settings.clipToHalf = it; actions.onSettingsChanged()
        }.view)

        body.addView(ctx.text("Crop (removed from each edge of the camera picture)", 11f, Palette.TEXT_DIM).apply {
            setPadding(0, ctx.dp(10f), 0, 0)
        })
        val pct: (Float) -> String = { "${(it * 100).roundToInt()} %" }
        body.addView(SliderRow(ctx, "Crop left", 0f, 0.4f, 40, settings.crop.left, pct) { settings.crop.left = it; actions.onSettingsChanged() }.view)
        body.addView(SliderRow(ctx, "Crop right", 0f, 0.4f, 40, settings.crop.right, pct) { settings.crop.right = it; actions.onSettingsChanged() }.view)
        body.addView(SliderRow(ctx, "Crop top", 0f, 0.4f, 40, settings.crop.top, pct) { settings.crop.top = it; actions.onSettingsChanged() }.view)
        body.addView(SliderRow(ctx, "Crop bottom", 0f, 0.4f, 40, settings.crop.bottom, pct) { settings.crop.bottom = it; actions.onSettingsChanged() }.view)

        body.addView(ctx.text("Screen", 11f, Palette.TEXT_DIM).apply { setPadding(0, ctx.dp(10f), 0, 0) })
        body.addView(SliderRow(ctx, "Screen brightness", 0f, 1f, 100, settings.screenBrightness.coerceAtLeast(0f),
            { if (it <= 0.001f) "system" else "${(it * 100).roundToInt()} %" }) {
            settings.screenBrightness = if (it <= 0.001f) -1f else it
            actions.onSettingsChanged(layoutOnly = false)
        }.view)
        body.addView(ChoiceRow(ctx, "Orientation", ScreenOrientation.values().map { it.label }, settings.orientation.ordinal) { i ->
            settings.orientation = ScreenOrientation.values()[i]
            actions.onSettingsChanged(layoutOnly = false)
        }.view)
        body.addView(SwitchRow(ctx, "Show status, FPS and resolution", settings.showHud) {
            settings.showHud = it; actions.onSettingsChanged(layoutOnly = false)
        }.view)
    }

    private fun buildEye(title: String, eye: EyeSettings) {
        body.addView(ctx.sectionHeader(title))
        if (title.startsWith("LEFT")) body.addView(eyeNote)
        val xs = SliderRow(ctx, "Horizontal offset", -25f, 25f, 200, eye.offsetXmm, { "%+.2f mm".format(it) }) {
            eye.offsetXmm = it; actions.onSettingsChanged()
        }
        val ys = SliderRow(ctx, "Vertical offset", -25f, 25f, 200, eye.offsetYmm, { "%+.2f mm".format(it) }) {
            eye.offsetYmm = it; actions.onSettingsChanged()
        }
        val sc = SliderRow(ctx, "Scale", 0.5f, 1.5f, 100, eye.scale, { "${(it * 100).roundToInt()} %" }) {
            eye.scale = it; actions.onSettingsChanged()
        }
        val fh = SwitchRow(ctx, "Mirror horizontally", eye.flipH) { eye.flipH = it; actions.onSettingsChanged() }
        val fv = SwitchRow(ctx, "Flip vertically", eye.flipV) { eye.flipV = it; actions.onSettingsChanged() }
        listOf(xs.view, ys.view, sc.view, fh.view, fv.view).forEach(body::addView)
        body.addView(ctx.buttonRow(ctx.button("Reset ${title.lowercase()}") {
            eye.offsetXmm = 0f; eye.offsetYmm = 0f; eye.scale = 1f; eye.flipH = false; eye.flipV = false
            xs.set(0f); ys.set(0f); sc.set(1f); fh.switch.isChecked = false; fv.switch.isChecked = false
            actions.onSettingsChanged()
        }))
        rebuildable += {
            val independent = settings.mode == DisplayMode.INDEPENDENT
            xs.setEnabled(independent); ys.setEnabled(independent); sc.setEnabled(independent)
        }
    }

    private fun updateEyeNote() {
        eyeNote.text = when (settings.mode) {
            DisplayMode.INDEPENDENT -> ""
            DisplayMode.SIDE_BY_SIDE -> "Offsets and scale apply in the Independent layout. Flips apply in every layout."
            DisplayMode.SINGLE -> "Single layout shows one image using the left eye's flips."
        }
        eyeNote.visibility = if (eyeNote.text.isEmpty()) View.GONE else View.VISIBLE
        rebuildable.forEach { it() }
    }

    // ---- hardware controls -------------------------------------------------------------

    fun setControls(list: List<HardwareControl>) {
        controls = list
        renderHardware()
    }

    private fun renderHardware() {
        hardwareBox.removeAllViews()
        if (controls.isEmpty()) {
            hardwareBox.addView(ctx.text("No adjustable hardware controls (no camera, or the camera offers none).", 11f, Palette.TEXT_DIM))
            return
        }
        val dependents = HashMap<String, MutableList<(Boolean) -> Unit>>()
        val toggleState = HashMap<String, Boolean>()
        for (c in controls) {
            when (c.kind) {
                ControlKind.RANGE -> {
                    val row = SliderRow(ctx, c.label, c.min.toFloat(), c.max.toFloat(),
                        (c.max - c.min).coerceIn(1, 1000), c.value.toFloat(), { c.format(it.roundToInt()) }) {
                        c.value = it.roundToInt(); actions.onControlChanged(c.id, c.value)
                    }
                    hardwareBox.addView(row.view)
                    c.disabledWhenOn?.let { dependents.getOrPut(it) { ArrayList() } += { on -> row.setEnabled(!on) } }
                }
                ControlKind.TOGGLE -> {
                    toggleState[c.id] = c.value == 1
                    hardwareBox.addView(SwitchRow(ctx, c.label, c.value == 1) { on ->
                        c.value = if (on) 1 else 0
                        actions.onControlChanged(c.id, c.value)
                        dependents[c.id]?.forEach { it(on) }
                    }.view)
                }
                ControlKind.CHOICE -> {
                    val row = ChoiceRow(ctx, c.label, c.choices, c.value) { i ->
                        c.value = i; actions.onControlChanged(c.id, i)
                    }
                    hardwareBox.addView(row.view)
                    c.disabledWhenOn?.let { dependents.getOrPut(it) { ArrayList() } += { on -> row.setEnabled(!on) } }
                }
            }
        }
        for ((toggle, list) in dependents) {
            val on = toggleState[toggle] ?: false
            list.forEach { it(on) }
        }
        hardwareBox.addView(ctx.buttonRow(ctx.button("Camera defaults") { actions.onResetControls() }))
    }

    // ---- digital ---------------------------------------------------------------------------

    private fun buildDigital() {
        body.addView(ctx.sectionHeader("DIGITAL IMAGE", "Done on the phone's GPU in the same pass that draws the eyes. Works with every camera."))
        val d = settings.digital
        val b = SliderRow(ctx, "Brightness", -0.5f, 0.5f, 100, d.brightness, { "%+d".format((it * 100).roundToInt()) }) { d.brightness = it; actions.onSettingsChanged() }
        val c = SliderRow(ctx, "Contrast", 0.2f, 3f, 140, d.contrast, { "${(it * 100).roundToInt()} %" }) { d.contrast = it; actions.onSettingsChanged() }
        val s = SliderRow(ctx, "Saturation", 0f, 2f, 100, d.saturation, { "${(it * 100).roundToInt()} %" }) { d.saturation = it; actions.onSettingsChanged() }
        val sh = SliderRow(ctx, "Sharpness", 0f, 2f, 100, d.sharpness, { if (it <= 0.001f) "off" else "${(it * 100).roundToInt()} %" }) { d.sharpness = it; actions.onSettingsChanged() }
        val z = SliderRow(ctx, "Digital zoom", 1f, 4f, 120, d.zoom, { "%.2f×".format(it) }) { d.zoom = it; actions.onSettingsChanged() }
        listOf(b, c, s, sh, z).forEach { body.addView(it.view) }
        body.addView(ctx.buttonRow(ctx.button("Reset digital") {
            d.brightness = 0f; d.contrast = 1f; d.saturation = 1f; d.sharpness = 0f; d.zoom = 1f
            b.set(0f); c.set(1f); s.set(1f); sh.set(0f); z.set(1f)
            actions.onSettingsChanged()
        }))
    }

    private fun buildNightLook() {
        body.addView(ctx.sectionHeader("NIGHT VISION LOOK", "Phosphor colour and tube view, drawn in the same GPU pass. No extra latency."))
        val d = settings.digital
        val strength = SliderRow(ctx, "Tint strength", 0f, 1f, 100, d.tintStrength, { "${(it * 100).roundToInt()} %" }) {
            d.tintStrength = it; actions.onSettingsChanged()
        }
        val tint = ChoiceRow(ctx, "Tint", NightTint.values().map { it.label }, d.tint.ordinal) { i ->
            d.tint = NightTint.values()[i]
            strength.setEnabled(d.tint != NightTint.OFF)
            actions.onSettingsChanged()
        }
        strength.setEnabled(d.tint != NightTint.OFF)
        val vig = SliderRow(ctx, "Tube vignette (round eyepiece)", 0f, 1f, 100, d.vignette,
            { if (it <= 0.001f) "off" else "${(it * 100).roundToInt()} %" }) { d.vignette = it; actions.onSettingsChanged() }
        listOf(tint.view, strength.view, vig.view).forEach(body::addView)
        body.addView(ctx.text("Red keeps your eyes dark-adapted. Green is the classic NVG look; white phosphor is the modern one.", 10f, Palette.TEXT_DIM))
    }

    companion object {
        fun describe(state: CaptureState): Pair<String, Int> = when (state) {
            is CaptureState.NeedsPermission -> "Camera permission needed" to Palette.AMBER
            is CaptureState.Searching -> state.detail to Palette.AMBER
            is CaptureState.NeedsUsbAccess -> "USB access not granted for ${state.deviceName}" to Palette.AMBER
            is CaptureState.Connecting -> "Connecting…" to Palette.AMBER
            is CaptureState.Streaming -> "Live  ${state.format.label}" to Palette.GREEN
            is CaptureState.Failed -> (state.message + if (state.retrying) " — retrying" else "") to Palette.RED
        }

        fun routeText(r: ActiveRoute) = when (r) {
            ActiveRoute.CAMERA2 -> "Android Camera2 (external camera)"
            ActiveRoute.UVC -> "Direct USB (UVC over USB Host API)"
        }
    }
}
