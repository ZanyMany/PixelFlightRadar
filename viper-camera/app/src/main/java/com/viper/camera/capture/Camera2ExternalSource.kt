package com.viper.camera.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.Locale
import java.util.concurrent.Executor

/**
 * Android's own support for USB cameras: on devices whose firmware enables the external camera
 * HAL, a plugged-in UVC camera appears in Camera2 with LENS_FACING_EXTERNAL. This source only
 * ever considers cameras that report LENS_FACING_EXTERNAL, so it can never fall back to the
 * phone's built-in cameras.
 *
 * All methods run on the controller's capture thread ([handler]).
 */
class Camera2ExternalSource(
    context: Context,
    private val handler: Handler,
    private val host: SourceHost,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var cameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var formats: List<VideoFormat> = emptyList()
    private var format: VideoFormat? = null
    private val controls = LinkedHashMap<String, HardwareControl>()
    private var closing = false

    val isOpen: Boolean get() = device != null
    val currentCameraId: String? get() = cameraId

    /** Ids of every camera the system reports as external (USB). */
    fun externalCameraIds(): List<String> = try {
        manager.cameraIdList.filter { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                CameraMetadata.LENS_FACING_EXTERNAL
        }
    } catch (e: Exception) {
        Log.w(TAG, "camera list failed", e)
        emptyList()
    }

    fun registerAvailability(cb: CameraManager.AvailabilityCallback) =
        manager.registerAvailabilityCallback(cb, handler)

    fun unregisterAvailability(cb: CameraManager.AvailabilityCallback) =
        manager.unregisterAvailabilityCallback(cb)

    fun cameraKey(id: String) = "cam2:$id"

    @SuppressLint("MissingPermission") // The controller only opens cameras once CAMERA is granted.
    fun open(id: String) {
        close()
        closing = false
        val chars = try {
            manager.getCameraCharacteristics(id)
        } catch (e: Exception) {
            host.onSourceLost("Camera $id is not readable: ${e.message}", retry = true)
            return
        }
        if (chars.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_EXTERNAL) {
            // Never a built-in camera, whatever id is passed in.
            host.onSourceLost("Camera $id is not an external camera", retry = false)
            return
        }
        cameraId = id
        characteristics = chars
        formats = listFormats(chars)
        val preferred = host.preferredFormatKey(cameraKey(id))
        format = formats.firstOrNull { it.key == preferred } ?: pickDefaultFormat(formats)
        host.onFormatsChanged(formats, format)
        buildControls(id, chars)
        host.onControlsChanged(controls.values.toList())
        host.report(CaptureState.Connecting(displayName(id), ActiveRoute.CAMERA2))
        try {
            manager.openCamera(id, deviceCallback, handler)
        } catch (e: CameraAccessException) {
            host.onSourceLost("Could not open camera: ${reasonOf(e)}", retry = true)
        } catch (e: SecurityException) {
            host.onSourceLost("Camera permission was withdrawn", retry = false)
        } catch (e: IllegalArgumentException) {
            host.onSourceLost("Camera disappeared before it opened", retry = true)
        }
    }

    fun close() {
        closing = true
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { device?.close() } catch (_: Exception) {}
        device = null
        surface?.let { host.releaseSurface(it) }
        surface = null
        cameraId = null
    }

    fun selectFormat(f: VideoFormat) {
        if (f == format) return
        format = f
        host.onFormatsChanged(formats, format)
        // A new output size needs a new session; the device itself stays open.
        startSession()
    }

    fun setControl(id: String, value: Int) {
        val c = controls[id] ?: return
        c.value = value.coerceIn(c.min, c.max)
        pushRepeatingRequest()
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (closing) { camera.close(); return }
            device = camera
            startSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (device === camera || device == null) {
                device = null
                closeSessionAndSurface()
                if (!closing) host.onSourceLost("Camera disconnected", retry = true)
            }
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            device = null
            closeSessionAndSurface()
            if (!closing) host.onSourceLost(deviceErrorText(error), retry = error != ERROR_CAMERA_DISABLED)
        }
    }

    private fun closeSessionAndSurface() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        surface?.let { host.releaseSurface(it) }
        surface = null
    }

    private fun startSession() {
        val dev = device ?: return
        val f = format ?: run { host.onSourceLost("Camera offers no usable format", retry = false); return }
        // One Surface for the life of the device: a format change only resizes its buffers, and
        // the new session takes over the same Surface (a second Surface on the same texture
        // could not connect while the old session is still closing).
        val s = surface?.also { host.resizeSurface(f.width, f.height) }
            ?: host.acquireSurface(f.width, f.height)
            ?: run { host.onSourceLost("Display surface not ready", retry = true); return }
        surface = s
        val cb = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(cs: CameraCaptureSession) {
                if (closing || device !== dev) { cs.close(); return }
                session = cs
                pushRepeatingRequest()
                host.report(CaptureState.Streaming(displayName(dev.id), ActiveRoute.CAMERA2, f))
            }

            override fun onConfigureFailed(cs: CameraCaptureSession) {
                cs.close()
                cameraId?.let { host.forgetPreferredFormat(cameraKey(it)) }
                host.onSourceLost("Camera refused ${f.label}", retry = true)
            }
        }
        try {
            session = null // createCaptureSession closes the previous session itself
            if (Build.VERSION.SDK_INT >= 28) {
                dev.createCaptureSession(SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(s)), executor, cb,
                ))
            } else {
                @Suppress("DEPRECATION")
                dev.createCaptureSession(listOf(s), cb, handler)
            }
        } catch (e: Exception) {
            host.onSourceLost("Could not start the stream: ${e.message}", retry = true)
        }
    }

    private fun pushRepeatingRequest() {
        val dev = device ?: return
        val cs = session ?: return
        val s = surface ?: return
        val chars = characteristics ?: return
        val f = format ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(s)
            fpsRangeFor(chars, f.fps)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            applyControls(b, chars)
            cs.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "repeating request failed", e)
        }
    }

    // ---- formats -------------------------------------------------------------------------

    private fun listFormats(chars: CameraCharacteristics): List<VideoFormat> {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyList()
        val sizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return emptyList()
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val rates = ranges.map { it.upper }.toSortedSet()
        val out = ArrayList<VideoFormat>()
        for (size in sizes) {
            val minDur = map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
            val maxFps = if (minDur > 0) (1_000_000_000.0 / minDur).toInt() else rates.lastOrNull() ?: 30
            val usable = rates.filter { it <= maxFps + 1 }.ifEmpty { listOf(maxFps) }
            for (r in usable) out += VideoFormat(size.width, size.height, r, "HAL")
        }
        return out.distinctBy { it.key }.sortedWith(
            compareByDescending<VideoFormat> { it.pixels }.thenByDescending { it.fps }
        )
    }

    /** Prefer a fixed range (steady frame timing); else the widest range that reaches [fps]. */
    private fun fpsRangeFor(chars: CameraCharacteristics, fps: Int): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.firstOrNull { it.lower == fps && it.upper == fps }
            ?: ranges.filter { it.upper == fps }.maxByOrNull { it.upper - it.lower }
    }

    // ---- controls ------------------------------------------------------------------------

    private fun buildControls(id: String, chars: CameraCharacteristics) {
        controls.clear()
        val key = cameraKey(id)
        fun add(c: HardwareControl) {
            host.savedControlValue(key, c.id)?.let { c.value = it.coerceIn(c.min, c.max) }
            controls[c.id] = c
        }
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet().orEmpty()
        val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps

        val aeModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.toSet().orEmpty()
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val canManualExposure = manualSensor && CameraMetadata.CONTROL_AE_MODE_OFF in aeModes &&
            expRange != null && isoRange != null
        if (canManualExposure) {
            add(HardwareControl("ae_auto", "Auto exposure", ControlKind.TOGGLE, 0, 1, 1))
            // Microseconds, capped at 1/15 s so the stream cannot drop to a crawl.
            val lo = (expRange!!.lower / 1000).toInt().coerceAtLeast(1)
            val hi = (expRange.upper / 1000).toInt().coerceAtMost(66_666).coerceAtLeast(lo + 1)
            add(HardwareControl("exposure_us", "Exposure time", ControlKind.RANGE, lo, hi,
                minOf(hi, 16_666), format = ::exposureText, disabledWhenOn = "ae_auto"))
            add(HardwareControl("iso", "Sensor gain (ISO)", ControlKind.RANGE,
                isoRange!!.lower, isoRange.upper, isoRange.lower, disabledWhenOn = "ae_auto"))
        }
        val comp = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        val compStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        if (comp != null && comp.upper > comp.lower) {
            val step = compStep?.toFloat() ?: 1f
            add(HardwareControl("ae_comp", "Exposure compensation", ControlKind.RANGE,
                comp.lower, comp.upper, 0, format = { String.format(Locale.US, "%+.1f EV", it * step) }))
        }

        val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toSet().orEmpty()
        if (minFocus > 0f && CameraMetadata.CONTROL_AF_MODE_OFF in afModes) {
            val hasAuto = CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes
            if (hasAuto) add(HardwareControl("af_auto", "Autofocus", ControlKind.TOGGLE, 0, 1, 1))
            // 0 = infinity; the slider runs in hundredths of a diopter.
            add(HardwareControl("focus", "Focus", ControlKind.RANGE, 0, (minFocus * 100).toInt(), 0,
                format = { if (it == 0) "∞" else String.format(Locale.US, "%.2f m", 100f / it) },
                disabledWhenOn = if (hasAuto) "af_auto" else null))
        }

        val awb = chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
        if (awb.size > 1) {
            val names = awb.map { awbName(it) }
            val def = awb.indexOf(CameraMetadata.CONTROL_AWB_MODE_AUTO).coerceAtLeast(0)
            add(HardwareControl("awb", "White balance", ControlKind.CHOICE, 0, awb.size - 1, def,
                choices = names))
        }

        val edge = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
        if (edge.size > 1) {
            add(HardwareControl("edge", "Sharpening (camera)", ControlKind.CHOICE, 0, edge.size - 1,
                edge.indexOf(CameraMetadata.EDGE_MODE_FAST).coerceAtLeast(0),
                choices = edge.map { edgeName(it) }))
        }
        val nr = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
        if (nr.size > 1) {
            add(HardwareControl("nr", "Noise reduction (camera)", ControlKind.CHOICE, 0, nr.size - 1,
                nr.indexOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST).coerceAtLeast(0),
                choices = nr.map { nrName(it) }))
        }

        val maxZoom = zoomMax(chars)
        if (maxZoom > 1.01f) {
            add(HardwareControl("zoom", "Zoom (camera pipeline)", ControlKind.RANGE, 100,
                (maxZoom * 100).toInt(), 100, format = { String.format(Locale.US, "%.2f×", it / 100f) }))
        }
    }

    private fun applyControls(b: CaptureRequest.Builder, chars: CameraCharacteristics) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        val aeAuto = controls["ae_auto"]?.value ?: 1
        if (controls.containsKey("ae_auto") && aeAuto == 0) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            controls["exposure_us"]?.let { b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, it.value * 1000L) }
            controls["iso"]?.let { b.set(CaptureRequest.SENSOR_SENSITIVITY, it.value) }
            format?.let { b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / it.fps) }
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            controls["ae_comp"]?.let { b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, it.value) }
        }
        controls["focus"]?.let { focus ->
            val afAuto = controls["af_auto"]?.value == 1
            if (afAuto) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.value / 100f)
            }
        }
        controls["awb"]?.let { c ->
            chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.getOrNull(c.value)
                ?.let { b.set(CaptureRequest.CONTROL_AWB_MODE, it) }
        }
        controls["edge"]?.let { c ->
            chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.getOrNull(c.value)
                ?.let { b.set(CaptureRequest.EDGE_MODE, it) }
        }
        controls["nr"]?.let { c ->
            chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.getOrNull(c.value)?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
        }
        controls["zoom"]?.let { c ->
            val ratio = c.value / 100f
            if (Build.VERSION.SDK_INT >= 30 &&
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
            ) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
            } else {
                chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { a ->
                    val w = (a.width() / ratio).toInt()
                    val h = (a.height() / ratio).toInt()
                    val l = a.left + (a.width() - w) / 2
                    val t = a.top + (a.height() - h) / 2
                    b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
                }
            }
        }
    }

    private fun zoomMax(chars: CameraCharacteristics): Float {
        if (Build.VERSION.SDK_INT >= 30) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { return it.upper }
        }
        return chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
    }

    private fun displayName(id: String) = "USB camera (system id $id)"

    companion object {
        private const val TAG = "ViperCam2"

        fun exposureText(us: Int): String =
            if (us >= 1000) String.format(Locale.US, "1/%d s", (1_000_000.0 / us).toInt().coerceAtLeast(1))
            else "$us µs"

        private fun reasonOf(e: CameraAccessException) = when (e.reason) {
            CameraAccessException.CAMERA_IN_USE -> "in use by another app"
            CameraAccessException.MAX_CAMERAS_IN_USE -> "too many cameras open"
            CameraAccessException.CAMERA_DISABLED -> "disabled by device policy"
            CameraAccessException.CAMERA_DISCONNECTED -> "disconnected"
            else -> "camera service error"
        }

        private fun deviceErrorText(error: Int) = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "Camera is in use by another app"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "Too many cameras open"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "Camera disabled by device policy"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "Camera stopped responding"
            else -> "Camera service failed"
        }

        private fun awbName(m: Int) = when (m) {
            CameraMetadata.CONTROL_AWB_MODE_OFF -> "Off"
            CameraMetadata.CONTROL_AWB_MODE_AUTO -> "Auto"
            CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "Incandescent"
            CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "Fluorescent"
            CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "Warm fluorescent"
            CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "Daylight"
            CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "Cloudy"
            CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "Twilight"
            CameraMetadata.CONTROL_AWB_MODE_SHADE -> "Shade"
            else -> "Mode $m"
        }

        private fun edgeName(m: Int) = when (m) {
            CameraMetadata.EDGE_MODE_OFF -> "Off"
            CameraMetadata.EDGE_MODE_FAST -> "Fast"
            CameraMetadata.EDGE_MODE_HIGH_QUALITY -> "High quality"
            CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG -> "ZSL"
            else -> "Mode $m"
        }

        private fun nrName(m: Int) = when (m) {
            CameraMetadata.NOISE_REDUCTION_MODE_OFF -> "Off"
            CameraMetadata.NOISE_REDUCTION_MODE_FAST -> "Fast"
            CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY -> "High quality"
            CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL -> "Minimal"
            CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG -> "ZSL"
            else -> "Mode $m"
        }
    }
}
