package com.viper.camera

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.viper.camera.capture.Backend
import com.viper.camera.capture.CaptureController
import com.viper.camera.capture.CaptureState
import com.viper.camera.capture.HardwareControl
import com.viper.camera.capture.VideoFormat
import com.viper.camera.render.EyeRenderer
import com.viper.camera.ui.Palette
import com.viper.camera.ui.SetupPanel
import com.viper.camera.ui.dp
import com.viper.camera.ui.text

/**
 * The viewer: a full-screen GL surface showing both eyepieces, a tiny status line, and a
 * settings button that only opens on a long press so a bump cannot open it.
 */
class MainActivity : Activity(), EyeRenderer.Listener, CaptureController.Ui, SetupPanel.Actions {

    private lateinit var prefs: SharedPreferences
    private lateinit var settings: ViperSettings
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: EyeRenderer
    private lateinit var controller: CaptureController
    private lateinit var root: FrameLayout
    private lateinit var hud: TextView
    private lateinit var hudDot: View
    private lateinit var hudBox: LinearLayout
    private lateinit var gear: TextView
    private val eyeMessages = ArrayList<TextView>()
    private var panel: SetupPanel? = null
    private var panelOnLeft = false

    private var state: CaptureState = CaptureState.Searching("Starting…")
    private var formats: List<VideoFormat> = emptyList()
    private var currentFormat: VideoFormat? = null
    private var controls: List<HardwareControl> = emptyList()

