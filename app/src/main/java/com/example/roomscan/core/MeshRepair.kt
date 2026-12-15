package com.example.roomscan.core

import java.util.Random
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Починка готовой сетки: заделка дырок и выравнивание больших плоскостей. */
object MeshRepair {
    private fun edge(a: Int, b: Int) = (a.toLong() shl 32) or b.toLong()

    /** Закрывает дырки с периметром до [maxPerimeter] метров. Края, уходящие в «никуда», остаются рваными. */
    fun fillHoles(mesh: Mesh, maxPerimeter: Float): Mesh {
        val idx = mesh.indices
        val directed = HashSet<Long>(idx.size * 2)
        for (t in idx.indices step 3) for (i in 0..2) directed.add(edge(idx[t + i], idx[t + (i + 1) % 3]))
        val outgoing = HashMap<Int, ArrayList<Int>>()
        for (t in idx.indices step 3) for (i in 0..2) {
            val a = idx[t + i]
            val b = idx[t + (i + 1) % 3]
            if (!directed.contains(edge(b, a))) outgoing.getOrPut(a) { ArrayList() }.add(b)
        }
        if (outgoing.isEmpty()) return mesh

        val used = HashSet<Long>()
        val loops = ArrayList<IntArray>()
        for ((start, targets) in outgoing.entries.toList()) for (first in targets.toList()) {
            if (!used.add(edge(start, first))) continue
            val loop = arrayListOf(start)
            var current = first
            var closed = false
            var guard = 0
            while (guard++ < 20000) {
                if (current == start) {
                    closed = true
                    break
                }
                loop.add(current)
                val next = outgoing[current]?.firstOrNull { !used.contains(edge(current, it)) } ?: break
                used.add(edge(current, next))
                current = next
            }
            if (closed && loop.size >= 3) loops.add(loop.toIntArray())
        }

        val p = mesh.positions
        val positions = ArrayList<Float>(p.size + 300)
        for (v in p) positions.add(v)
        val colors = ArrayList<Int>(mesh.colors.size + 100)
        for (c in mesh.colors) colors.add(c)
        val triangles = ArrayList<Int>()
        for (loop in loops) {
            var perimeter = 0f
            for (i in loop.indices) {
                val a = loop[i] * 3
                val b = loop[(i + 1) % loop.size] * 3
                perimeter += Volume.length(p[a] - p[b], p[a + 1] - p[b + 1], p[a + 2] - p[b + 2])
            }
            if (perimeter > maxPerimeter) continue
            var x = 0f
            var y = 0f
            var z = 0f
            var r = 0
            var g = 0
            var bl = 0
            for (v in loop) {
                x += p[v * 3]
                y += p[v * 3 + 1]
                z += p[v * 3 + 2]
                val c = mesh.colors[v]
                r += c shr 16 and 255
                g += c shr 8 and 255
                bl += c and 255
            }
            val n = loop.size
            val center = positions.size / 3
            positions.add(x / n)
            positions.add(y / n)
            positions.add(z / n)
            colors.add(((r / n) shl 16) or ((g / n) shl 8) or (bl / n))
            for (i in loop.indices) {
                // ребро a->b есть в старом треугольнике, значит у заплатки оно идёт b->a
                triangles.add(loop[(i + 1) % n])
                triangles.add(loop[i])
                triangles.add(center)
            }
        }
        if (triangles.isEmpty()) return mesh
        return Mesh(
            positions.toFloatArray(), colors.toIntArray(), idx + triangles.toIntArray(),
            mini = mesh.mini,
        )
    }

    /**
     * Находит большие плоскости (стены, пол, потолок, столешницы) и прижимает к ним вершины,
     * которые лежат рядом. Всё остальное - мебель, подушки - не трогается.
     */
    fun snapPlanes(mesh: Mesh, tolerance: Float, maxPlanes: Int = 12): Mesh {
        val n = mesh.vertexCount
        if (n < 600) return mesh
        val p = mesh.positions
        val normal = mesh.normals
        val random = Random(1)
        val assigned = BooleanArray(n)
        val out = p.copyOf()
        val minInliers = max(300, n / 50)

        repeat(maxPlanes) {
            val pool = IntArray(3000) { random.nextInt(n) }.filter { !assigned[it] }
            if (pool.size < 200) return@repeat
            var bestCount = 0
            var plane: FloatArray? = null
            repeat(150) {
                val i = pool[random.nextInt(pool.size)]
                val d = -(normal[i * 3] * p[i * 3] + normal[i * 3 + 1] * p[i * 3 + 1] + normal[i * 3 + 2] * p[i * 3 + 2])
                val candidate = floatArrayOf(normal[i * 3], normal[i * 3 + 1], normal[i * 3 + 2], d)
                val count = pool.count { inlier(candidate, p, normal, it, tolerance) }
                if (count > bestCount) {
                    bestCount = count
                    plane = candidate
                }
            }
            var current = plane ?: return@repeat
            if (bestCount < pool.size / 20) return@repeat
            // уточняем: центр и средняя нормаль всех подходящих вершин
            repeat(2) {
                var cx = 0f
                var cy = 0f
                var cz = 0f
                var nx = 0f
                var ny = 0f
                var nz = 0f
                var count = 0
                for (v in 0 until n) {
                    if (assigned[v] || !inlier(current, p, normal, v, tolerance)) continue
                    cx += p[v * 3]
                    cy += p[v * 3 + 1]
                    cz += p[v * 3 + 2]
                    nx += normal[v * 3]
                    ny += normal[v * 3 + 1]
                    nz += normal[v * 3 + 2]
                    count++
                }
                if (count == 0) return@repeat
                val length = Volume.length(nx, ny, nz)
                if (length < 1e-6f) return@repeat
                nx /= length
                ny /= length
                nz /= length
                current = floatArrayOf(nx, ny, nz, -(nx * cx + ny * cy + nz * cz) / count)
            }
            val members = (0 until n).filter { !assigned[it] && inlier(current, p, normal, it, tolerance) }
            if (members.size < minInliers) return@repeat
            for (v in members) {
                val distance = current[0] * p[v * 3] + current[1] * p[v * 3 + 1] + current[2] * p[v * 3 + 2] + current[3]
                for (c in 0..2) out[v * 3 + c] = p[v * 3 + c] - distance * current[c]
                assigned[v] = true
            }
        }
        return Mesh(out, mesh.colors, mesh.indices, mini = mesh.mini)
    }

    private fun inlier(plane: FloatArray, p: FloatArray, normal: FloatArray, v: Int, tolerance: Float): Boolean {
        val distance = plane[0] * p[v * 3] + plane[1] * p[v * 3 + 1] + plane[2] * p[v * 3 + 2] + plane[3]
        if (abs(distance) > tolerance) return false
        val facing = plane[0] * normal[v * 3] + plane[1] * normal[v * 3 + 1] + plane[2] * normal[v * 3 + 2]
        return abs(facing) > 0.85f
    }

    @Suppress("unused")
    private fun norm(x: Float, y: Float, z: Float) = sqrt(x * x + y * y + z * z)
}
