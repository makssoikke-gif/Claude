package com.example.roomscan.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.sqrt

/** Кусок сетки с одной страницей текстуры; page = -1 - без текстуры, цвет берётся из вершин. */
class Group(val page: Int, val start: Int, val count: Int)

/** Готовая модель. Цвета в формате 0xRRGGBB, Y вверх. */
class Mesh(
    val positions: FloatArray,
    val colors: IntArray,
    val indices: IntArray,
    normals: FloatArray? = null,
    val uvs: FloatArray = FloatArray(colors.size * 2),
    val groups: List<Group> = listOf(Group(-1, 0, indices.size)),
    val mini: Boolean = false,
) {
    val vertexCount get() = colors.size
    val triangleCount get() = indices.size / 3
    val pageCount get() = groups.maxOfOrNull { it.page + 1 } ?: 0

    val normals: FloatArray by lazy { normals ?: computeNormals() }

    private fun computeNormals(): FloatArray {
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
        return n
    }

    /** Высота пола (или стола): самый низкий заметный слой поверхностей, смотрящих вверх. */
    val floorY: Float by lazy {
        val step = if (mini) 0.006f else 0.05f
        val bins = HashMap<Int, Int>()
        var total = 0
        for (v in 0 until vertexCount) {
            if (this.normals[v * 3 + 1] < 0.8f) continue
            bins.merge(floor(positions[v * 3 + 1] / step).toInt(), 1, Int::plus)
            total++
        }
        val lowest = bins.filter { it.value > total / 20 }.keys.minOrNull()
        when {
            lowest != null -> (lowest + 0.5f) * step
            vertexCount > 0 -> (0 until vertexCount).minOf { positions[it * 3 + 1] }
            else -> 0f
        }
    }

    /** Убирает всё, что не выше плоскости стола: остаётся сам предмет. */
    fun withoutBelow(height: Float): Mesh {
        val remap = IntArray(vertexCount) { -1 }
        val kept = ArrayList<Int>()
        val out = ArrayList<Int>()
        for (t in indices.indices step 3) {
            if ((0..2).all { positions[indices[t + it] * 3 + 1] <= height }) continue
            for (i in 0..2) {
                val v = indices[t + i]
                if (remap[v] < 0) {
                    remap[v] = kept.size
                    kept.add(v)
                }
                out.add(remap[v])
            }
        }
        return Mesh(
            FloatArray(kept.size * 3) { positions[kept[it / 3] * 3 + it % 3] },
            IntArray(kept.size) { colors[kept[it]] },
            out.toIntArray(),
            mini = mini,
        )
    }

    fun save(out: OutputStream) {
        val header = DataOutputStream(out)
        header.writeInt(MAGIC)
        header.writeInt(vertexCount)
        header.writeInt(indices.size)
        header.writeInt(groups.size)
        header.writeBoolean(mini)
        for (g in groups) {
            header.writeInt(g.page)
            header.writeInt(g.start)
            header.writeInt(g.count)
        }
        val body = ByteBuffer.allocate((vertexCount * 9 + indices.size) * 4).order(ByteOrder.LITTLE_ENDIAN)
        positions.forEach { body.putFloat(it) }
        normals.forEach { body.putFloat(it) }
        uvs.forEach { body.putFloat(it) }
        colors.forEach { body.putInt(it) }
        indices.forEach { body.putInt(it) }
        header.write(body.array())
        header.flush()
    }

    companion object {
        private const val OLD = 0x52534d31 // "RSM1": без текстур
        private const val MAGIC = 0x52534d32 // "RSM2"

        fun load(input: InputStream): Mesh {
            val header = DataInputStream(input)
            val magic = header.readInt()
            require(magic == MAGIC || magic == OLD) { "Это не файл скана" }
            val vertices = header.readInt()
            val count = header.readInt()
            require(vertices in 0..20_000_000 && count in 0..120_000_000) { "Файл повреждён" }
            var mini = false
            var groups = listOf(Group(-1, 0, count))
            if (magic == MAGIC) {
                val size = header.readInt()
                require(size in 0..64) { "Файл повреждён" }
                mini = header.readBoolean()
                groups = List(size) { Group(header.readInt(), header.readInt(), header.readInt()) }
            }
            val floats = if (magic == MAGIC) 9 else 4
            val bytes = ByteArray((vertices * floats + count) * 4)
            header.readFully(bytes)
            val body = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val positions = FloatArray(vertices * 3) { body.float }
            val normals = if (magic == MAGIC) FloatArray(vertices * 3) { body.float } else null
            val uvs = if (magic == MAGIC) FloatArray(vertices * 2) { body.float } else FloatArray(vertices * 2)
            val colors = IntArray(vertices) { body.int }
            val indices = IntArray(count) { body.int }
            return Mesh(positions, colors, indices, normals, uvs, groups, mini)
        }
    }
}
