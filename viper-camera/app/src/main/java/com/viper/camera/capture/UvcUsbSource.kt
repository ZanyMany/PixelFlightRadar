package com.viper.camera.capture

import android.content.Context
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.util.Log
import android.view.Surface
import com.serenegiant.usb.DeviceFilter
import com.serenegiant.usb.USBMonitor
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.UVCControl
import com.serenegiant.usb.UVCParam
import com.viper.camera.R

/**
 * Direct USB Video Class access through the Android USB Host API, for phones whose firmware
 * does not list USB cameras in Camera2. libusb/libuvc (from the UVCAndroid library) talk to the
 * camera; for MJPEG, libjpeg-turbo decodes each frame and writes it straight into the Surface
 * of the renderer's camera texture. Frames never pass through Java.
 *
 * All camera calls run on the controller's capture thread ([handler]).
 */
class UvcUsbSource(
    private val context: Context,
    private val handler: Handler,
    private val host: SourceHost,
    private val events: Events,
) {
    interface Events {
        fun onUsbCameraAttached(device: UsbDevice)
        fun onUsbCameraDetached(device: UsbDevice)
        fun onUsbAccessDenied(device: UsbDevice)
    }

    private var monitor: USBMonitor? = null
    private var camera: UVCCamera? = null
    private var device: UsbDevice? = null
    private var surface: Surface? = null
    private var formats: List<VideoFormat> = emptyList()
    private var format: VideoFormat? = null
    private val controls = LinkedHashMap<String, UvcControlBinding>()

    val isOpen: Boolean get() = camera != null
    val currentDevice: UsbDevice? get() = device

    fun start() {
        if (monitor != null) return
        val m = USBMonitor(context, listener, handler)
        m.setDeviceFilter(DeviceFilter.getDeviceFilters(context, R.xml.device_filter))
        // Polls for cameras already plugged in (and new ones) and reports them via onAttach.
        m.register()
        monitor = m
    }

    fun stop() {
        close()
        monitor?.let {
            try { it.unregister() } catch (_: Exception) {}
            try { it.destroy() } catch (_: Exception) {}
        }
        monitor = null
    }

    fun attachedCameras(): List<UsbDevice> = try {
        monitor?.deviceList.orEmpty()
    } catch (_: Exception) { emptyList() }

    fun hasAccess(d: UsbDevice) = monitor?.hasPermission(d) == true

    /** Opens the camera, asking Android for USB access first if this app does not have it. */
    fun requestOpen(d: UsbDevice) {
        val m = monitor ?: return
        host.report(CaptureState.Connecting(nameOf(d), ActiveRoute.UVC))
        // With access already granted this opens the device at once (onDeviceOpen);
        // otherwise Android shows its USB permission dialog.
        m.requestPermission(d)
    }

    fun cameraKey(d: UsbDevice) = "uvc:%04x:%04x".format(d.vendorId, d.productId)

    fun close() {
        camera?.let { c ->
            try { c.stopPreview() } catch (_: Exception) {}
            try { c.destroy() } catch (_: Exception) {}
        }
        camera = null
        device = null
        surface?.let { host.releaseSurface(it) }
        surface = null
        controls.clear()
    }

    fun selectFormat(f: VideoFormat) {
        val c = camera ?: return
        if (f == format) return
        val previous = format
        try { c.stopPreview() } catch (_: Exception) {}
        if (!startStream(c, f)) {
            // Fall back to what was working rather than leaving the eyepieces dark.
            if (previous != null && startStream(c, previous)) {
                host.report(CaptureState.Failed("Camera refused ${f.label}; kept ${previous.label}", retrying = false))
                device?.let { host.report(CaptureState.Streaming(nameOf(it), ActiveRoute.UVC, previous)) }
            } else {
                host.onSourceLost("Camera refused ${f.label}", retry = true)
            }
        }
    }

    fun setControl(id: String, value: Int) {
        val b = controls[id] ?: return
        val v = value.coerceIn(b.info.min, b.info.max)
        try {
            b.set(v)
            b.info.value = v
        } catch (e: Exception) {
            Log.w(TAG, "control $id failed", e)
        }
    }

    private val listener = object : USBMonitor.OnDeviceConnectListener {
        override fun onAttach(device: UsbDevice) {
            handler.post { events.onUsbCameraAttached(device) }
        }

        override fun onDetach(device: UsbDevice) {
            handler.post {
                if (this@UvcUsbSource.device?.deviceName == device.deviceName) {
                    close()
                    host.onSourceLost("USB camera unplugged", retry = true)
                }
                events.onUsbCameraDetached(device)
            }
        }

        override fun onDeviceOpen(device: UsbDevice, ctrlBlock: USBMonitor.UsbControlBlock, createNew: Boolean) {
            handler.post { openCamera(device, ctrlBlock) }
        }

        override fun onDeviceClose(device: UsbDevice, ctrlBlock: USBMonitor.UsbControlBlock) {
            handler.post {
                if (this@UvcUsbSource.device?.deviceName == device.deviceName) {
                    close()
                    host.onSourceLost("USB connection closed", retry = true)
                }
            }
        }

        override fun onCancel(device: UsbDevice) {
            handler.post { events.onUsbAccessDenied(device) }
        }

        override fun onError(device: UsbDevice, e: USBMonitor.USBException) {
            handler.post {
                Log.w(TAG, "USB error", e)
                host.onSourceLost("USB error: ${e.message ?: "unknown"}", retry = true)
            }
        }
    }

    private fun openCamera(d: UsbDevice, block: USBMonitor.UsbControlBlock) {
        close()
        val c = UVCCamera(UVCParam())
        val rc = try { c.open(block) } catch (e: Exception) { Log.w(TAG, "open", e); -1 }
        if (rc != 0) {
            try { c.destroy() } catch (_: Exception) {}
            host.onSourceLost(openErrorText(rc), retry = true)
            return
        }
        camera = c
        device = d
        formats = readFormats(c)
        if (formats.isEmpty()) {
            close()
            host.onSourceLost("Camera reports no MJPEG or YUYV video formats", retry = false)
            return
        }
        val key = cameraKey(d)
        val preferred = host.preferredFormatKey(key)
        val first = formats.firstOrNull { it.key == preferred } ?: pickDefaultFormat(formats)!!
        // Try the preferred format, then the others from most to least likely to work.
        val order = listOf(first) + formats.filter { it != first }.sortedWith(
            compareBy<VideoFormat> { if (it.encoding == "MJPEG") 0 else 1 }
                .thenByDescending { it.fps }.thenBy { it.pixels }
        )
        val ok = order.take(6).firstOrNull { startStream(c, it) }
        if (ok == null) {
            close()
            host.onSourceLost("Camera would not start streaming in any offered format", retry = true)
            return
        }
        buildControls(c, key)
        host.onControlsChanged(controls.values.map { it.info })
    }

    /** Configures [f] and starts the stream into a fresh Surface. True when frames are flowing. */
    private fun startStream(c: UVCCamera, f: VideoFormat): Boolean {
        return try {
            c.setPreviewSize(f.width, f.height, f.code, f.fps)
            // Keep one Surface for the whole connection; a format change only resizes it.
            val s = surface?.also { host.resizeSurface(f.width, f.height) }
                ?: host.acquireSurface(f.width, f.height) ?: return false
            surface = s
            c.setPreviewDisplay(s)
            c.startPreview()
            format = f
            host.onFormatsChanged(formats, f)
            device?.let { host.report(CaptureState.Streaming(nameOf(it), ActiveRoute.UVC, f)) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "format ${f.label} failed", e)
            try { c.stopPreview() } catch (_: Exception) {}
            false
        }
    }

    private fun readFormats(c: UVCCamera): List<VideoFormat> {
        val sizes = try { c.supportedSizeList } catch (_: Exception) { null } ?: return emptyList()
        val out = ArrayList<VideoFormat>()
        for (s in sizes) {
            val enc = when (s.type) {
                UVCCamera.UVC_VS_FRAME_MJPEG -> "MJPEG"
                UVCCamera.UVC_VS_FRAME_UNCOMPRESSED -> "YUYV"
                else -> continue
            }
            val rates = s.fpsList?.takeIf { it.isNotEmpty() } ?: listOf(s.fps)
            for (r in rates) if (r > 0) out += VideoFormat(s.width, s.height, r, enc, s.type)
        }
        return out.distinctBy { it.key }.sortedWith(
            compareBy<VideoFormat> { it.encoding }.thenByDescending { it.pixels }.thenByDescending { it.fps }
        )
    }

    // ---- hardware controls -----------------------------------------------------------------

    private class UvcControlBinding(val info: HardwareControl, val set: (Int) -> Unit)

    private fun buildControls(c: UVCCamera, key: String) {
        controls.clear()
        val ctl = c.control ?: return
        try { ctl.updateCameraParams() } catch (_: Exception) {}

        fun range(
            id: String, label: String, enabled: () -> Boolean, limit: () -> IntArray?,
            get: () -> Int, set: (Int) -> Unit, format: (Int) -> String = { it.toString() },
            disabledWhenOn: String? = null,
        ) {
            try {
                if (!enabled()) return
                val l = limit() ?: return
                if (l.size < 3 || l[1] <= l[0]) return
                val info = HardwareControl(id, label, ControlKind.RANGE, l[0], l[1],
                    l[2].coerceIn(l[0], l[1]), get().coerceIn(l[0], l[1]), format = format,
                    disabledWhenOn = disabledWhenOn)
                controls[id] = UvcControlBinding(info, set)
            } catch (e: Exception) {
                Log.w(TAG, "control $id unreadable", e)
            }
        }

        fun toggle(id: String, label: String, enabled: () -> Boolean, get: () -> Boolean, set: (Boolean) -> Unit) {
            try {
                if (!enabled()) return
                val info = HardwareControl(id, label, ControlKind.TOGGLE, 0, 1, 1, if (get()) 1 else 0)
                controls[id] = UvcControlBinding(info) { set(it == 1) }
            } catch (e: Exception) {
                Log.w(TAG, "control $id unreadable", e)
            }
        }

        // Auto modes first so the manual values below are applied with the right mode in place.
        toggle("ae_auto", "Auto exposure", ctl::isAutoExposureModeEnable, ctl::isExposureTimeAuto, ctl::setExposureTimeAuto)
        range("exposure", "Exposure time", ctl::isExposureTimeAbsoluteEnable, ctl::updateExposureTimeAbsoluteLimit,
            ctl::getExposureTimeAbsolute, ctl::setExposureTimeAbsolute,
            // UVC exposure is in units of 100 µs.
            format = { Camera2ExternalSource.exposureText(it * 100) }, disabledWhenOn = "ae_auto")
        range("gain", "Gain", ctl::isGainEnable, ctl::updateGainLimit, ctl::getGain, ctl::setGain)
        range("brightness", "Brightness", ctl::isBrightnessEnable, ctl::updateBrightnessLimit, ctl::getBrightness, ctl::setBrightness)
        range("contrast", "Contrast", ctl::isContrastEnable, ctl::updateContrastLimit, ctl::getContrast, ctl::setContrast)
        range("saturation", "Saturation", ctl::isSaturationEnable, ctl::updateSaturationLimit, ctl::getSaturation, ctl::setSaturation)
        range("sharpness", "Sharpness", ctl::isSharpnessEnable, ctl::updateSharpnessLimit, ctl::getSharpness, ctl::setSharpness)
        range("gamma", "Gamma", ctl::isGammaEnable, ctl::updateGammaLimit, ctl::getGamma, ctl::setGamma)
        range("backlight", "Backlight compensation", ctl::isBacklightCompEnable, ctl::updateBacklightCompLimit,
            ctl::getBacklightComp, ctl::setBacklightComp)
        toggle("wb_auto", "Auto white balance", ctl::isWhiteBalanceAutoEnable, ctl::getWhiteBalanceAuto, ctl::setWhiteBalanceAuto)
        range("wb", "White balance", ctl::isWhiteBalanceEnable, ctl::updateWhiteBalanceLimit,
            ctl::getWhiteBalance, ctl::setWhiteBalance, format = { "$it K" }, disabledWhenOn = "wb_auto")
        toggle("af_auto", "Autofocus", ctl::isFocusAutoEnable, ctl::getFocusAuto, ctl::setFocusAuto)
        range("focus", "Focus", ctl::isFocusAbsoluteEnable, ctl::updateFocusAbsoluteLimit,
            ctl::getFocusAbsolute, ctl::setFocusAbsolute, disabledWhenOn = "af_auto")
        range("zoom", "Zoom (camera)", ctl::isZoomAbsoluteEnable, ctl::updateZoomAbsoluteLimit,
            ctl::getZoomAbsolute, ctl::setZoomAbsolute)
        powerLine(ctl)

        // Re-apply what the user set last time for this camera model.
        for ((id, b) in controls) {
            val saved = host.savedControlValue(key, id) ?: continue
            setControl(id, saved)
            if (b.info.kind == ControlKind.TOGGLE) b.info.value = saved.coerceIn(0, 1)
        }
    }

    private fun powerLine(ctl: UVCControl) {
        try {
            if (!ctl.isPowerlineFrequencyEnable) return
            val l = ctl.updatePowerlineFrequencyLimit() ?: return
            if (l.size < 3 || l[1] <= l[0]) return
            val names = listOf("Off", "50 Hz", "60 Hz", "Auto")
            val choices = (l[0]..l[1]).map { names.getOrElse(it) { "Mode $it" } }
            // CHOICE values are indexes into choices; the camera value is index + min.
            val info = HardwareControl("powerline", "Anti-flicker", ControlKind.CHOICE, 0, l[1] - l[0],
                (l[2] - l[0]).coerceIn(0, l[1] - l[0]),
                (ctl.powerlineFrequency - l[0]).coerceIn(0, l[1] - l[0]), choices = choices)
            controls["powerline"] = UvcControlBinding(info) { ctl.powerlineFrequency = it + l[0] }
        } catch (e: Exception) {
            Log.w(TAG, "anti-flicker unreadable", e)
        }
    }

    companion object {
        private const val TAG = "ViperUvc"

        fun nameOf(d: UsbDevice): String {
            val n = listOfNotNull(d.manufacturerName?.trim(), d.productName?.trim())
                .filter { it.isNotEmpty() }.distinct().joinToString(" ")
            return n.ifEmpty { "USB camera %04x:%04x".format(d.vendorId, d.productId) }
        }

        private fun openErrorText(rc: Int) = when (rc) {
            UVCCamera.UVC_ERROR_BUSY -> "Camera is busy (another app or the system camera service holds it)"
            -1 -> "Could not open the USB camera"
            else -> "USB camera open failed (code $rc)"
        }
    }
}
