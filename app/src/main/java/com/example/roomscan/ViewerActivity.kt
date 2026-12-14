package com.example.roomscan

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.roomscan.core.Glb
import com.example.roomscan.core.Mesh
import com.example.roomscan.core.WalkMap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.concurrent.thread
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin

class ViewerActivity : Activity(), GLSurfaceView.Renderer {
    private lateinit var surface: GLSurfaceView
    private lateinit var hint: TextView
    private lateinit var modeButton: Button

    @Volatile private var mesh: Mesh? = null
    private var walkMap: WalkMap? = null

    @Volatile private var walking = false
    @Volatile private var colored = true

    // осмотр снаружи
    private var yaw = 0.6f
    private var pitch = 0.7f
    private var distance = 6f
    private val target = FloatArray(3)
    private var fitDistance = 6f

    // прогулка
    private var eyeX = 0f
    private var eyeZ = 0f
    private var heading = 0f
    private var tilt = 0f
    @Volatile private var moveForward = 0f
    @Volatile private var moveRight = 0f
    private var lastFrame = 0L

    private var movePointer = -1
    private var moveStartX = 0f
    private var moveStartY = 0f
    private var lookPointer = -1
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f
    private var lastMidX = 0f
    private var lastMidY = 0f

    private var program = 0
    private val buffers = IntArray(5)
    private var textures = IntArray(0)
    private var uploaded: Mesh? = null
    private var width = 1
    private var height = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 8, 24, 0)
            setRenderer(this@ViewerActivity)
            setOnTouchListener { _, event -> touch(event); true }
        }
        hint = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            text = "Загрузка модели…"
        }
        modeButton = button("Прогулка") { toggleMode() }
        val look = button("Цвет / форма") { colored = !colored }
        val export = button("Экспорт GLB") { pickExportFile() }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(20))
            addView(buttonRow(modeButton, look, export))
        }
        setContentView(FrameLayout(this).apply {
            addView(surface)
            addView(hint, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
        load()
    }

    private fun load() {
        val name = intent.getStringExtra(EXTRA_FILE) ?: return finish()
        thread {
            try {
                val loaded = File(filesDir, name).inputStream().buffered().use { Mesh.load(it) }
                loaded.normals
                val map = if (loaded.mini) null else WalkMap(loaded)
                val low = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
                val high = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
                for (i in loaded.positions.indices) {
                    val c = i % 3
                    low[c] = minOf(low[c], loaded.positions[i])
                    high[c] = maxOf(high[c], loaded.positions[i])
                }
                runOnUiThread {
                    for (c in 0..2) target[c] = (low[c] + high[c]) / 2
                    val size = hypot(hypot(high[0] - low[0], high[2] - low[2]), high[1] - low[1])
                    fitDistance = if (loaded.mini) max(0.25f, size * 1.8f) else max(2f, size * 1.6f)
                    if (loaded.mini) modeButton.visibility = View.GONE
                    distance = fitDistance
                    walkMap = map
                    mesh = loaded
                    updateHint()
                }
            } catch (e: Throwable) {
                runOnUiThread { hint.text = "Не удалось открыть скан: ${e.message}" }
            }
        }
    }

    private fun updateHint() {
        val m = mesh ?: return
        hint.text = if (walking) "Левая половина экрана - ходить, правая - смотреть"
        else "Треугольников: ${m.triangleCount}. Палец - вращать, два пальца - масштаб и сдвиг"
    }

    private fun toggleMode() {
        if (mesh == null) return
        walking = !walking
        modeButton.text = if (walking) "Осмотр" else "Прогулка"
        eyeX = 0f
        eyeZ = 0f
        tilt = 0f
        moveForward = 0f
        moveRight = 0f
        movePointer = -1
        lookPointer = -1
        updateHint()
    }

    private fun touch(e: MotionEvent) {
        if (walking) walkTouch(e) else orbitTouch(e)
    }

    private fun orbitTouch(e: MotionEvent) {
        if (e.pointerCount >= 2) {
            val span = hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1))
            val midX = (e.getX(0) + e.getX(1)) / 2
            val midY = (e.getY(0) + e.getY(1)) / 2
            if (e.actionMasked == MotionEvent.ACTION_MOVE && lastSpan > 0f && span > 0f) {
                distance = (distance * lastSpan / span).coerceIn(fitDistance * 0.12f, fitDistance * 3)
                val k = distance / height * 1.1f
                val dx = (midX - lastMidX) * k
                val dy = (midY - lastMidY) * k
                // сдвиг в плоскости экрана
                target[0] -= dx * cos(yaw) + dy * sin(yaw) * sin(pitch)
                target[1] += dy * cos(pitch)
                target[2] -= -dx * sin(yaw) + dy * cos(yaw) * sin(pitch)
            }
            // после двух пальцев оставшийся не должен дёргать камеру
            lastSpan = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) 0f else span
            lastMidX = midX
            lastMidY = midY
            lookPointer = -1
            return
        }
        lastSpan = 0f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> lookPointer = e.getPointerId(0)
            MotionEvent.ACTION_MOVE -> if (lookPointer == e.getPointerId(0)) {
                yaw -= (e.x - lastX) * 0.006f
                pitch = (pitch + (e.y - lastY) * 0.006f).coerceIn(-1.5f, 1.5f)
            }
        }
        lastX = e.x
        lastY = e.y
    }

    private fun walkTouch(e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                if (e.getX(i) < width / 2 && movePointer < 0) {
                    movePointer = e.getPointerId(i)
                    moveStartX = e.getX(i)
                    moveStartY = e.getY(i)
                } else if (lookPointer < 0) {
                    lookPointer = e.getPointerId(i)
                    lastX = e.getX(i)
                    lastY = e.getY(i)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val move = e.findPointerIndex(movePointer)
                if (move >= 0) {
                    val radius = dp(70).toFloat()
                    moveRight = ((e.getX(move) - moveStartX) / radius).coerceIn(-1f, 1f)
                    moveForward = ((moveStartY - e.getY(move)) / radius).coerceIn(-1f, 1f)
                }
                val look = e.findPointerIndex(lookPointer)
                if (look >= 0) {
                    heading -= (e.getX(look) - lastX) * 0.005f
                    tilt = (tilt - (e.getY(look) - lastY) * 0.005f).coerceIn(-1.4f, 1.4f)
                    lastX = e.getX(look)
                    lastY = e.getY(look)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val id = e.getPointerId(e.actionIndex)
                val all = e.actionMasked != MotionEvent.ACTION_POINTER_UP
                if (all || id == movePointer) {
                    movePointer = -1
                    moveForward = 0f
                    moveRight = 0f
                }
                if (all || id == lookPointer) lookPointer = -1
            }
        }
    }

    private fun pickExportFile() {
        if (mesh == null) return
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("model/gltf-binary")
            .putExtra(Intent.EXTRA_TITLE, Names.fileName(File(filesDir, intent.getStringExtra(EXTRA_FILE) ?: return)) + ".glb")
        startActivityForResult(intent, EXPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (requestCode != EXPORT || resultCode != RESULT_OK) return
        val name = intent.getStringExtra(EXTRA_FILE) ?: return
        val app = applicationContext
        thread {
            val message = try {
                // читаем с диска: после выбора файла модель в памяти могла ещё не загрузиться
                val model = mesh ?: File(app.filesDir, name).inputStream().buffered().use { Mesh.load(it) }
                val file = File(app.filesDir, name)
                val pages = List(model.pageCount) { Names.texture(file, it).readBytes() }
                app.contentResolver.openOutputStream(uri, "w")!!.buffered().use { Glb.write(model, it, pages) }
                "Сохранено. В Blender: File → Import → glTF 2.0"
            } catch (e: Throwable) {
                "Ошибка экспорта: ${e.message}"
            }
            runOnUiThread { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
        }
    }

    override fun onResume() {
        super.onResume()
        surface.onResume()
    }

    override fun onPause() {
        super.onPause()
        surface.onPause()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        uploaded = null
        program = Gl.program(
            """attribute vec3 position; attribute vec3 normal; attribute vec4 color;
               attribute vec2 uv; uniform mat4 mvp; uniform float colored; uniform mediump float textured;
               varying vec3 shade; varying vec2 at;
               void main() {
                 at = uv;
                 gl_Position = mvp * vec4(position, 1.0);
                 float light = abs(dot(normal, normalize(vec3(0.3, 0.9, 0.45))));
                 if (textured > 0.5) shade = vec3(1.0);
                 else shade = colored > 0.5 ? color.rgb * (0.85 + 0.15 * light) : vec3(0.25 + 0.65 * light);
               }""",
            """precision mediump float; varying vec3 shade; varying highp vec2 at;
               uniform sampler2D page; uniform float textured;
               void main() {
                 gl_FragColor = textured > 0.5 ? texture2D(page, at) : vec4(shade, 1.0);
               }""",
        )
        GLES30.glGenBuffers(5, buffers, 0)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        this.width = width
        this.height = height
        GLES30.glViewport(0, 0, width, height)
    }

    private fun upload(m: Mesh) {
        fun fill(target: Int, buffer: Int, size: Int, put: (ByteBuffer) -> Unit) {
            val data = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
            put(data)
            data.position(0)
            GLES30.glBindBuffer(target, buffer)
            GLES30.glBufferData(target, size, data, GLES30.GL_STATIC_DRAW)
        }
        fill(GLES30.GL_ARRAY_BUFFER, buffers[0], m.positions.size * 4) { it.asFloatBuffer().put(m.positions) }
        fill(GLES30.GL_ARRAY_BUFFER, buffers[1], m.normals.size * 4) { it.asFloatBuffer().put(m.normals) }
        fill(GLES30.GL_ARRAY_BUFFER, buffers[2], m.vertexCount * 4) { data ->
            for (c in m.colors) data.put((c shr 16).toByte()).put((c shr 8).toByte()).put(c.toByte()).put(-1)
        }
        fill(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[3], m.indices.size * 4) { it.asIntBuffer().put(m.indices) }
        fill(GLES30.GL_ARRAY_BUFFER, buffers[4], m.uvs.size * 4) { it.asFloatBuffer().put(m.uvs) }

        textures = IntArray(m.pageCount)
        GLES30.glGenTextures(textures.size, textures, 0)
        val file = File(filesDir, intent.getStringExtra(EXTRA_FILE)!!)
        for (page in textures.indices) {
            val bitmap = BitmapFactory.decodeFile(Names.texture(file, page).path)
            if (bitmap == null) {
                textures[page] = 0
                continue
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, textures[page])
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        uploaded = m
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(0.06f, 0.09f, 0.12f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val m = mesh ?: return
        if (uploaded !== m) upload(m)

        val now = System.nanoTime()
        val seconds = ((now - lastFrame) * 1e-9f).coerceIn(0f, 0.1f)
        lastFrame = now

        val projection = FloatArray(16)
        val view = FloatArray(16)
        val mvp = FloatArray(16)
        val aspect = width.toFloat() / height
        if (walking) {
            val fx = -sin(heading)
            val fz = -cos(heading)
            val step = 1.4f * seconds
            val dx = (fx * moveForward - fz * moveRight) * step
            val dz = (fz * moveForward + fx * moveRight) * step
            walkMap?.move(eyeX, eyeZ, dx, dz)?.let { eyeX = it.first; eyeZ = it.second }
            val eyeY = m.floorY + 1.55f
            Matrix.perspectiveM(projection, 0, 75f, aspect, 0.05f, 60f)
            Matrix.setLookAtM(
                view, 0, eyeX, eyeY, eyeZ,
                eyeX + fx * cos(tilt), eyeY + sin(tilt), eyeZ + fz * cos(tilt),
                0f, 1f, 0f,
            )
            GLES30.glDisable(GLES30.GL_CULL_FACE)
        } else {
            Matrix.perspectiveM(projection, 0, 45f, aspect, if (m.mini) 0.01f else 0.1f, 200f)
            Matrix.setLookAtM(
                view, 0,
                target[0] + distance * cos(pitch) * sin(yaw),
                target[1] + distance * sin(pitch),
                target[2] + distance * cos(pitch) * cos(yaw),
                target[0], target[1], target[2], 0f, 1f, 0f,
            )
            // стены, повёрнутые к нам спиной, не рисуем - комнату видно снаружи
            GLES30.glEnable(GLES30.GL_CULL_FACE)
        }
        Matrix.multiplyMM(mvp, 0, projection, 0, view, 0)

        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "mvp"), 1, false, mvp, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "colored"), if (colored) 1f else 0f)
        val names = arrayOf("position", "normal", "color", "uv")
        val sizes = intArrayOf(3, 3, 4, 2)
        val sources = intArrayOf(buffers[0], buffers[1], buffers[2], buffers[4])
        for (i in names.indices) {
            val location = GLES30.glGetAttribLocation(program, names[i])
            if (location < 0) continue
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, sources[i])
            GLES30.glEnableVertexAttribArray(location)
            if (i == 2) GLES30.glVertexAttribPointer(location, 4, GLES30.GL_UNSIGNED_BYTE, true, 0, 0)
            else GLES30.glVertexAttribPointer(location, sizes[i], GLES30.GL_FLOAT, false, 0, 0)
        }
        GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, buffers[3])
        val textured = GLES30.glGetUniformLocation(program, "textured")
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        for (group in m.groups) {
            val texture = if (group.page >= 0 && colored) textures.getOrElse(group.page) { 0 } else 0
            GLES30.glUniform1f(textured, if (texture != 0) 1f else 0f)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, group.count, GLES30.GL_UNSIGNED_INT, group.start * 4)
        }
    }

    companion object {
        const val EXTRA_FILE = "file"
        private const val EXPORT = 7
    }
}
