package com.viper.camera.render

import com.viper.camera.DisplayMode
import com.viper.camera.ViperSettings
import com.viper.camera.capture.VideoFormat
import com.viper.camera.capture.pickDefaultFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Geometry checks for the eyepiece layouts. These run on the JVM, without a phone or camera:
 * they prove the maths, not that any camera works.
 */
class EyeLayoutTest {
    // A typical phone in landscape: 2400×1080 px at ~16 px/mm (about 150 × 68 mm).
    private val w = 2400; private val h = 1080; private val ppm = 16f
    private val eps = 0.01f

    private fun layout(s: ViperSettings, sw: Int = 1280, sh: Int = 720) = EyeLayout.compute(s, w, h, ppm, sw, sh)

    @Test fun sideBySideFillsEachHalfSymmetrically() {
        val r = layout(ViperSettings())
        assertEquals(2, r.size)
        val (l, rt) = r
        // 16:9 into a 1200×1080 half: width-limited, 1200×675.
        assertEquals(1200f, l.width, eps); assertEquals(675f, l.height, eps)
        assertEquals(600f, l.centerX, eps); assertEquals(1800f, rt.centerX, eps)
        assertEquals(540f, l.centerY, eps); assertEquals(540f, rt.centerY, eps)
        // Both eyes sample the same part of the same texture.
        assertEquals(listOf(l.u0, l.v0, l.u1, l.v1), listOf(rt.u0, rt.v0, rt.u1, rt.v1))
    }

    @Test fun tallSourceIsHeightLimited() {
        val (l, _) = layout(ViperSettings(), 1080, 1440) // 3:4 portrait camera
        assertEquals(1080f, l.height, eps)
        assertEquals(810f, l.width, eps)
    }

    @Test fun millimetreSizeAndSeparationUseScreenDensity() {
        val s = ViperSettings(imageWidthMm = 50f, separationMm = 64f, verticalOffsetMm = 5f)
        val (l, r) = layout(s)
        assertEquals(800f, l.width, eps)                  // 50 mm × 16 px/mm
        assertEquals(64f * ppm, r.centerX - l.centerX, eps)
        assertEquals(540f - 80f, l.centerY, eps)          // +5 mm moves up
    }

    @Test fun sideBySideIgnoresPerEyeOffsetsButKeepsFlips() {
        val s = ViperSettings()
        s.left.offsetXmm = 10f; s.left.scale = 1.4f; s.right.flipH = true
        val (l, r) = layout(s)
        assertEquals(600f, l.centerX, eps)
        assertEquals(1200f, l.width, eps)
        assertFalse(l.flipH); assertTrue(r.flipH)
    }

    @Test fun independentAppliesEachEyeSeparately() {
        val s = ViperSettings(mode = DisplayMode.INDEPENDENT, imageWidthMm = 50f)
        s.left.offsetXmm = 2f; s.left.offsetYmm = -1f
        s.right.scale = 0.5f; s.right.flipV = true
        val (l, r) = layout(s)
        assertEquals(600f + 32f, l.centerX, eps)
        assertEquals(540f + 16f, l.centerY, eps)
        assertEquals(800f, l.width, eps)
        assertEquals(400f, r.width, eps)
        assertEquals(1800f, r.centerX, eps)
        assertTrue(r.flipV); assertFalse(l.flipV)
    }

    @Test fun clipKeepsEachEyeInItsHalf() {
        val (l, r) = layout(ViperSettings())
        assertEquals(0f, l.clipLeft, eps); assertEquals(1200f, l.clipRight, eps)
        assertEquals(1200f, r.clipLeft, eps); assertEquals(2400f, r.clipRight, eps)
        val (l2, r2) = layout(ViperSettings(clipToHalf = false))
        assertEquals(2400f, l2.clipRight, eps); assertEquals(0f, r2.clipLeft, eps)
    }

    @Test fun singleModeFitsWholeScreen() {
        val r = layout(ViperSettings(mode = DisplayMode.SINGLE))
        assertEquals(1, r.size)
        assertEquals(1080f, r[0].height, eps)
        assertEquals(1920f, r[0].width, eps)
        assertEquals(1200f, r[0].centerX, eps)
    }

