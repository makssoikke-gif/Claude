package com.example.roomscan.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.sqrt

/** Готовая модель. Цвета в формате 0xRRGGBB. Начало координат - точка старта скана, Y вверх. */
class Mesh(val positions: FloatArray, val colors: IntArray, val indices: IntArray) {
    val vertexCount get() = colors.size
    val triangleCount get() = indices.size / 3

    val normals: FloatArray by lazy {
        val n = FloatArray(positions.size)
        for (t in indices.indices step 3) {
            val a = indices[t] * 3
            val b = indices[t + 1] * 3
            val c = indices[t + 2] * 3
            val ux = positions[b] - positions[a]
            val uy = positions[b + 1] - positions[a + 1]
            val uz = positions[b + 2] - positions[a + 2]
            val vx = positions[c] - positions[a]
            val vy = positions[c + 1] - positions[a + 1]
            val vz = positions[c + 2] - positions[a + 2]
            val x = uy * vz - uz * vy
            val y = uz * vx - ux * vz
            val z = ux * vy - uy * vx
            for (i in intArrayOf(a, b, c)) {
                n[i] += x
                n[i + 1] += y
                n[i + 2] += z
            }
        }
        for (i in n.indices step 3) {
            val len = sqrt(n[i] * n[i] + n[i + 1] * n[i + 1] + n[i + 2] * n[i + 2])
            if (len > 0f) for (c in 0..2) n[i + c] /= len
        }
        n
    }

    /** Высота пола: самый низкий заметный слой поверхностей, смотрящих вверх. */
    val floorY: Float by lazy {
        val bins = HashMap<Int, Int>()
        var total = 0
        for (v in 0 until vertexCount) {
            if (normals[v * 3 + 1] < 0.8f) continue
            bins.merge(floor(positions[v * 3 + 1] / 0.05f).toInt(), 1, Int::plus)
            total++
        }
        val lowest = bins.filter { it.value > total / 20 }.keys.minOrNull()
        when {
            lowest != null -> (lowest + 0.5f) * 0.05f
            vertexCount > 0 -> (0 until vertexCount).minOf { positions[it * 3 + 1] }
            else -> 0f
        }
    }

    fun save(out: OutputStream) {
        val header = DataOutputStream(out)
        header.writeInt(MAGIC)
        header.writeInt(vertexCount)
        header.writeInt(indices.size)
        val body = ByteBuffer.allocate((positions.size + colors.size + indices.size) * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        positions.forEach { body.putFloat(it) }
        colors.forEach { body.putInt(it) }
        indices.forEach { body.putInt(it) }
        header.write(body.array())
        header.flush()
    }

    companion object {
        private const val MAGIC = 0x52534d31 // "RSM1"

        fun load(input: InputStream): Mesh {
            val header = DataInputStream(input)
            require(header.readInt() == MAGIC) { "Это не файл скана" }
            val vertices = header.readInt()
            val count = header.readInt()
            require(vertices in 0..20_000_000 && count in 0..120_000_000) { "Файл повреждён" }
            val bytes = ByteArray((vertices * 4 + count) * 4)
            header.readFully(bytes)
            val body = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val positions = FloatArray(vertices * 3) { body.float }
            val colors = IntArray(vertices) { body.int }
            val indices = IntArray(count) { body.int }
            return Mesh(positions, colors, indices)
        }
    }
}
