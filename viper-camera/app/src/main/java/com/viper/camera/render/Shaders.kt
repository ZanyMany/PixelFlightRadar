package com.viper.camera.render

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log

/**
 * One quad shader for both eyes. The vertex stage places the unit quad in the eye's rectangle
 * and maps it to the cropped, zoomed and flipped part of the camera texture; the fragment stage
 * applies the app's digital adjustments. Sharpening is compiled as a separate program, so the
 * four extra texture reads only happen when sharpening is turned on.
 */
internal object Shaders {

    const val VERTEX = """
attribute vec2 aPos;          // unit quad, (0,0) = bottom-left
uniform vec4 uRect;           // eye rectangle in clip space: x0, y0 (bottom), x1, y1 (top)
uniform vec4 uSrc;            // texture window: u0, v0, u1, v1
uniform vec2 uFlip;           // 1.0 to mirror that axis
uniform mat4 uST;             // SurfaceTexture transform
varying vec2 vUv;
varying vec2 vLocal;          // position inside the eye rectangle, 0..1
void main() {
    vLocal = aPos;
    gl_Position = vec4(mix(uRect.xy, uRect.zw, aPos), 0.0, 1.0);
    vec2 d = mix(aPos, vec2(1.0) - aPos, uFlip);
    vec2 s = mix(uSrc.xy, uSrc.zw, d);
    vUv = (uST * vec4(s, 0.0, 1.0)).xy;
}
"""

    private const val FRAGMENT_HEAD = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform float uBrightness;
uniform float uContrast;
uniform float uSaturation;
uniform float uSharp;
uniform vec2 uTexel;
uniform vec3 uTint;           // phosphor colour
uniform float uTintAmt;       // 0 = camera colours, 1 = fully tinted
uniform float uVignette;      // 0 = off, 1 = round tube view
uniform float uEyeAspect;     // eye rectangle width / height
varying vec2 vUv;
varying vec2 vLocal;
void main() {
    vec3 c = texture2D(uTex, vUv).rgb;
"""

    private const val FRAGMENT_SHARPEN = """
    vec3 n = texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb
           + texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb
           + texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb
           + texture2D(uTex, vUv - vec2(0.0, uTexel.y)).rgb;
    c += (c - n * 0.25) * uSharp;
"""

    private const val FRAGMENT_TAIL = """
    c = (c - 0.5) * uContrast + 0.5 + uBrightness;
    float l = dot(c, vec3(0.299, 0.587, 0.114));
    c = mix(vec3(l), c, uSaturation);
    c = clamp(c, 0.0, 1.0);
    float lum = dot(c, vec3(0.299, 0.587, 0.114));
    c = mix(c, uTint * lum, uTintAmt);
    // Round eyepiece: distance from the centre relative to the largest circle that fits.
    vec2 p = (vLocal - 0.5) * vec2(uEyeAspect, 1.0);
    float r = length(p) / (0.5 * min(uEyeAspect, 1.0));
    c *= 1.0 - uVignette * smoothstep(0.7, 1.0, r);
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""

    val FRAGMENT_PLAIN = FRAGMENT_HEAD + FRAGMENT_TAIL
    val FRAGMENT_SHARP = FRAGMENT_HEAD + FRAGMENT_SHARPEN + FRAGMENT_TAIL

    class Program(vs: String, fs: String) {
        val id: Int = link(vs, fs)
        val aPos = GLES20.glGetAttribLocation(id, "aPos")
        val uRect = GLES20.glGetUniformLocation(id, "uRect")
        val uSrc = GLES20.glGetUniformLocation(id, "uSrc")
        val uFlip = GLES20.glGetUniformLocation(id, "uFlip")
        val uST = GLES20.glGetUniformLocation(id, "uST")
        val uTex = GLES20.glGetUniformLocation(id, "uTex")
        val uBrightness = GLES20.glGetUniformLocation(id, "uBrightness")
        val uContrast = GLES20.glGetUniformLocation(id, "uContrast")
        val uSaturation = GLES20.glGetUniformLocation(id, "uSaturation")
        val uSharp = GLES20.glGetUniformLocation(id, "uSharp")
        val uTexel = GLES20.glGetUniformLocation(id, "uTexel")
        val uTint = GLES20.glGetUniformLocation(id, "uTint")
        val uTintAmt = GLES20.glGetUniformLocation(id, "uTintAmt")
        val uVignette = GLES20.glGetUniformLocation(id, "uVignette")
        val uEyeAspect = GLES20.glGetUniformLocation(id, "uEyeAspect")
    }

    fun createOesTexture(): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun link(vs: String, fs: String): Int {
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("GL link failed: $log")
        }
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            Log.e("ViperGL", "shader compile failed: $log")
            GLES20.glDeleteShader(s)
            throw IllegalStateException("GL compile failed: $log")
        }
        return s
    }
}
