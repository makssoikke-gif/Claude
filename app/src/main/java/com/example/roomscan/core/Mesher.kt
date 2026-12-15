package com.example.roomscan.core

/** Сборка треугольной сетки из объёма методом surface nets. */
object Mesher {
    private class FloatList {
        var data = FloatArray(4096)
        var size = 0
        fun add(v: Float) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
    }

    private class IntList {
        var data = IntArray(4096)
        var size = 0
        fun add(v: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = v
        }
    }

    fun build(volume: Volume, minWeight: Float = 0.7f, minPieceTriangles: Int = 400, smoothing: Int = 8,
        snapTolerance: Float = 0f, fillPerimeter: Float = 0f): Mesh {
        val positions = FloatList()
        val colors = IntList()
        val indices = IntList()
        val vertexOfCell = HashMap<Long, Int>()

        fun vertex(x: Int, y: Int, z: Int): Int = vertexOfCell.getOrPut(Volume.key(x, y, z)) {
            val p = cellVertex(volume, x, y, z, minWeight)
            positions.add(p[0])
            positions.add(p[1])
            positions.add(p[2])
            colors.add(p[3].toInt())
            positions.size / 3 - 1
        }

        for (block in volume.blocks.values) quads(volume, block, minWeight) { cells ->
            val a = vertex(cells[0], cells[1], cells[2])
            val b = vertex(cells[3], cells[4], cells[5])
            val c = vertex(cells[6], cells[7], cells[8])
            val d = vertex(cells[9], cells[10], cells[11])
            for (i in intArrayOf(a, b, c, a, c, d)) indices.add(i)
        }
        val smooth = positions.data.copyOf(positions.size)
        smooth(smooth, indices.data, indices.size, smoothing)
        var result = removeSmallPieces(
            smooth,
            colors.data.copyOf(colors.size),
            indices.data.copyOf(indices.size),
            minPieceTriangles,
        )
        if (snapTolerance > 0f) result = MeshRepair.snapPlanes(result, snapTolerance)
        if (fillPerimeter > 0f) result = MeshRepair.fillHoles(result, fillPerimeter)
        return result
    }

    /** Вершина ячейки: среднее пересечений поверхности с рёбрами. Возвращает x, y, z, цвет. */
    private fun cellVertex(volume: Volume, x: Int, y: Int, z: Int, minWeight: Float): FloatArray {
        val value = FloatArray(8)
        val valid = BooleanArray(8)
        var r = 0f
        var g = 0f
        var b = 0f
        var colored = 0
        for (c in 0 until 8) {
            val px = x + (c and 1)
            val py = y + (c shr 1 and 1)
            val pz = z + (c shr 2 and 1)
            val block = volume.blockAt(px, py, pz) ?: continue
            val i = volume.localIndex(px, py, pz)
            if (block.weight[i] < minWeight) continue
            valid[c] = true
            value[c] = block.tsdf[i]
            if (block.colorWeight[i] > 0f) {
                r += block.rgb[i * 3]
                g += block.rgb[i * 3 + 1]
                b += block.rgb[i * 3 + 2]
                colored++
            }
        }
        var sx = 0f
        var sy = 0f
        var sz = 0f
        var n = 0
        // 12 рёбер ячейки: пары углов, отличающиеся одним битом
        for (c in 0 until 8) for (bit in 0..2) {
            val mask = 1 shl bit
            if (c and mask != 0) continue
            val d = c or mask
            if (!valid[c] || !valid[d] || (value[c] < 0f) == (value[d] < 0f)) continue
            val t = value[c] / (value[c] - value[d])
            sx += (c and 1) + if (bit == 0) t else 0f
            sy += (c shr 1 and 1) + if (bit == 1) t else 0f
            sz += (c shr 2 and 1) + if (bit == 2) t else 0f
            n++
        }
        val color = if (colored == 0) 0x808080
        else ((r / colored).toInt() shl 16) or ((g / colored).toInt() shl 8) or (b / colored).toInt()
        return floatArrayOf((x + sx / n) * volume.voxel, (y + sy / n) * volume.voxel, (z + sz / n) * volume.voxel, color.toFloat())
    }

    // порядок ячеек вокруг ребра: против часовой стрелки, если смотреть вдоль оси
    private val around = arrayOf(intArrayOf(-1, -1), intArrayOf(0, -1), intArrayOf(0, 0), intArrayOf(-1, 0))

