package com.viper.camera.render

import com.viper.camera.DisplayMode
import com.viper.camera.EyeSettings
import com.viper.camera.ViperSettings

/**
 * Where one eye's picture goes, in screen pixels (origin top-left, y down), and which part of
 * the camera texture fills it, in texture coordinates (origin bottom-left, y up, 0..1 before
 * the SurfaceTexture transform).
 */
data class EyeRect(
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val clipLeft: Float, val clipTop: Float, val clipRight: Float, val clipBottom: Float,
    val u0: Float, val v0: Float, val u1: Float, val v1: Float,
    val flipH: Boolean, val flipV: Boolean,
) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
}

/** Pure geometry for the eyepiece layouts. No Android types, so it is unit-tested on the JVM. */
object EyeLayout {

    private const val MIN_SPAN = 0.05f

    /**
     * @param pxPerMm screen density, so millimetre settings match the physical screen.
     * @param srcW,srcH size of the camera frames; only their ratio matters.
     * @return one rect for SINGLE mode, else left then right.
     */
    fun compute(
        s: ViperSettings, screenW: Int, screenH: Int, pxPerMm: Float, srcW: Int, srcH: Int,
    ): List<EyeRect> {
        if (screenW <= 0 || screenH <= 0) return emptyList()
        val w = screenW.toFloat()
        val h = screenH.toFloat()

        // Source window in image space (y down): crop, then digital zoom about its centre.
        var x0 = s.crop.left.coerceIn(0f, 1f - MIN_SPAN)
        var x1 = (1f - s.crop.right).coerceIn(x0 + MIN_SPAN, 1f)
        var y0 = s.crop.top.coerceIn(0f, 1f - MIN_SPAN)
        var y1 = (1f - s.crop.bottom).coerceIn(y0 + MIN_SPAN, 1f)
        val zoom = s.digital.zoom.coerceIn(1f, 8f)
        if (zoom > 1f) {
            val cx = (x0 + x1) / 2f; val cy = (y0 + y1) / 2f
            val hw = (x1 - x0) / (2f * zoom); val hh = (y1 - y0) / (2f * zoom)
            x0 = cx - hw; x1 = cx + hw; y0 = cy - hh; y1 = cy + hh
        }
        val sw = if (srcW > 0) srcW.toFloat() else 16f
        val sh = if (srcH > 0) srcH.toFloat() else 9f
        var aspect = (sw * (x1 - x0)) / (sh * (y1 - y0))

        // Fill: trim the picture evenly on its long sides until it has the same shape as the
        // area it goes in (the whole screen, or each eye's half / chosen width × screen height).
        if (s.fill) {
            val winW = when {
                s.mode == DisplayMode.SINGLE -> w
                s.imageWidthMm > 0f -> s.imageWidthMm * pxPerMm
                else -> w / 2f
            }
            val target = winW / h
            if (aspect > target) {
                val keep = (x1 - x0) * target / aspect
                val cx = (x0 + x1) / 2f
                x0 = cx - keep / 2f; x1 = cx + keep / 2f
            } else if (aspect < target) {
                val keep = (y1 - y0) * aspect / target
                val cy = (y0 + y1) / 2f
                y0 = cy - keep / 2f; y1 = cy + keep / 2f
            }
            aspect = target
        }

        // Texture space has y up.
        val u0 = x0; val u1 = x1; val v0 = 1f - y1; val v1 = 1f - y0

        if (s.mode == DisplayMode.SINGLE) {
            val (iw, ih) = fit(w, h, aspect)
            val l = (w - iw) / 2f; val t = (h - ih) / 2f
            return listOf(
                EyeRect(l, t, l + iw, t + ih, 0f, 0f, w, h, u0, v0, u1, v1, s.left.flipH, s.left.flipV)
            )
        }

        val half = w / 2f
        var baseW = if (s.imageWidthMm > 0f) s.imageWidthMm * pxPerMm else half
        var baseH = baseW / aspect
        if (s.fill) {
            baseH = h; baseW = h * aspect
        } else if (s.imageWidthMm <= 0f && baseH > h) {
            // Fit: the largest picture that fits the half without trimming it.
            baseH = h; baseW = h * aspect
        }
        val sep = if (s.separationMm > 0f) s.separationMm * pxPerMm else half
        val cy = h / 2f - s.verticalOffsetMm * pxPerMm

        fun eye(e: EyeSettings, isLeft: Boolean): EyeRect {
            val independent = s.mode == DisplayMode.INDEPENDENT
            val scale = if (independent) e.scale.coerceIn(0.2f, 3f) else 1f
            val iw = baseW * scale; val ih = baseH * scale
            val dx = if (independent) e.offsetXmm * pxPerMm else 0f
            val dy = if (independent) e.offsetYmm * pxPerMm else 0f
            val cx = w / 2f + (if (isLeft) -sep else sep) / 2f + dx
            val ecy = cy - dy   // positive offsets move the picture up
            val cl = if (!s.clipToHalf) 0f else if (isLeft) 0f else half
            val cr = if (!s.clipToHalf) w else if (isLeft) half else w
            return EyeRect(
                cx - iw / 2f, ecy - ih / 2f, cx + iw / 2f, ecy + ih / 2f,
                cl, 0f, cr, h, u0, v0, u1, v1, e.flipH, e.flipV,
            )
        }
        return listOf(eye(s.left, true), eye(s.right, false))
    }

    /** Largest box with the given aspect ratio inside w×h. */
    fun fit(w: Float, h: Float, aspect: Float): Pair<Float, Float> =
        if (w / h > aspect) Pair(h * aspect, h) else Pair(w, w / aspect)
}
