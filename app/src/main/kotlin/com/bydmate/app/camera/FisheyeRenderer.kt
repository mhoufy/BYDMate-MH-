package com.bydmate.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * Where a virtual flat camera looks inside the fisheye picture, in degrees.
 * [yawDeg] turns along the car (minus = left of the picture), [pitchDeg] up (plus) or down,
 * [rollDeg] straightens a tilted horizon, [viewDeg] is the flat view's horizontal width and
 * [lensDeg] how wide the fisheye lens is across the full picture width (its "strength").
 */
data class FisheyeView(
    val yawDeg: Float,
    val pitchDeg: Float,
    val rollDeg: Float,
    val viewDeg: Float,
    val lensDeg: Float,
    /** Flip the finished picture left-right, like a mirror. */
    val mirrorImage: Boolean = false,
)

/**
 * Turns the side camera's fisheye picture into a flat (rectilinear) view on the GPU.
 *
 * The camera writes into [inputSurface]; every frame is re-projected through a virtual pinhole
 * camera aimed by [view] and drawn into [output], the TextureView's own SurfaceTexture, so the
 * window code (frame counting, luma checks, show/hide) keeps working unchanged.
 * [view] is read on every frame, so moving a slider changes a showing picture right away.
 */
internal class FisheyeRenderer(
    private val output: SurfaceTexture,
    private val mirror: Boolean,
    private val view: () -> FisheyeView,
) : SurfaceTexture.OnFrameAvailableListener {

    private val thread = HandlerThread("bs-fisheye").apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var oesTexture = 0
    private var input: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    @Volatile private var released = false

    /** What the camera writes into. */
    val inputSurface: Surface

    init {
        var error: Throwable? = null
        var surface: Surface? = null
        val done = CountDownLatch(1)
        handler.post {
            try {
                setUp()
                surface = Surface(input!!)
            } catch (t: Throwable) {
                error = t
            } finally {
                done.countDown()
            }
        }
        if (!done.await(INIT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
            release()
            throw IllegalStateException("fisheye renderer init timed out")
        }
        error?.let {
            release()
            throw it
        }
        inputSurface = surface!!
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) {
            "no EGL config"
        }
        val config = configs[0]!!
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(display, config, output, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }

        program = buildProgram()
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTexture = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        input = SurfaceTexture(oesTexture).apply {
            setDefaultBufferSize(BlindSpotCrop.SOURCE_WIDTH.toInt(), BlindSpotCrop.SOURCE_HEIGHT.toInt())
            setOnFrameAvailableListener(this@FisheyeRenderer, handler)
        }
    }

    override fun onFrameAvailable(texture: SurfaceTexture) {
        if (released) return
        try {
            texture.updateTexImage()
            texture.getTransformMatrix(texMatrix)
            draw()
        } catch (t: Throwable) {
            Log.w(TAG, "fisheye frame failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun draw() {
        val size = IntArray(2)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, size, 0)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, size, 1)
        val w = size[0]
        val h = size[1]
        if (w <= 0 || h <= 0) return
        GLES20.glViewport(0, 0, w, h)

        val v = view()
        val sign = if (mirror) -1f else 1f
        val halfX = tan(Math.toRadians(v.viewDeg.coerceIn(MIN_VIEW_DEG, MAX_VIEW_DEG) / 2.0)).toFloat()
        val halfY = halfX * h / w
        val lensHalfRad = Math.toRadians(v.lensDeg.coerceIn(MIN_LENS_DEG, MAX_LENS_DEG) / 2.0).toFloat()
        val pxPerRad = (BlindSpotCrop.SOURCE_WIDTH / 2f) / lensHalfRad

        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "uTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glUniformMatrix3fv(
            GLES20.glGetUniformLocation(program, "uRot"), 1, false,
            rotation(sign * v.yawDeg, v.pitchDeg, sign * v.rollDeg), 0,
        )
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uHalf"), halfX, halfY)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uPxPerRad"), pxPerRad)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uFlip"), if (v.mirrorImage) -1f else 1f)
        GLES20.glUniform2f(
            GLES20.glGetUniformLocation(program, "uSrc"),
            BlindSpotCrop.SOURCE_WIDTH, BlindSpotCrop.SOURCE_HEIGHT,
        )
        val pos = GLES20.glGetAttribLocation(program, "aPos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(pos)
        EGL14.eglSwapBuffers(display, eglSurface)
    }

    /** Frees the GL objects and the thread; safe to call more than once and from any thread. */
    fun release() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        val posted = handler.post {
            runCatching { input?.setOnFrameAvailableListener(null) }
            runCatching { input?.release() }
            input = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(display)
            }
            display = EGL14.EGL_NO_DISPLAY
            context = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
            done.countDown()
        }
        if (posted) done.await(INIT_TIMEOUT_SEC, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private fun buildProgram(): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: ${GLES20.glGetShaderInfoLog(shader)}" }
            return shader
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, compile(GLES20.GL_VERTEX_SHADER, VERTEX))
        GLES20.glAttachShader(prog, compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES20.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: ${GLES20.glGetProgramInfoLog(prog)}" }
        return prog
    }

    companion object {
        private const val TAG = "FisheyeRenderer"
        private const val INIT_TIMEOUT_SEC = 2L
        const val MIN_VIEW_DEG = 30f
        const val MAX_VIEW_DEG = 150f
        const val MIN_LENS_DEG = 120f
        const val MAX_LENS_DEG = 260f

        /**
         * Yaw (about the picture's vertical axis, plus = right), then pitch (plus = up), then
         * roll, as a column-major 3×3 for GLSL: view direction -> fisheye camera direction.
         */
        internal fun rotation(yawDeg: Float, pitchDeg: Float, rollDeg: Float): FloatArray {
            val y = Math.toRadians(yawDeg.toDouble())
            val p = Math.toRadians(pitchDeg.toDouble())
            val r = Math.toRadians(rollDeg.toDouble())
            // Row-major R = Ry(yaw) * Rx(pitch) * Rz(roll); image y points down, so "up" is -y.
            val ry = arrayOf(
                doubleArrayOf(cos(y), 0.0, sin(y)),
                doubleArrayOf(0.0, 1.0, 0.0),
                doubleArrayOf(-sin(y), 0.0, cos(y)),
            )
            val rx = arrayOf(
                doubleArrayOf(1.0, 0.0, 0.0),
                doubleArrayOf(0.0, cos(p), -sin(p)),
                doubleArrayOf(0.0, sin(p), cos(p)),
            )
            val rz = arrayOf(
                doubleArrayOf(cos(r), -sin(r), 0.0),
                doubleArrayOf(sin(r), cos(r), 0.0),
                doubleArrayOf(0.0, 0.0, 1.0),
            )
            val m = mul(mul(ry, rx), rz)
            return FloatArray(9) { i -> m[i % 3][i / 3].toFloat() } // column-major
        }

        private fun mul(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> =
            Array(3) { i -> DoubleArray(3) { j -> (0 until 3).sumOf { k -> a[i][k] * b[k][j] } } }

        private const val VERTEX = """
attribute vec2 aPos;
varying vec2 vPos;
void main() {
    vPos = aPos;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        // Equidistant fisheye: a ray at angle theta from the lens axis lands theta * pxPerRad
        // from the picture centre. Rays that fall outside the picture are drawn black.
        private const val FRAGMENT = """
#extension GL_OES_EGL_image_external : require
precision highp float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform mat3 uRot;
uniform vec2 uHalf;
uniform float uPxPerRad;
uniform float uFlip;
uniform vec2 uSrc;
varying vec2 vPos;
void main() {
    vec3 d = normalize(uRot * vec3(uFlip * vPos.x * uHalf.x, -vPos.y * uHalf.y, 1.0));
    float theta = acos(clamp(d.z, -1.0, 1.0));
    float rxy = length(d.xy);
    vec2 dir = rxy > 0.000001 ? d.xy / rxy : vec2(0.0, 0.0);
    vec2 px = uSrc * 0.5 + dir * theta * uPxPerRad;
    if (px.x < 0.0 || px.y < 0.0 || px.x > uSrc.x || px.y > uSrc.y) {
        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    vec2 st = vec2(px.x / uSrc.x, 1.0 - px.y / uSrc.y);
    gl_FragColor = texture2D(uTex, (uTexMatrix * vec4(st, 0.0, 1.0)).xy);
}
"""
    }
}