    /** Для каждого ребра блока, пересекающего поверхность, отдаёт четыре ячейки четырёхугольника. */
    private inline fun quads(volume: Volume, block: Block, minWeight: Float, emit: (IntArray) -> Unit) {
        val cells = IntArray(12)
        var index = 0
        for (k in 0 until 8) for (j in 0 until 8) for (h in 0 until 8) {
            val i = index++
            if (block.weight[i] < minWeight) continue
            val a = block.tsdf[i]
            val x = block.bx * 8 + h
            val y = block.by * 8 + j
            val z = block.bz * 8 + k
            for (axis in 0..2) {
                val qx = x + if (axis == 0) 1 else 0
                val qy = y + if (axis == 1) 1 else 0
                val qz = z + if (axis == 2) 1 else 0
                val other = volume.blockAt(qx, qy, qz) ?: continue
                val o = volume.localIndex(qx, qy, qz)
                if (other.weight[o] < minWeight || (a < 0f) == (other.tsdf[o] < 0f)) continue
                for (n in 0..3) {
                    // лицевая сторона смотрит в свободное пространство (tsdf > 0)
                    val q = around[if (a >= 0f) (4 - n) % 4 else n]
                    val at = n * 3
                    cells[at] = x
                    cells[at + 1] = y
                    cells[at + 2] = z
                    cells[at + (axis + 1) % 3] += q[0]
                    cells[at + (axis + 2) % 3] += q[1]
                }
                emit(cells)
            }
        }
    }

    /** Треугольники одного блока для показа во время скана: x, y, z, nx, ny, nz, вес. */
    fun preview(volume: Volume, block: Block, minWeight: Float = 0.25f): FloatArray {
        val cache = HashMap<Long, FloatArray>()
        val out = FloatList()
        val corners = arrayOfNulls<FloatArray>(4)
        quads(volume, block, minWeight) { cells ->
            var weight = 0f
            for (n in 0..3) {
                val x = cells[n * 3]
                val y = cells[n * 3 + 1]
                val z = cells[n * 3 + 2]
                corners[n] = cache.getOrPut(Volume.key(x, y, z)) { cellVertex(volume, x, y, z, minWeight) }
                volume.blockAt(x, y, z)?.let { weight += it.weight[volume.localIndex(x, y, z)] / 4 }
            }
            for (triangle in 0..1) {
                val a = corners[0]!!
                val b = corners[triangle + 1]!!
                val c = corners[triangle + 2]!!
                val ux = b[0] - a[0]
                val uy = b[1] - a[1]
                val uz = b[2] - a[2]
                val vx = c[0] - a[0]
                val vy = c[1] - a[1]
                val vz = c[2] - a[2]
                var nx = uy * vz - uz * vy
                var ny = uz * vx - ux * vz
                var nz = ux * vy - uy * vx
                val length = Volume.length(nx, ny, nz)
                if (length > 0f) {
                    nx /= length
                    ny /= length
                    nz /= length
                }
                for (p in arrayOf(a, b, c)) {
                    for (i in 0..2) out.add(p[i])
                    out.add(nx)
                    out.add(ny)
                    out.add(nz)
                    out.add(weight)
                }
            }
        }
        return out.data.copyOf(out.size)
    }

    /** Сглаживание Таубина: убирает рябь и, в отличие от простого усреднения, не сжимает модель. */
    private fun smooth(pos: FloatArray, idx: IntArray, size: Int, iterations: Int) {
        val sum = FloatArray(pos.size)
        val count = IntArray(pos.size / 3)
        repeat(iterations * 2) { step ->
            sum.fill(0f)
            count.fill(0)
            for (t in 0 until size step 3) for (i in 0..2) {
                val a = idx[t + i]
                val b = idx[t + (i + 1) % 3]
                for (c in 0..2) {
                    sum[a * 3 + c] += pos[b * 3 + c]
                    sum[b * 3 + c] += pos[a * 3 + c]
                }
                count[a]++
                count[b]++
            }
            val factor = if (step % 2 == 0) 0.5f else -0.53f
            for (v in count.indices) {
                if (count[v] == 0) continue
                for (c in 0..2) pos[v * 3 + c] += factor * (sum[v * 3 + c] / count[v] - pos[v * 3 + c])
            }
        }
    }

    /** Выбрасывает мелкие висящие куски - это почти всегда шум глубины. */
    private fun removeSmallPieces(pos: FloatArray, col: IntArray, idx: IntArray, minTriangles: Int): Mesh {
        val parent = IntArray(col.size) { it }
        fun find(v: Int): Int {
            var x = v
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        for (t in idx.indices step 3) {
            val a = find(idx[t])
            parent[find(idx[t + 1])] = a
            parent[find(idx[t + 2])] = a
        }
        val count = IntArray(col.size)
        for (t in idx.indices step 3) count[find(idx[t])]++
        val remap = IntArray(col.size) { -1 }
        val positions = FloatList()
        val colors = IntList()
        val indices = IntList()
        for (t in idx.indices step 3) {
            if (count[find(idx[t])] < minTriangles) continue
            for (n in 0..2) {
                val v = idx[t + n]
                if (remap[v] < 0) {
                    remap[v] = colors.size
                    colors.add(col[v])
                    for (c in 0..2) positions.add(pos[v * 3 + c])
                }
                indices.add(remap[v])
            }
        }
        return Mesh(
            positions.data.copyOf(positions.size),
            colors.data.copyOf(colors.size),
            indices.data.copyOf(indices.size),
        )
    }
}
