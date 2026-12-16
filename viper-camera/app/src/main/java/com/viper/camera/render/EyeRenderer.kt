package com.viper.camera.render

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import com.viper.camera.NightTint
import com.viper.camera.ViperSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Owns the single camera texture and draws it into both eyepieces.
 *
 * Pipeline: camera → (Camera2 HAL or libuvc/libjpeg-turbo) → Surface → SurfaceTexture
 * (one GL_TEXTURE_EXTERNAL_OES texture, no copy) → this renderer, which draws that same texture
 * twice in one pass, once per eye rectangle. Both eyes therefore always show the same frame:
 * they come from one updateTexImage() call and one buffer swap.
 *
 * Rendering is on demand: a frame arriving from the camera requests a redraw, so nothing is
 * drawn between camera frames, and when several frames have queued up only the newest is shown.
 */
class EyeRenderer(
    private val view: GLSurfaceView,
    private val listener: Listener,
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    interface Listener {
        /** A new camera texture exists (first start, or after the GL context was recreated). */
        fun onCameraTextureReady()
    }

    @Volatile private var surfaceTexture: SurfaceTexture? = null
    private var textureId = 0
    private var plain: Shaders.Program? = null
    private var sharp: Shaders.Program? = null
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }
    private val stMatrix = FloatArray(16)

    private val pending = AtomicInteger(0)
    private val lastFrameNanos = AtomicLong(0)
    private val framesLatched = AtomicLong(0)
    @Volatile var lastFrameAgeMs: Float = -1f
        private set

    @Volatile private var settings: ViperSettings = ViperSettings()
    @Volatile private var layoutDirty = true
    @Volatile var sourceActive = false
        set(v) { field = v; view.requestRender() }
    @Volatile private var srcW = 1280
    @Volatile private var srcH = 720
    @Volatile var pxPerMm = 16f

    private var screenW = 0
    private var screenH = 0
    @Volatile private var rects: List<EyeRect> = emptyList()

    // Frame-available callbacks get their own thread so a busy UI thread cannot delay redraws.
    private val frameThread = HandlerThread("viper-frames", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val frameHandler = Handler(frameThread.looper)

    /** Time of the newest camera frame (System.nanoTime), 0 if none since the texture was made. */
    val lastFrameTime: Long get() = lastFrameNanos.get()
    val frameCount: Long get() = framesLatched.get()

    fun setSettings(s: ViperSettings) {
        settings = s.deepCopy()
        layoutDirty = true
        view.requestRender()
    }

    /** Called from the capture thread: a producer Surface on the one camera texture. */
    fun acquireSurface(w: Int, h: Int): Surface? {
        val st = surfaceTexture ?: return null
        st.setDefaultBufferSize(w, h)
        srcW = w; srcH = h
        layoutDirty = true
        lastFrameNanos.set(0)
        return Surface(st)
    }

    /** Same texture and producer, new frame size (used when the format changes). */
    fun resizeSurface(w: Int, h: Int) {
        surfaceTexture?.setDefaultBufferSize(w, h)
        srcW = w; srcH = h
        layoutDirty = true
        lastFrameNanos.set(0)
    }

    fun releaseSurface(s: Surface) {
        try { s.release() } catch (_: Exception) {}
    }

    fun shutdown() {
        frameThread.quitSafely()
    }

    override fun onFrameAvailable(st: SurfaceTexture) {
        pending.incrementAndGet()
        view.requestRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // A new EGL context: everything GL-side has to be made again.
        surfaceTexture?.let { it.setOnFrameAvailableListener(null); it.release() }
        textureId = Shaders.createOesTexture()
        plain = Shaders.Program(Shaders.VERTEX, Shaders.FRAGMENT_PLAIN)
        sharp = Shaders.Program(Shaders.VERTEX, Shaders.FRAGMENT_SHARP)
        val st = SurfaceTexture(textureId)
        st.setOnFrameAvailableListener(this, frameHandler)
        pending.set(0)
        lastFrameNanos.set(0)
        surfaceTexture = st
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_DITHER)
        listener.onCameraTextureReady()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenW = width
        screenH = height
        layoutDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        // Latch every queued buffer so the newest one is on screen, not the oldest.
        var n = pending.getAndSet(0)
        if (n > 0) {
            while (n-- > 0) {
                try { st.updateTexImage() } catch (_: Exception) { break }
            }
            val now = System.nanoTime()
            lastFrameNanos.set(now)
            framesLatched.incrementAndGet()
            lastFrameAgeMs = frameAge(st.timestamp, now)
            st.getTransformMatrix(stMatrix)
        }

        if (layoutDirty) {
            layoutDirty = false
            rects = EyeLayout.compute(settings, screenW, screenH, pxPerMm, srcW, srcH)
        }

        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, screenW, screenH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // Show nothing rather than a frozen picture: a stale image in a night-vision headset
        // is worse than a black one.
        val last = lastFrameNanos.get()
        val fresh = last != 0L && System.nanoTime() - last < STALE_NANOS
        if (!sourceActive || !fresh) return

        val d = settings.digital
        val p = (if (d.sharpness > 0.001f) sharp else plain) ?: return
        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(p.uTex, 0)
        GLES20.glUniformMatrix4fv(p.uST, 1, false, stMatrix, 0)
        GLES20.glUniform1f(p.uBrightness, d.brightness)
        GLES20.glUniform1f(p.uContrast, d.contrast)
        GLES20.glUniform1f(p.uSaturation, d.saturation)
        GLES20.glUniform1f(p.uSharp, d.sharpness)
        GLES20.glUniform2f(p.uTexel, 1f / srcW, 1f / srcH)
        GLES20.glUniform3f(p.uTint, d.tint.r, d.tint.g, d.tint.b)
        GLES20.glUniform1f(p.uTintAmt, if (d.tint == NightTint.OFF) 0f else d.tintStrength.coerceIn(0f, 1f))
        GLES20.glUniform1f(p.uVignette, d.vignette.coerceIn(0f, 1f))
        GLES20.glEnableVertexAttribArray(p.aPos)
        GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, quad)

        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        val w = screenW.toFloat(); val h = screenH.toFloat()
        for (r in rects) {
            val cl = r.clipLeft.toInt(); val cr = r.clipRight.toInt()
            val ct = r.clipTop.toInt(); val cb = r.clipBottom.toInt()
            GLES20.glScissor(cl, screenH - cb, cr - cl, cb - ct)
            GLES20.glUniform4f(p.uRect,
                r.left / w * 2f - 1f, 1f - r.bottom / h * 2f,
                r.right / w * 2f - 1f, 1f - r.top / h * 2f)
            GLES20.glUniform4f(p.uSrc, r.u0, r.v0, r.u1, r.v1)
            GLES20.glUniform2f(p.uFlip, if (r.flipH) 1f else 0f, if (r.flipV) 1f else 0f)
            GLES20.glUniform1f(p.uEyeAspect, if (r.height > 0f) r.width / r.height else 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }
        GLES20.glDisableVertexAttribArray(p.aPos)
    }

    /** Current eye rectangles, for placing the on-screen status text. */
    fun currentRects(): List<EyeRect> = rects

    /**
     * How long the newest frame waited between being queued (UVC) or exposed (Camera2) and
     * being latched for display. Frame timestamps use either the monotonic or the boot clock
     * depending on the source, so take whichever gives a plausible age.
     */
    private fun frameAge(ts: Long, monoNow: Long): Float {
        if (ts <= 0) return -1f
        val a = (monoNow - ts) / 1e6f
        val b = (SystemClock.elapsedRealtimeNanos() - ts) / 1e6f
        return listOf(a, b).filter { it in 0f..1000f }.minOrNull() ?: -1f
    }

    companion object {
        private const val STALE_NANOS = 1_500_000_000L
    }
}
