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

    fun build(volume: Volume, minWeight: Float = 0.8f, minPieceTriangles: Int = 150): Mesh {
        val positions = FloatList()
        val colors = IntList()
        val indices = IntList()
        val vertexOfCell = HashMap<Long, Int>()

        fun vertex(x: Int, y: Int, z: Int): Int = vertexOfCell.getOrPut(Volume.key(x, y, z)) {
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
            for (c in 0 until 8) for (bit in intArrayOf(1, 2, 4)) {
                if (c and bit != 0) continue
                val d = c or bit
                if (!valid[c] || !valid[d] || (value[c] < 0f) == (value[d] < 0f)) continue
                val t = value[c] / (value[c] - value[d])
                sx += (c and 1) + if (bit == 1) t else 0f
                sy += (c shr 1 and 1) + if (bit == 2) t else 0f
                sz += (c shr 2 and 1) + if (bit == 4) t else 0f
                n++
            }
            positions.add((x + sx / n) * volume.voxel)
            positions.add((y + sy / n) * volume.voxel)
            positions.add((z + sz / n) * volume.voxel)
            colors.add(
                if (colored == 0) 0x808080
                else ((r / colored).toInt() shl 16) or ((g / colored).toInt() shl 8) or (b / colored).toInt()
            )
            positions.size / 3 - 1
        }

        val cell = IntArray(3)
        val quad = IntArray(4)
        // порядок ячеек вокруг ребра: против часовой стрелки, если смотреть вдоль оси
        val around = arrayOf(intArrayOf(-1, -1), intArrayOf(0, -1), intArrayOf(0, 0), intArrayOf(-1, 0))
        for (block in volume.blocks.values) {
            var i = 0
            for (k in 0 until 8) for (j in 0 until 8) for (h in 0 until 8) {
                val index = i++
                if (block.weight[index] < minWeight) continue
                val a = block.tsdf[index]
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
                        cell[0] = x
                        cell[1] = y
                        cell[2] = z
                        cell[(axis + 1) % 3] += around[n][0]
                        cell[(axis + 2) % 3] += around[n][1]
                        quad[n] = vertex(cell[0], cell[1], cell[2])
                    }
                    // лицевая сторона смотрит в свободное пространство (tsdf > 0)
                    if (a >= 0f) {
                        val t = quad[1]
                        quad[1] = quad[3]
                        quad[3] = t
                    }
                    for (n in intArrayOf(0, 1, 2, 0, 2, 3)) indices.add(quad[n])
                }
            }
        }
        return removeSmallPieces(
            positions.data.copyOf(positions.size),
            colors.data.copyOf(colors.size),
            indices.data.copyOf(indices.size),
            minPieceTriangles,
        )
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
