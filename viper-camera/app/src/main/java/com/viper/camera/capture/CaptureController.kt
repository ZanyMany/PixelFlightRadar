package com.viper.camera.capture

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.viper.camera.render.EyeRenderer

/**
 * Finds the external camera, picks the route to it, keeps it streaming into the renderer, and
 * reconnects after unplugs and stalls. Every camera operation runs on one capture thread; the
 * UI hears about changes through [Ui] on the main thread.
 *
 * Route choice in [Backend.AUTO]: if Camera2 lists an external camera, use it (the system
 * camera service owns the device, hardware-managed pipeline). Otherwise open the camera directly
 * over USB. A freshly plugged camera gets a short grace period first on phones that declare
 * external-camera support, because the system camera service can take a moment to list it, and
 * both routes cannot hold the same camera.
 */
class CaptureController(
    private val context: Context,
    private val renderer: EyeRenderer,
    private val prefs: SharedPreferences,
    private val ui: Ui,
) : SourceHost, UvcUsbSource.Events {

    interface Ui {
        fun onState(state: CaptureState)
        fun onFormats(formats: List<VideoFormat>, current: VideoFormat?)
        fun onControls(controls: List<HardwareControl>)
    }

    private val thread = HandlerThread("viper-capture", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private val camera2 = Camera2ExternalSource(context, handler, this)
    private val uvc = UvcUsbSource(context, handler, this, this)
    private val systemListsExternal =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_EXTERNAL)

    // Capture-thread state.
    private var started = false
    private var permission = false
    private var textureReady = false
    private var backend = Backend.AUTO
    private var route: ActiveRoute? = null
    private var opening = false
    /** Android's USB permission dialog is up; no open timeout while the user decides. */
    private var awaitingUsbPermission = false
    private var openingSince = 0L
    private var streamingSince = 0L
    private var streaming = false
    private var retryAttempt = 0
    private val deniedUsb = HashSet<String>()
    private val attachTimes = HashMap<String, Long>()
    private var lastState: CaptureState? = null

    private val evaluateRunnable = Runnable { evaluate() }
    private val watchdog = object : Runnable {
        override fun run() {
            checkHealth()
            handler.postDelayed(this, 1000)
        }
    }

    private val availability = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(cameraId: String) {
            if (backend != Backend.USB && !busy()) scheduleEvaluate(0)
        }
    }

    // ---- calls from the UI (any thread) -----------------------------------------------------

    fun start(hasPermission: Boolean, backend: Backend) = handler.post {
        this.backend = backend
        permission = hasPermission
        if (started) return@post
        started = true
        camera2.registerAvailability(availability)
        uvc.start()
        handler.post(watchdog)
        if (!permission) report(CaptureState.NeedsPermission) else scheduleEvaluate(0)
    }

    fun stop() = handler.post {
        if (!started) return@post
        started = false
        handler.removeCallbacks(evaluateRunnable)
        handler.removeCallbacks(watchdog)
        closeAll()
        try { camera2.unregisterAvailability(availability) } catch (_: Exception) {}
        uvc.stop()
    }

    fun shutdown() {
        stop()
        handler.post { thread.quitSafely() }
    }

    fun onPermissionResult(granted: Boolean) = handler.post {
        permission = granted
        if (granted) scheduleEvaluate(0) else report(CaptureState.NeedsPermission)
    }

    fun onTextureReady() = handler.post {
        val wasReady = textureReady
        textureReady = true
        // A new GL context means the old texture is gone: restart the stream into the new one.
        if (wasReady && busy()) closeAll()
        scheduleEvaluate(0)
    }

    fun setBackend(b: Backend) = handler.post {
        if (b == backend) return@post
        backend = b
        closeAll()
        retryAttempt = 0
        scheduleEvaluate(0)
    }

    fun selectFormat(f: VideoFormat) = handler.post {
        currentCameraKey()?.let { prefs.edit().putString("fmt.$it", f.key).apply() }
        when (route) {
            ActiveRoute.CAMERA2 -> camera2.selectFormat(f)
            ActiveRoute.UVC -> uvc.selectFormat(f)
            null -> {}
        }
    }

    fun setControl(id: String, value: Int) = handler.post {
        currentCameraKey()?.let { prefs.edit().putInt("ctl.$it.$id", value).apply() }
        when (route) {
            ActiveRoute.CAMERA2 -> camera2.setControl(id, value)
            ActiveRoute.UVC -> uvc.setControl(id, value)
            null -> {}
        }
    }

    /** Forget saved hardware settings for the connected camera and reopen it with defaults. */
    fun resetControls() = handler.post {
        val key = currentCameraKey() ?: return@post
        val e = prefs.edit()
        prefs.all.keys.filter { it.startsWith("ctl.$key.") }.forEach { e.remove(it) }
        e.apply()
        closeAll()
        scheduleEvaluate(0)
    }

    /** Look for a camera now (e.g. the system just reported a plug-in); leaves a working stream alone. */
    fun poke() = handler.post {
        retryAttempt = 0
        if (!busy()) scheduleEvaluate(0)
    }

    /** User asked for another try: ask for USB access again and reconnect now. */
    fun retryNow() = handler.post {
        deniedUsb.clear()
        closeAll()
        retryAttempt = 0
        scheduleEvaluate(0)
    }

    // ---- route selection ------------------------------------------------------------------

    private fun busy() = opening || camera2.isOpen || uvc.isOpen

    private fun scheduleEvaluate(delayMs: Long) {
        handler.removeCallbacks(evaluateRunnable)
        handler.postDelayed(evaluateRunnable, delayMs)
    }

    private fun evaluate() {
        if (!started) return
        if (!permission) { report(CaptureState.NeedsPermission); return }
        if (!textureReady || busy()) return

        if (backend != Backend.USB) {
            val ids = camera2.externalCameraIds()
            if (ids.isNotEmpty()) {
                beginOpening(ActiveRoute.CAMERA2)
                camera2.open(ids.first())
                return
            }
        }

        if (backend != Backend.SYSTEM) {
            val devices = uvc.attachedCameras()
            val d = devices.firstOrNull { it.deviceName !in deniedUsb }
            if (d != null) {
                val attachedAgo = SystemClock.elapsedRealtime() - (attachTimes[d.deviceName] ?: 0L)
                if (backend == Backend.AUTO && systemListsExternal && attachedAgo < HAL_GRACE_MS) {
                    report(CaptureState.Connecting(UvcUsbSource.nameOf(d), ActiveRoute.UVC))
                    scheduleEvaluate(HAL_GRACE_MS - attachedAgo + 50)
                    return
                }
                beginOpening(ActiveRoute.UVC)
                awaitingUsbPermission = !uvc.hasAccess(d)
                uvc.requestOpen(d)
                return
            }
            devices.firstOrNull()?.let {
                report(CaptureState.NeedsUsbAccess(UvcUsbSource.nameOf(it)))
                return
            }
        }

        report(CaptureState.Searching(searchingText()))
    }

    private fun searchingText(): String = when (backend) {
        Backend.SYSTEM ->
            if (systemListsExternal) "No external camera listed by Android. Connect a UVC camera."
            else "This phone does not list USB cameras in Camera2. Switch to Auto or Direct USB."
        Backend.USB -> "No USB video camera found. Connect a UVC camera (USB-C OTG)."
        Backend.AUTO -> "No camera connected. Plug in a UVC camera (USB-C OTG)."
    }

    private fun beginOpening(r: ActiveRoute) {
        route = r
        opening = true
        streaming = false
        openingSince = SystemClock.elapsedRealtime()
    }

    private fun closeAll() {
        renderer.sourceActive = false
        camera2.close()
        uvc.close()
        route = null
        opening = false
        awaitingUsbPermission = false
        streaming = false
    }

    private fun checkHealth() {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        if (awaitingUsbPermission) openingSince = now
        if (opening && !streaming && now - openingSince > OPEN_TIMEOUT_MS) {
            onSourceLost("Camera did not start within ${OPEN_TIMEOUT_MS / 1000} s", retry = true)
            return
        }
        if (streaming) {
            val last = renderer.lastFrameTime
            val sinceStart = now - streamingSince
            if (last == 0L && sinceStart > FIRST_FRAME_TIMEOUT_MS) {
                onSourceLost("Camera connected but sent no video", retry = true)
            } else if (last != 0L && (System.nanoTime() - last) / 1_000_000 > STALL_MS) {
                onSourceLost("Video stalled", retry = true)
            } else if (retryAttempt > 0 && last != 0L && sinceStart > 5000) {
                retryAttempt = 0
            }
        }
    }

    private fun currentCameraKey(): String? = when (route) {
        ActiveRoute.CAMERA2 -> camera2.currentCameraId?.let { camera2.cameraKey(it) }
        ActiveRoute.UVC -> uvc.currentDevice?.let { uvc.cameraKey(it) }
        null -> null
    }

    // ---- SourceHost (capture thread) ------------------------------------------------------

    override fun acquireSurface(w: Int, h: Int): Surface? = renderer.acquireSurface(w, h)

    override fun resizeSurface(w: Int, h: Int) = renderer.resizeSurface(w, h)

    override fun releaseSurface(surface: Surface) = renderer.releaseSurface(surface)

    override fun preferredFormatKey(cameraKey: String): String? = prefs.getString("fmt.$cameraKey", null)

    override fun forgetPreferredFormat(cameraKey: String) {
        prefs.edit().remove("fmt.$cameraKey").apply()
    }

    override fun savedControlValue(cameraKey: String, controlId: String): Int? {
        val k = "ctl.$cameraKey.$controlId"
        return if (prefs.contains(k)) prefs.getInt(k, 0) else null
    }

    override fun report(state: CaptureState) {
        if (state is CaptureState.Streaming) {
            opening = false
            awaitingUsbPermission = false
            if (!streaming) streamingSince = SystemClock.elapsedRealtime()
            streaming = true
            renderer.sourceActive = true
        }
        if (state == lastState) return
        lastState = state
        Log.i(TAG, "state: $state")
        main.post { ui.onState(state) }
    }

    override fun onFormatsChanged(formats: List<VideoFormat>, current: VideoFormat?) {
        main.post { ui.onFormats(formats, current) }
    }

    override fun onControlsChanged(controls: List<HardwareControl>) {
        val copy = controls.map { it.copy() }
        main.post { ui.onControls(copy) }
    }

    override fun onSourceLost(reason: String, retry: Boolean) {
        Log.w(TAG, "source lost: $reason (retry=$retry)")
        closeAll()
        main.post { ui.onControls(emptyList()); ui.onFormats(emptyList(), null) }
        if (!started) return
        if (retry) {
            val delay = BACKOFF_MS[retryAttempt.coerceAtMost(BACKOFF_MS.size - 1)]
            retryAttempt++
            report(CaptureState.Failed(reason, retrying = true))
            scheduleEvaluate(delay)
        } else {
            report(CaptureState.Failed(reason, retrying = false))
        }
    }

    // ---- USB events (capture thread) ------------------------------------------------------

    override fun onUsbCameraAttached(device: UsbDevice) {
        attachTimes[device.deviceName] = SystemClock.elapsedRealtime()
        retryAttempt = 0
        if (!busy()) scheduleEvaluate(0)
    }

    override fun onUsbCameraDetached(device: UsbDevice) {
        attachTimes.remove(device.deviceName)
        deniedUsb.remove(device.deviceName)
        if (!busy()) scheduleEvaluate(0)
    }

    override fun onUsbAccessDenied(device: UsbDevice) {
        // Do not pop the system dialog again by itself; the user can ask from the panel.
        deniedUsb.add(device.deviceName)
        opening = false
        awaitingUsbPermission = false
        route = null
        report(CaptureState.NeedsUsbAccess(UvcUsbSource.nameOf(device)))
    }

    companion object {
        private const val TAG = "ViperCapture"
        private const val HAL_GRACE_MS = 1500L
        private const val OPEN_TIMEOUT_MS = 8000L
        private const val FIRST_FRAME_TIMEOUT_MS = 4000L
        private const val STALL_MS = 2500L
        private val BACKOFF_MS = longArrayOf(500, 1000, 2000, 3000, 5000)
    }
}
