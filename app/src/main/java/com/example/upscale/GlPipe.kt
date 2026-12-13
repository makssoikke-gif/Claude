package com.example.upscale

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

/**
 * Конвейер видео: кадры камеры → поворот, кроп и сдвиг (стабилизаторы) → экран и кодировщик.
 * Всё происходит в своём потоке.
 *
 * upWidth×upHeight: кадр «как держат телефон вертикально».
 */
class GlPipe(
    preview: Surface,
    private val previewWidth: Int,
    private val previewHeight: Int,
    private val upWidth: Int,
    private val upHeight: Int,
    onInput: (SurfaceTexture) -> Unit,
) {
    /** Крен в радианах, сдвиг в долях кадра и общий кроп. Меняются на лету. */
    class Warp(val roll: Float = 0f, val dx: Float = 0f, val dy: Float = 0f, val scale: Float = 1f)

    @Volatile var warp: () -> Warp = { Warp() }
    /** средняя яркость 0..1, раз в несколько кадров; null: не считать */
    @Volatile var meter: ((Float) -> Unit)? = null

    private val thread = HandlerThread("gl").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var screen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoder: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderWidth = 0
    private var encoderHeight = 0
    private var input: SurfaceTexture? = null
    private var texture = 0
    private var program = 0
    private var frame = 0
    private var pts = 0L
    private val matrix = FloatArray(16)
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    // маленький кадр для «нейрослопа»
    private var grabWidth = 0
    private var grabHeight = 0
    private var grabFps = 15
    private var grabStart = 0L
    private var grabbed = 0
    private var grab: ((Bitmap) -> Unit)? = null
    private var smallBuffer = 0
    private var smallTexture = 0
    private var meterBuffer = 0
    private var meterTexture = 0

    init {
        handler.post {
            try {
                setup(preview)
                input = SurfaceTexture(texture).also { st ->
                    st.setDefaultBufferSize(upHeight, upWidth)
                    st.setOnFrameAvailableListener({ render() }, handler)
                    onInput(st)
                }
            } catch (e: Exception) {
                android.util.Log.e("GlPipe", "setup", e)
            }
        }
    }

    private fun setup(preview: Surface) {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(display, version, 0, version, 1)
        val configs = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE), 0, configs, 0, 1, IntArray(1), 0)
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        screen = surface(preview)
        current(screen)

        fun shader(type: Int, code: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, code)
            GLES20.glCompileShader(it)
        }
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, """
            attribute vec2 pos;
            uniform mat4 st;
            uniform mat2 turn;
            uniform mat2 roll;
            uniform vec2 aspect;
            uniform vec2 shift;
            uniform float scale;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(pos, 0.0, 1.0);
                vec2 p = turn * (pos * 0.5);
                vec2 q = roll * (p * aspect) / scale;
                uv = (st * vec4(q / aspect + 0.5 + shift, 0.0, 1.0)).xy;
            }
        """))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            varying vec2 uv;
            void main() { gl_FragColor = texture2D(image, uv); }
        """))
        GLES20.glLinkProgram(program)

        val names = IntArray(1)
        GLES20.glGenTextures(1, names, 0)
        texture = names[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        for ((key, value) in listOf(GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE)) {
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, key, value)
        }
    }

    private fun surface(target: Surface) =
        EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)

    private fun current(s: EGLSurface) { EGL14.eglMakeCurrent(display, s, s, context) }

    /** turn: поворот выхода (матрица по столбцам), flip: для чтения пикселей сверху вниз. */
    private fun draw(width: Int, height: Int, turn: FloatArray, w: Warp) {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        fun uniform(name: String) = GLES20.glGetUniformLocation(program, name)
        GLES20.glUniformMatrix4fv(uniform("st"), 1, false, matrix, 0)
        GLES20.glUniformMatrix2fv(uniform("turn"), 1, false, turn, 0)
        val c = cos(w.roll)
        val s = sin(w.roll)
        // поворот на -roll, по столбцам
        GLES20.glUniformMatrix2fv(uniform("roll"), 1, false, floatArrayOf(c, -s, s, c), 0)
        GLES20.glUniform2f(uniform("aspect"), upWidth.toFloat(), upHeight.toFloat())
        GLES20.glUniform2f(uniform("shift"), w.dx, w.dy)
        GLES20.glUniform1f(uniform("scale"), w.scale)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        val pos = GLES20.glGetAttribLocation(program, "pos")
        GLES20.glEnableVertexAttribArray(pos)
        GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun render() {
        val st = input ?: return
        try {
            current(screen)
            st.updateTexImage()
            st.getTransformMatrix(matrix)
            val w = warp()
            draw(previewWidth, previewHeight, UPRIGHT, w)
            EGL14.eglSwapBuffers(display, screen)
            // часы те же, что у звука; шаг берём с камеры, чтобы кадры шли ровно
            val now = System.nanoTime()
            val stamped = st.timestamp + offset
            if (stamped > now + 100_000_000L || stamped < now - 200_000_000L || stamped <= pts) offset = now - st.timestamp
            pts = st.timestamp + offset
            if (encoder != EGL14.EGL_NO_SURFACE) {
                current(encoder)
                draw(encoderWidth, encoderHeight, SIDEWAYS, w)
                EGLExt.eglPresentationTimeANDROID(display, encoder, pts)
                EGL14.eglSwapBuffers(display, encoder)
                current(screen)
            }
            frame++
            meter?.let { if (frame % 6 == 0) it(measure(w)) }
            grab?.let { callback ->
                if (grabStart == 0L) grabStart = pts
                // берём кадр, когда подошло его время: ровно grabFps в секунду
                if ((pts - grabStart) * grabFps >= grabbed * 1_000_000_000L - 10_000_000L * grabFps) {
                    grabbed++
                    callback(read(grabWidth, grabHeight, w))
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("GlPipe", "render", e)
        }
    }

    private var offset = 0L

    private fun target(width: Int, height: Int): Pair<Int, Int> {
        val t = IntArray(1)
        val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return f[0] to t[0]
    }

    private fun pixels(buffer: Int, width: Int, height: Int, w: Warp): ByteBuffer {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffer)
        draw(width, height, FLIPPED, w)
        val out = ByteBuffer.allocateDirect(width * height * 4)
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, out)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        return out
    }

    private fun read(width: Int, height: Int, w: Warp): Bitmap {
        if (smallBuffer == 0) target(width, height).let { smallBuffer = it.first; smallTexture = it.second }
        val data = pixels(smallBuffer, width, height, w)
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(data) }
    }

    private fun measure(w: Warp): Float {
        if (meterBuffer == 0) target(32, 32).let { meterBuffer = it.first; meterTexture = it.second }
        val data = pixels(meterBuffer, 32, 32, w)
        var sum = 0L
        for (i in 0 until 1024) {
            sum += ((data.get(i * 4).toInt() and 255) * 3 + (data.get(i * 4 + 1).toInt() and 255) * 6 +
                (data.get(i * 4 + 2).toInt() and 255)) / 10
        }
        return sum / 1024f / 255f
    }

    /** Поверхность кодировщика: альбомная (upHeight×upWidth), поворот задаётся подсказкой в файле. */
    fun startEncoder(target: Surface, width: Int, height: Int) = handler.post {
        encoderWidth = width
        encoderHeight = height
        encoder = surface(target)
    }

    fun startGrab(width: Int, height: Int, fps: Int, callback: (Bitmap) -> Unit) = handler.post {
        grabWidth = width
        grabHeight = height
        grabFps = fps
        grabStart = 0
        grabbed = 0
        grab = callback
    }

    /** Останавливает запись; после возврата поверхности и колбэки больше не используются. */
    fun stopOutputs() = await {
        grab = null
        if (encoder != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(display, encoder)
            encoder = EGL14.EGL_NO_SURFACE
        }
    }

    private fun await(block: () -> Unit) {
        val done = java.util.concurrent.CountDownLatch(1)
        if (!handler.post { try { block() } finally { done.countDown() } }) return
        done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun release() {
        await {
            grab = null
            input?.setOnFrameAvailableListener(null)
            input?.release()
            input = null
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (encoder != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoder)
                if (screen != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, screen)
                EGL14.eglDestroyContext(display, context)
                EGL14.eglTerminate(display)
            }
        }
        thread.quitSafely()
    }

    private companion object {
        // матрицы 2×2 по столбцам
        val UPRIGHT = floatArrayOf(1f, 0f, 0f, 1f)
        /** точка альбомного кадра e → точка вертикального (e.y, -e.x) */
        val SIDEWAYS = floatArrayOf(0f, -1f, 1f, 0f)
        /** glReadPixels отдаёт строки снизу вверх: рисуем перевёрнуто */
        val FLIPPED = floatArrayOf(1f, 0f, 0f, -1f)
    }
}