    @Test fun cropAndZoomNarrowTheTextureWindowAndKeepAspect() {
        val s = ViperSettings()
        s.crop.left = 0.1f; s.crop.right = 0.1f; s.crop.top = 0.2f
        val (l, _) = layout(s)
        assertEquals(0.1f, l.u0, eps); assertEquals(0.9f, l.u1, eps)
        // Texture y is up: cropping the top lowers v1.
        assertEquals(0f, l.v0, eps); assertEquals(0.8f, l.v1, eps)
        // Picture aspect follows the crop: (1280×0.8)/(720×0.8) = 16:9 still.
        assertEquals(16f / 9f, l.width / l.height, 0.001f)

        val z = ViperSettings(); z.digital.zoom = 2f
        val (lz, _) = layout(z)
        assertEquals(0.25f, lz.u0, eps); assertEquals(0.75f, lz.u1, eps)
        assertEquals(0.25f, lz.v0, eps); assertEquals(0.75f, lz.v1, eps)
    }

    @Test fun extremeCropIsClampedNotInverted() {
        val s = ViperSettings(); s.crop.left = 0.9f; s.crop.right = 0.9f
        val (l, _) = layout(s)
        assertTrue(l.u1 > l.u0)
        assertTrue(l.width > 0 && l.height > 0)
    }

    @Test fun zeroSizedScreenGivesNothing() {
        assertTrue(EyeLayout.compute(ViperSettings(), 0, 0, ppm, 1280, 720).isEmpty())
    }

    @Test fun defaultFormatPrefersFastAndModestSize() {
        val f = listOf(
            VideoFormat(1920, 1080, 30, "MJPEG", 7),
            VideoFormat(1280, 720, 60, "MJPEG", 7),
            VideoFormat(1280, 720, 30, "MJPEG", 7),
            VideoFormat(640, 480, 30, "YUYV", 5),
        )
        assertEquals(VideoFormat(1280, 720, 60, "MJPEG", 7), pickDefaultFormat(f))
        val slow = listOf(VideoFormat(1920, 1080, 30, "MJPEG", 7), VideoFormat(1280, 720, 30, "MJPEG", 7))
        assertEquals(1280, pickDefaultFormat(slow)!!.width)
        assertEquals(null, pickDefaultFormat(emptyList()))
    }

    @Test fun fillCoversEachHalfByTrimmingTheSides() {
        // The S7 case: a 1280×800 camera into a 1200×1080 half.
        val (l, r) = layout(ViperSettings(fill = true), 1280, 800)
        assertEquals(1200f, l.width, eps); assertEquals(1080f, l.height, eps)
        assertEquals(0f, l.top, eps); assertEquals(1200f, l.right, eps)
        assertEquals(1200f, r.left, eps); assertEquals(2400f, r.right, eps)
        // Keeps the full height, trims the sides evenly to the half's shape.
        assertEquals(0f, l.v0, eps); assertEquals(1f, l.v1, eps)
        val keep = (1200f / 1080f) / (1280f / 800f)
        assertEquals((1f - keep) / 2f, l.u0, 0.001f)
        assertEquals((1f + keep) / 2f, l.u1, 0.001f)
        // The picture is not stretched: texture window shape matches the rectangle shape.
        assertEquals(l.width / l.height, (l.u1 - l.u0) * 1280f / ((l.v1 - l.v0) * 800f), 0.001f)
    }

    @Test fun fillInSingleModeTrimsTopAndBottomForAWideScreen() {
        val r = layout(ViperSettings(mode = DisplayMode.SINGLE, fill = true), 1280, 800)[0]
        assertEquals(2400f, r.width, eps); assertEquals(1080f, r.height, eps)
        assertEquals(0f, r.u0, eps); assertEquals(1f, r.u1, eps)
        assertEquals(r.width / r.height, (r.u1 - r.u0) * 1280f / ((r.v1 - r.v0) * 800f), 0.001f)
    }

    @Test fun fillWorksTogetherWithUserCrop() {
        val s = ViperSettings(fill = true); s.crop.top = 0.1f
        val (l, _) = layout(s, 1280, 800)
        assertEquals(0.9f, l.v1, eps)   // the user's top crop still applies
        assertEquals(1080f, l.height, eps)
    }
}
