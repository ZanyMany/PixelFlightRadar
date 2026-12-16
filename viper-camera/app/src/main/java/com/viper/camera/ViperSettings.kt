package com.viper.camera

import android.content.SharedPreferences
import com.viper.camera.capture.Backend

enum class DisplayMode(val label: String) {
    /** One image size and spacing for both eyes; only the flips are per eye. */
    SIDE_BY_SIDE("Side by side"),
    /** Each eye has its own offset and scale on top of the shared size and spacing. */
    INDEPENDENT("Independent eyes"),
    /** One large image across the screen, for checking the camera itself. */
    SINGLE("Single (troubleshoot)"),
}

enum class ScreenOrientation(val label: String) {
    LANDSCAPE("Landscape"),
    REVERSE_LANDSCAPE("Landscape, flipped"),
    AUTO_LANDSCAPE("Auto (follows tilt)"),
}

data class EyeSettings(
    var offsetXmm: Float = 0f,
    var offsetYmm: Float = 0f,
    var scale: Float = 1f,
    var flipH: Boolean = false,
    var flipV: Boolean = false,
)

/** Shared crop of the camera picture, as fractions removed from each edge. */
data class Crop(
    var left: Float = 0f,
    var right: Float = 0f,
    var top: Float = 0f,
    var bottom: Float = 0f,
)

/** Night-vision phosphor colours. The picture becomes monochrome in this colour. */
enum class NightTint(val label: String, val r: Float, val g: Float, val b: Float) {
    OFF("Off (camera colours)", 1f, 1f, 1f),
    GREEN("Green phosphor", 0.25f, 1f, 0.30f),
    WHITE("White phosphor", 0.85f, 0.95f, 1f),
    AMBER("Amber", 1f, 0.62f, 0.12f),
    RED("Red (keeps night vision)", 1f, 0.10f, 0.06f),
    MONO("Black & white", 1f, 1f, 1f),
}

/** Image adjustments done on the GPU by this app (as opposed to settings sent to the camera). */
data class DigitalAdjust(
    var brightness: Float = 0f,   // -0.5 .. 0.5 added
    var contrast: Float = 1f,     // 0.2 .. 3 multiplier around mid-grey
    var saturation: Float = 1f,   // 0 (grey) .. 2
    var sharpness: Float = 0f,    // 0 (off) .. 2
    var zoom: Float = 1f,         // 1 .. 4, crops the centre
    var tint: NightTint = NightTint.OFF,
    var tintStrength: Float = 1f, // 0 .. 1, blend between camera colours and the tint
    var vignette: Float = 0f,     // 0 (off) .. 1 (round tube view, black outside)
) {
    val isNeutralColour: Boolean
        get() = brightness == 0f && contrast == 1f && saturation == 1f
}

/** Everything the user can set. All sizes are in millimetres on the screen surface. */
data class ViperSettings(
    var mode: DisplayMode = DisplayMode.SIDE_BY_SIDE,
    /** Width of each eye image in mm; 0 = fill its half of the screen. */
    var imageWidthMm: Float = 0f,
    /** Distance between the two image centres in mm; 0 = centre of each half. */
    var separationMm: Float = 0f,
    var verticalOffsetMm: Float = 0f,
    /** Keep each eye's picture inside its own half so neither eye sees the other's image. */
    var clipToHalf: Boolean = true,
    /** Fill each eye's area completely by trimming the picture's edges, instead of fitting it whole. */
    var fill: Boolean = false,
    var left: EyeSettings = EyeSettings(),
    var right: EyeSettings = EyeSettings(),
    var crop: Crop = Crop(),
    var digital: DigitalAdjust = DigitalAdjust(),
    var showHud: Boolean = true,
    /** Window brightness, 0.01 .. 1; negative = follow the system setting. */
    var screenBrightness: Float = -1f,
    var orientation: ScreenOrientation = ScreenOrientation.LANDSCAPE,
    var backend: Backend = Backend.AUTO,
) {
    fun deepCopy(): ViperSettings = copy(
        left = left.copy(), right = right.copy(), crop = crop.copy(), digital = digital.copy()
    )

    fun save(p: SharedPreferences) {
        p.edit().apply {
            putString("mode", mode.name)
            putFloat("imageWidthMm", imageWidthMm)
            putFloat("separationMm", separationMm)
            putFloat("verticalOffsetMm", verticalOffsetMm)
            putBoolean("clipToHalf", clipToHalf)
            putBoolean("fill", fill)
            putEye("left", left)
            putEye("right", right)
            putFloat("crop.l", crop.left); putFloat("crop.r", crop.right)
            putFloat("crop.t", crop.top); putFloat("crop.b", crop.bottom)
            putFloat("dig.brightness", digital.brightness)
            putFloat("dig.contrast", digital.contrast)
            putFloat("dig.saturation", digital.saturation)
            putFloat("dig.sharpness", digital.sharpness)
            putFloat("dig.zoom", digital.zoom)
            putString("dig.tint", digital.tint.name)
            putFloat("dig.tintStrength", digital.tintStrength)
            putFloat("dig.vignette", digital.vignette)
            putBoolean("showHud", showHud)
            putFloat("screenBrightness", screenBrightness)
            putString("orientation", orientation.name)
            putString("backend", backend.name)
        }.apply()
    }

    private fun SharedPreferences.Editor.putEye(p: String, e: EyeSettings) {
        putFloat("$p.x", e.offsetXmm); putFloat("$p.y", e.offsetYmm); putFloat("$p.scale", e.scale)
        putBoolean("$p.flipH", e.flipH); putBoolean("$p.flipV", e.flipV)
    }

    companion object {
        fun load(p: SharedPreferences): ViperSettings {
            val d = ViperSettings()
            fun eye(prefix: String) = EyeSettings(
                p.getFloat("$prefix.x", 0f), p.getFloat("$prefix.y", 0f), p.getFloat("$prefix.scale", 1f),
                p.getBoolean("$prefix.flipH", false), p.getBoolean("$prefix.flipV", false),
            )
            return ViperSettings(
                mode = enumOr(p.getString("mode", null), d.mode),
                imageWidthMm = p.getFloat("imageWidthMm", d.imageWidthMm),
                separationMm = p.getFloat("separationMm", d.separationMm),
                verticalOffsetMm = p.getFloat("verticalOffsetMm", d.verticalOffsetMm),
                clipToHalf = p.getBoolean("clipToHalf", d.clipToHalf),
                fill = p.getBoolean("fill", d.fill),
                left = eye("left"),
                right = eye("right"),
                crop = Crop(p.getFloat("crop.l", 0f), p.getFloat("crop.r", 0f), p.getFloat("crop.t", 0f), p.getFloat("crop.b", 0f)),
                digital = DigitalAdjust(
                    p.getFloat("dig.brightness", 0f), p.getFloat("dig.contrast", 1f),
                    p.getFloat("dig.saturation", 1f), p.getFloat("dig.sharpness", 0f), p.getFloat("dig.zoom", 1f),
                    tint = enumOr(p.getString("dig.tint", null), NightTint.OFF),
                    tintStrength = p.getFloat("dig.tintStrength", 1f),
                    vignette = p.getFloat("dig.vignette", 0f),
                ),
                showHud = p.getBoolean("showHud", d.showHud),
                screenBrightness = p.getFloat("screenBrightness", d.screenBrightness),
                orientation = enumOr(p.getString("orientation", null), d.orientation),
                backend = enumOr(p.getString("backend", null), d.backend),
            )
        }

        private inline fun <reified E : Enum<E>> enumOr(name: String?, fallback: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: fallback
    }
}
