package com.viper.camera.capture

import android.view.Surface

/** Which route to the camera the app may use. */
enum class Backend(val label: String) {
    /** Use the system's external-camera support when it lists the camera, else go direct over USB. */
    AUTO("Auto"),
    /** Only Android's Camera2 external (USB) cameras. Never the phone's built-in cameras. */
    SYSTEM("System (Camera2)"),
    /** Only direct USB Video Class access through the USB Host API. */
    USB("Direct USB (UVC)"),
}

/** The route a connected camera is actually using right now. */
enum class ActiveRoute(val shortLabel: String) {
    CAMERA2("CAM2"),
    UVC("USB"),
}

/**
 * One capture mode the camera offers. [encoding] is what travels over the cable:
 * "MJPEG" or "YUYV" for direct USB, "HAL" when the system camera service delivers frames.
 */
data class VideoFormat(
    val width: Int,
    val height: Int,
    val fps: Int,
    val encoding: String,
    /** Backend-specific format code (UVC frame descriptor type); 0 for Camera2. */
    val code: Int = 0,
) {
    val key: String get() = "${width}x$height@$fps/$encoding"
    val label: String get() = "$width×$height  $fps fps  $encoding"
    val pixels: Int get() = width * height
}

enum class ControlKind { RANGE, TOGGLE, CHOICE }

/**
 * A setting the connected camera itself supports. Only controls the camera reports as
 * supported are created, so nothing on screen is a dead control.
 */
data class HardwareControl(
    val id: String,
    val label: String,
    val kind: ControlKind,
    val min: Int = 0,
    val max: Int = 1,
    val default: Int = 0,
    var value: Int = default,
    val choices: List<String> = emptyList(),
    /** Turns a raw value into what the panel shows, e.g. "1/120 s". */
    val format: (Int) -> String = { it.toString() },
    /** Id of a toggle that must be off for this control to have any effect (e.g. auto exposure). */
    val disabledWhenOn: String? = null,
)

/** What the controller reports to the screen. */
sealed class CaptureState {
    /** CAMERA permission not granted yet. */
    object NeedsPermission : CaptureState()
    /** Nothing connected that this app can use. */
    data class Searching(val detail: String) : CaptureState()
    /** A USB camera is attached but Android has not granted this app access to it. */
    data class NeedsUsbAccess(val deviceName: String) : CaptureState()
    data class Connecting(val deviceName: String, val route: ActiveRoute) : CaptureState()
    data class Streaming(
        val deviceName: String,
        val route: ActiveRoute,
        val format: VideoFormat,
    ) : CaptureState()
    data class Failed(val message: String, val retrying: Boolean) : CaptureState()
}

/** Everything a backend needs from the rest of the app. */
interface SourceHost {
    /** A fresh producer Surface on the renderer's single camera texture, sized for [w]×[h]. */
    fun acquireSurface(w: Int, h: Int): Surface?
    /** New frame size for the existing producer Surface (format change without reconnecting). */
    fun resizeSurface(w: Int, h: Int)
    fun releaseSurface(surface: Surface)
    fun preferredFormatKey(cameraKey: String): String?
    /** The saved format was refused by the camera; fall back to the default next time. */
    fun forgetPreferredFormat(cameraKey: String)
    fun savedControlValue(cameraKey: String, controlId: String): Int?
    fun report(state: CaptureState)
    fun onFormatsChanged(formats: List<VideoFormat>, current: VideoFormat?)
    fun onControlsChanged(controls: List<HardwareControl>)
    /** Backend lost its camera; the controller decides whether and when to retry. */
    fun onSourceLost(reason: String, retry: Boolean)
}

/** Default choice when the user has not picked a format for this camera before. */
fun pickDefaultFormat(formats: List<VideoFormat>): VideoFormat? {
    if (formats.isEmpty()) return null
    // Highest frame rate first (lower latency per frame), then the largest picture no wider
    // than 1280 px: one eye on a phone is about that wide, and MJPEG decode time grows with size.
    val maxFps = formats.maxOf { it.fps }
    val fast = formats.filter { it.fps >= minOf(maxFps, 30) }.ifEmpty { formats }
    val fit = fast.filter { it.width <= 1280 }.ifEmpty { fast }
    return fit.sortedWith(
        compareByDescending<VideoFormat> { it.fps }
            .thenByDescending { it.pixels }
            .thenBy { if (it.encoding == "MJPEG") 0 else 1 }
    ).first()
}