    private val main = Handler(Looper.getMainLooper())
    private var lastFrames = 0L
    private var lastTick = 0L
    private var fps = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("viper", Context.MODE_PRIVATE)
        settings = ViperSettings.load(prefs)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val pm = getSystemService(PowerManager::class.java)
        // Holds clocks steady for long sessions instead of bursting and then throttling.
        if (Build.VERSION.SDK_INT >= 24 && pm.isSustainedPerformanceModeSupported) window.setSustainedPerformanceMode(true)
        preferFastestRefreshRate()

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 0, 0, 0)
            preserveEGLContextOnPause = true
        }
        renderer = EyeRenderer(glView, this)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        root.addView(glView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        repeat(2) {
            val t = text("", 13f, Palette.AMBER).apply { gravity = Gravity.CENTER; setPadding(dp(8f), 0, dp(8f), 0) }
            eyeMessages += t
            root.addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        buildHud()
        setContentView(root)

        val dm = resources.displayMetrics
        renderer.pxPerMm = ((dm.xdpi + dm.ydpi) / 2f) / 25.4f
        renderer.setSettings(settings)

        controller = CaptureController(applicationContext, renderer, prefs, this)
        applyWindowSettings()
    }

    override fun onStart() {
        super.onStart()
        enterImmersive()
        glView.onResume()
        val granted = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        controller.start(granted, settings.backend)
        if (!granted) requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
        main.post(ticker)
    }

    override fun onStop() {
        main.removeCallbacks(ticker)
        // Let go of the camera whenever the viewer is not on screen.
        controller.stop()
        glView.onPause()
        super.onStop()
    }

    override fun onDestroy() {
        controller.shutdown()
        renderer.shutdown()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Launched again by plugging a camera in: the controller already watches USB, so just
        // make sure it looks now rather than at its next poll.
        controller.poke()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive()
    }

    @Deprecated("Activity result API not needed for one permission")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_CAMERA) {
            controller.onPermissionResult(grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
    }

    @Deprecated("Back is handled here to close the setup panel first")
    override fun onBackPressed() {
        if (panel != null) closePanel() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Inside the headset the screen cannot be reached; a paired Bluetooth keyboard or remote
        // can still open setup (S / Menu), switch layouts (M), toggle Fit/Fill (F) and cycle tints (T).
        when (keyCode) {
            KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_MENU -> { if (panel == null) openPanel() else closePanel(); return true }
            KeyEvent.KEYCODE_T -> {
                val d = settings.digital
                d.tint = NightTint.values()[(d.tint.ordinal + 1) % NightTint.values().size]
                onSettingsChanged(); return true
            }
            KeyEvent.KEYCODE_F -> { settings.fill = !settings.fill; onSettingsChanged(); return true }
            KeyEvent.KEYCODE_M -> {
                settings.mode = DisplayMode.values()[(settings.mode.ordinal + 1) % DisplayMode.values().size]
                onSettingsChanged(); return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ---- HUD -------------------------------------------------------------------------------

    private fun buildHud() {
        hudDot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Palette.AMBER) }
        }
        hud = text("", 10f, Palette.TEXT_DIM)
        hudBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
            addView(hudDot, LinearLayout.LayoutParams(dp(7f), dp(7f)).apply { rightMargin = dp(6f) })
            addView(hud)
        }
        // Top centre sits in the gap between the eyepieces.
        root.addView(hudBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL))

        gear = text("⚙", 18f, Palette.TEXT_DIM).apply {
            alpha = 0.35f
            gravity = Gravity.CENTER
            setOnClickListener { Toast.makeText(this@MainActivity, "Hold to open setup", Toast.LENGTH_SHORT).show() }
            setOnLongClickListener { openPanel(); true }
        }
        root.addView(gear, FrameLayout.LayoutParams(dp(44f), dp(44f), Gravity.TOP or Gravity.END))
    }

    private val ticker = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val frames = renderer.frameCount
            if (lastTick != 0L) {
                val dt = (now - lastTick) / 1e9f
                if (dt > 0) fps = fps * 0.5f + ((frames - lastFrames) / dt) * 0.5f
            }
            lastTick = now; lastFrames = frames
            // Redraw even without camera frames so a stalled feed goes black instead of freezing.
            glView.requestRender()
            updateHud()
            main.postDelayed(this, 500)
        }
    }

    private fun updateHud() {
        val live = state is CaptureState.Streaming
        val stale = live && (renderer.lastFrameTime == 0L || System.nanoTime() - renderer.lastFrameTime > 1_500_000_000L)
        val color = when {
            live && !stale -> Palette.GREEN
            state is CaptureState.Failed -> Palette.RED
            else -> Palette.AMBER
        }
        (hudDot.background as GradientDrawable).setColor(color)
        hud.visibility = if (settings.showHud) View.VISIBLE else View.GONE
        hud.text = when (val s = state) {
            is CaptureState.Streaming -> {
                val age = renderer.lastFrameAgeMs
                buildString {
                    append(s.route.shortLabel).append("  ")
                    append("${s.format.width}×${s.format.height} ${s.format.encoding}  ")
                    append("%.1f fps".format(fps))
                    if (age >= 0) append("  q%.0fms".format(age))
                    if (stale) append("  NO SIGNAL")
                }
            }
            else -> SetupPanel.describe(s).first
        }

        // Status text in each eyepiece while there is no picture.
        val message = when {
            stale -> "NO SIGNAL"
            live -> ""
            else -> eyeMessage(state)
        }
        val w = root.width.toFloat(); val h = root.height.toFloat()
        val single = settings.mode == DisplayMode.SINGLE
        eyeMessages.forEachIndexed { i, t ->
            val show = message.isNotEmpty() && (!single || i == 0)
            t.visibility = if (show) View.VISIBLE else View.GONE
            if (!show) return@forEachIndexed
            t.text = message
            t.setTextColor(if (state is CaptureState.Failed) Palette.RED else Palette.AMBER)
            val cx = if (single) w / 2f else w * (if (i == 0) 0.25f else 0.75f)
            t.measure(View.MeasureSpec.makeMeasureSpec((w / 2.2f).toInt(), View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
            t.translationX = cx - t.measuredWidth / 2f
            t.translationY = h / 2f - t.measuredHeight / 2f
            t.maxWidth = (w / 2.2f).toInt()
        }
    }

    private fun eyeMessage(s: CaptureState): String = when (s) {
        is CaptureState.NeedsPermission -> "CAMERA PERMISSION NEEDED\nAllow camera access to use the USB camera"
        is CaptureState.Searching -> "NO CAMERA\n${s.detail}"
        is CaptureState.NeedsUsbAccess -> "USB ACCESS NEEDED\nHold ⚙ → Grant USB access"
        is CaptureState.Connecting -> "CONNECTING\n${s.deviceName}"
        is CaptureState.Failed -> "CAMERA ERROR\n${s.message}" + if (s.retrying) "\nRetrying…" else ""
        is CaptureState.Streaming -> ""
    }

    // ---- renderer / controller callbacks ------------------------------------------------------

    override fun onCameraTextureReady() { controller.onTextureReady() }

    override fun onState(state: CaptureState) {
        this.state = state
        panel?.setState(state)
        updateHud()
    }

    override fun onFormats(formats: List<VideoFormat>, current: VideoFormat?) {
        this.formats = formats
        this.currentFormat = current
        panel?.setFormats(formats, current)
    }

    override fun onControls(controls: List<HardwareControl>) {
        this.controls = controls
        panel?.setControls(controls)
    }

    // ---- setup panel -----------------------------------------------------------------------

    private fun openPanel() {
        if (panel != null) return
        val dm = resources.displayMetrics
        val pxPerMm = renderer.pxPerMm
        val p = SetupPanel(this, settings, root.width / pxPerMm, root.height / pxPerMm, this)
        p.setState(state)
        p.setFormats(formats, currentFormat)
        p.setControls(controls)
        panel = p
        val width = (root.width * 0.5f).toInt().coerceAtLeast(dp(320f)).coerceAtMost(dm.widthPixels)
        root.addView(p.view, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT,
            if (panelOnLeft) Gravity.START else Gravity.END))
        gear.visibility = View.GONE
    }

    private fun closePanel() {
        panel?.let { root.removeView(it.view) }
        panel = null
        gear.visibility = View.VISIBLE
        enterImmersive()
    }

    override fun onClose() = closePanel()

    override fun onSwapSide() {
        panelOnLeft = !panelOnLeft
        closePanel()
        openPanel()
    }

    override fun onSettingsChanged(layoutOnly: Boolean) {
        renderer.setSettings(settings)
        settings.save(prefs)
        if (!layoutOnly) applyWindowSettings()
        updateHud()
    }

    override fun onBackendChanged(b: Backend) { controller.setBackend(b) }

    override fun onFormatSelected(f: VideoFormat) { controller.selectFormat(f) }

    override fun onControlChanged(id: String, value: Int) { controller.setControl(id, value) }

    override fun onResetControls() { controller.resetControls() }

    override fun onRetry() { controller.retryNow() }

    override fun onResetAll() {
        val keepBackend = settings.backend
        val fresh = ViperSettings(backend = keepBackend)
        settings.mode = fresh.mode
        settings.imageWidthMm = fresh.imageWidthMm
        settings.separationMm = fresh.separationMm
        settings.verticalOffsetMm = fresh.verticalOffsetMm
        settings.clipToHalf = fresh.clipToHalf
        settings.fill = fresh.fill
        settings.left = fresh.left
        settings.right = fresh.right
        settings.crop = fresh.crop
        settings.digital = fresh.digital
        settings.showHud = fresh.showHud
        settings.screenBrightness = fresh.screenBrightness
        settings.orientation = fresh.orientation
        onSettingsChanged(layoutOnly = false)
        // Rebuild the panel so every slider shows the reset values.
        closePanel()
        openPanel()
    }

    // ---- window ------------------------------------------------------------------------------

    private fun applyWindowSettings() {
        requestedOrientation = when (settings.orientation) {
            ScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            ScreenOrientation.REVERSE_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            ScreenOrientation.AUTO_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        window.attributes = window.attributes.apply {
            screenBrightness = if (settings.screenBrightness < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            else settings.screenBrightness.coerceIn(0.01f, 1f)
        }
        if (::hudBox.isInitialized) hudBox.visibility = View.VISIBLE
    }

    /** A higher refresh rate shortens the wait between a frame arriving and reaching the glass. */
    private fun preferFastestRefreshRate() {
        val d = (if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay)
            ?: return
        val current = d.mode
        val best = d.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
        }
    }

    companion object {
        private const val REQ_CAMERA = 1
    }
}
