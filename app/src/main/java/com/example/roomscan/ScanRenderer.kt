package com.example.roomscan

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame

/** Картинка камеры и поверх неё точки уже отсканированных поверхностей. */
class ScanRenderer {
    var cameraTexture = 0
        private set
    private var backgroundProgram = 0
    private var pointProgram = 0
    private val quad = Gl.floats(8).apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0) }
    private val uv = Gl.floats(8)
    private var uvReady = false

    private class Cloud(val buffer: Int, var source: FloatArray, var count: Int)

    private val clouds = HashMap<Long, Cloud>()
    private val surfaces = HashMap<Long, Cloud>()
    private var meshProgram = 0
    private var lineProgram = 0

    fun create() {
        clouds.clear()
        surfaces.clear()
        uvReady = false
        val id = IntArray(1)
        GLES30.glGenTextures(1, id, 0)
        cameraTexture = id[0]
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(target, cameraTexture)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        backgroundProgram = Gl.program(
            "attribute vec2 pos; attribute vec2 tex; varying vec2 v; void main() { v = tex; gl_Position = vec4(pos, 0.0, 1.0); }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v; " +
                "uniform samplerExternalOES image; void main() { gl_FragColor = texture2D(image, v); }",
        )
        pointProgram = Gl.program(
            """attribute vec4 point; uniform mat4 mvp; uniform float scale; varying vec4 color;
               void main() {
                 gl_Position = mvp * vec4(point.xyz, 1.0);
                 gl_PointSize = clamp(scale / gl_Position.w, 3.0, 14.0);
                 // красный - мало данных, жёлтый - средне, зелёный - достаточно
                 color = vec4(clamp(2.0 - point.w / 2.5, 0.0, 1.0), clamp(point.w / 2.5, 0.2, 1.0), 0.25, 0.8);
               }""",
            """precision mediump float; varying vec4 color;
               void main() {
                 if (length(gl_PointCoord - 0.5) > 0.5) discard;
                 gl_FragColor = color;
               }""",
        )
        createExtra()
    }

    private fun createExtra() {
        meshProgram = Gl.program(
            """attribute vec3 position; attribute vec3 normal; attribute float weight; uniform mat4 mvp; varying vec4 color;
               void main() {
                 gl_Position = mvp * vec4(position, 1.0);
                 float light = 0.4 + 0.6 * abs(dot(normal, normalize(vec3(0.3, 0.9, 0.45))));
                 vec3 base = vec3(clamp(2.0 - weight / 2.5, 0.2, 1.0), clamp(weight / 2.5, 0.3, 1.0), 0.35);
                 color = vec4(base * light, 0.75);
               }""",
            "precision mediump float; varying vec4 color; void main() { gl_FragColor = color; }",
        )
        lineProgram = Gl.program(
            "attribute vec3 position; uniform mat4 mvp; void main() { gl_Position = mvp * vec4(position, 1.0); }",
            "precision mediump float; void main() { gl_FragColor = vec4(0.3, 0.8, 1.0, 1.0); }",
        )
    }

    fun matrix(view: FloatArray, projection: FloatArray, anchor: FloatArray): FloatArray {
        val viewProjection = FloatArray(16)
        val mvp = FloatArray(16)
        Matrix.multiplyMM(viewProjection, 0, projection, 0, view, 0)
        Matrix.multiplyMM(mvp, 0, viewProjection, 0, anchor, 0)
        return mvp
    }

    private fun upload(map: Map<Long, FloatArray>, cache: HashMap<Long, Cloud>, stride: Int) {
        for ((key, data) in map) {
            val cloud = cache[key]
            if (cloud != null && cloud.source === data) continue
            val buffer = cloud?.buffer ?: IntArray(1).also { GLES30.glGenBuffers(1, it, 0) }[0]
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer)
            val values = Gl.floats(data.size).apply { put(data).position(0) }
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, values, GLES30.GL_DYNAMIC_DRAW)
            cache[key] = Cloud(buffer, data, data.size / stride)
        }
    }

    /** Голый меш поверх камеры: дырки видно сразу. */
    fun drawMesh(meshes: Map<Long, FloatArray>, mvp: FloatArray) {
        upload(meshes, surfaces, 7)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glUseProgram(meshProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(meshProgram, "mvp"), 1, false, mvp, 0)
        val attributes = arrayOf("position", "normal", "weight").map { GLES30.glGetAttribLocation(meshProgram, it) }
        attributes.forEach { GLES30.glEnableVertexAttribArray(it) }
        // сначала только глубина, чтобы полупрозрачные слои не накладывались друг на друга
        for (pass in 0..1) {
            GLES30.glColorMask(pass == 1, pass == 1, pass == 1, pass == 1)
            GLES30.glDepthFunc(if (pass == 0) GLES30.GL_LESS else GLES30.GL_LEQUAL)
            if (pass == 1) {
                GLES30.glEnable(GLES30.GL_BLEND)
                GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
            }
            for (surface in surfaces.values) {
                if (surface.count == 0) continue
                GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, surface.buffer)
                GLES30.glVertexAttribPointer(attributes[0], 3, GLES30.GL_FLOAT, false, 28, 0)
                GLES30.glVertexAttribPointer(attributes[1], 3, GLES30.GL_FLOAT, false, 28, 12)
                GLES30.glVertexAttribPointer(attributes[2], 1, GLES30.GL_FLOAT, false, 28, 24)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, surface.count)
            }
        }
        GLES30.glDepthFunc(GLES30.GL_LESS)
        attributes.forEach { GLES30.glDisableVertexAttribArray(it) }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** Границы куба мини-скана. */
    fun drawBox(box: FloatArray, mvp: FloatArray) {
        val corners = Array(8) { c -> FloatArray(3) { box[it] + if (c shr it and 1 == 1) box[3] else -box[3] } }
        val lines = Gl.floats(12 * 2 * 3)
        for (c in 0 until 8) for (axis in 0..2) {
            if (c shr axis and 1 == 1) continue
            lines.put(corners[c])
            lines.put(corners[c or (1 shl axis)])
        }
        lines.position(0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glUseProgram(lineProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(lineProgram, "mvp"), 1, false, mvp, 0)
        val position = GLES30.glGetAttribLocation(lineProgram, "position")
        GLES30.glEnableVertexAttribArray(position)
        GLES30.glVertexAttribPointer(position, 3, GLES30.GL_FLOAT, false, 0, lines)
        GLES30.glLineWidth(4f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, 24)
        GLES30.glDisableVertexAttribArray(position)
    }

    fun drawCamera(frame: Frame) {
        if (frame.hasDisplayGeometryChanged() || !uvReady) {
            quad.position(0)
            uv.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                Coordinates2d.TEXTURE_NORMALIZED, uv,
            )
            uvReady = true
        }
        if (frame.timestamp == 0L) return
        quad.position(0)
        uv.position(0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glUseProgram(backgroundProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexture)
        val pos = GLES30.glGetAttribLocation(backgroundProgram, "pos")
        val tex = GLES30.glGetAttribLocation(backgroundProgram, "tex")
        GLES30.glEnableVertexAttribArray(pos)
        GLES30.glVertexAttribPointer(pos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glEnableVertexAttribArray(tex)
        GLES30.glVertexAttribPointer(tex, 2, GLES30.GL_FLOAT, false, 0, uv)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(pos)
        GLES30.glDisableVertexAttribArray(tex)
    }

    fun drawPoints(points: Map<Long, FloatArray>, mvp: FloatArray, height: Int) {
        upload(points, clouds, 4)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(pointProgram)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(pointProgram, "mvp"), 1, false, mvp, 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pointProgram, "scale"), height * 0.006f)
        val point = GLES30.glGetAttribLocation(pointProgram, "point")
        GLES30.glEnableVertexAttribArray(point)
        for (cloud in clouds.values) {
            if (cloud.count == 0) continue
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, cloud.buffer)
            GLES30.glVertexAttribPointer(point, 4, GLES30.GL_FLOAT, false, 0, 0)
            GLES30.glDrawArrays(GLES30.GL_POINTS, 0, cloud.count)
        }
        GLES30.glDisableVertexAttribArray(point)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }
}
