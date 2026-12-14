package com.example.roomscan.core

import java.util.stream.IntStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Ключевой кадр: где стояла камера, её оптика и уменьшенная копия картинки. */
class View(
    val pose: FloatArray,
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int,
    val thumb: IntArray,
    val thumbWidth: Int,
    val thumbHeight: Int,
)

/** Что и куда скопировать из кадра на страницу текстуры, с выравниванием яркости. */
class Blit(
    val view: Int,
    val page: Int,
    val srcX: Int,
    val srcY: Int,
    val srcW: Int,
    val srcH: Int,
    val dstX: Int,
    val dstY: Int,
    val dstW: Int,
    val dstH: Int,
    val gain: FloatArray,
)

class Atlas(val mesh: Mesh, val blits: List<Blit>)

/** Для каждого треугольника выбирает лучший кадр и складывает куски кадров в атлас. */
object Texturing {
    private const val PAD = 2

    private class Chart(val view: Int, val x: Int, val y: Int, val w: Int, val h: Int) {
        var page = 0
        var dx = 0
        var dy = 0
        var dw = 0
        var dh = 0
    }

    fun build(mesh: Mesh, views: List<View>, pageSize: Int, maxPages: Int): Atlas {
        val triangles = mesh.triangleCount
        if (views.isEmpty() || triangles == 0) return Atlas(mesh, emptyList())
        val tolerance = if (mesh.mini) 0.012f else 0.05f
        val buffers = views.parallel { depthBuffer(mesh, it) }

        val normals = FloatArray(triangles * 3)
        val centers = FloatArray(triangles * 3)
        for (t in 0 until triangles) {
            val a = mesh.indices[t * 3] * 3
            val b = mesh.indices[t * 3 + 1] * 3
            val c = mesh.indices[t * 3 + 2] * 3
            val p = mesh.positions
            val ux = p[b] - p[a]
            val uy = p[b + 1] - p[a + 1]
            val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]
            val vy = p[c + 1] - p[a + 1]
            val vz = p[c + 2] - p[a + 2]
            val x = uy * vz - uz * vy
            val y = uz * vx - ux * vz
            val z = ux * vy - uy * vx
            val length = max(Volume.length(x, y, z), 1e-12f)
            normals[t * 3] = x / length
            normals[t * 3 + 1] = y / length
            normals[t * 3 + 2] = z / length
            for (i in 0..2) centers[t * 3 + i] = (p[a + i] + p[b + i] + p[c + i]) / 3
        }

        // оценка кадра для треугольника: чем прямее и ближе смотрим, тем лучше
        fun score(t: Int, n: Int): Float {
            val view = views[n]
            val m = view.pose
            val dx = centers[t * 3] - m[12]
            val dy = centers[t * 3 + 1] - m[13]
            val dz = centers[t * 3 + 2] - m[14]
            val z = -(m[8] * dx + m[9] * dy + m[10] * dz)
            if (z < 0.15f) return 0f
            val distance = Volume.length(dx, dy, dz)
            val facing = -(dx * normals[t * 3] + dy * normals[t * 3 + 1] + dz * normals[t * 3 + 2]) / distance
            if (facing < 0.2f) return 0f
            for (i in 0..2) {
                val v = mesh.indices[t * 3 + i] * 3
                val px = mesh.positions[v] - m[12]
                val py = mesh.positions[v + 1] - m[13]
                val pz = mesh.positions[v + 2] - m[14]
                val depth = -(m[8] * px + m[9] * py + m[10] * pz)
                if (depth < 0.1f) return 0f
                val u = view.fx * (m[0] * px + m[1] * py + m[2] * pz) / depth + view.cx
                val w = -view.fy * (m[4] * px + m[5] * py + m[6] * pz) / depth + view.cy
                if (u < 4 || w < 4 || u > view.width - 5 || w > view.height - 5) return 0f
            }
            val u = view.fx * (m[0] * dx + m[1] * dy + m[2] * dz) / z + view.cx
            val w = -view.fy * (m[4] * dx + m[5] * dy + m[6] * dz) / z + view.cy
            val bx = (u * view.thumbWidth / view.width).toInt().coerceIn(0, view.thumbWidth - 1)
            val by = (w * view.thumbHeight / view.height).toInt().coerceIn(0, view.thumbHeight - 1)
            if (z > buffers[n][by * view.thumbWidth + bx] + tolerance) return 0f
            // в центре кадра меньше искажений
            val offX = (u - view.cx) / view.width
            val offY = (w - view.cy) / view.height
            return facing * facing * view.fx / z * (1f - 0.6f * sqrt(offX * offX + offY * offY))
        }

        val best = IntArray(triangles) { -1 }
        val bestScore = FloatArray(triangles)
        for (n in views.indices) {
            IntStream.range(0, triangles).parallel().forEach { t ->
                val s = score(t, n)
                if (s > bestScore[t]) {
                    bestScore[t] = s
                    best[t] = n
                }
            }
        }

        val neighbors = neighbors(mesh)
        // сглаживаем выбор: крупные куски из одного кадра вместо лоскутов
        repeat(5) {
            for (t in 0 until triangles) {
                val a = neighbors[t * 3]
                val b = neighbors[t * 3 + 1]
                val c = neighbors[t * 3 + 2]
                val va = if (a >= 0) best[a] else -1
                val vb = if (b >= 0) best[b] else -1
                val vc = if (c >= 0) best[c] else -1
                val common = when {
                    va >= 0 && (va == vb || va == vc) -> va
                    vb >= 0 && vb == vc -> vb
                    else -> continue
                }
                if (common != best[t] && score(t, common) > bestScore[t] * 0.5f) best[t] = common
            }
        }

        val parent = IntArray(triangles) { it }
        fun find(v: Int): Int {
            var x = v
            while (parent[x] != x) {
                parent[x] = parent[parent[x]]
                x = parent[x]
            }
            return x
        }
        for (t in 0 until triangles) for (i in 0..2) {
            val o = neighbors[t * 3 + i]
            if (o >= 0 && best[o] == best[t]) parent[find(o)] = find(t)
        }

        val projected = FloatArray(triangles * 6)
        val bounds = HashMap<Int, FloatArray>()
        for (t in 0 until triangles) {
            val n = best[t]
            if (n < 0) continue
            val view = views[n]
            val m = view.pose
            val box = bounds.getOrPut(find(t)) { floatArrayOf(1e9f, 1e9f, -1e9f, -1e9f) }
            for (i in 0..2) {
                val v = mesh.indices[t * 3 + i] * 3
                val px = mesh.positions[v] - m[12]
                val py = mesh.positions[v + 1] - m[13]
                val pz = mesh.positions[v + 2] - m[14]
                val depth = -(m[8] * px + m[9] * py + m[10] * pz)
                val u = view.fx * (m[0] * px + m[1] * py + m[2] * pz) / depth + view.cx
                val w = -view.fy * (m[4] * px + m[5] * py + m[6] * pz) / depth + view.cy
                projected[t * 6 + i * 2] = u
                projected[t * 6 + i * 2 + 1] = w
                box[0] = min(box[0], u)
                box[1] = min(box[1], w)
                box[2] = max(box[2], u)
                box[3] = max(box[3], w)
            }
        }
        val charts = HashMap<Int, Chart>()
        for ((root, box) in bounds) {
            val view = views[best[root]]
            val x = (box[0].toInt() - PAD).coerceAtLeast(0)
            val y = (box[1].toInt() - PAD).coerceAtLeast(0)
            val right = (box[2].toInt() + PAD + 1).coerceAtMost(view.width)
            val bottom = (box[3].toInt() + PAD + 1).coerceAtMost(view.height)
            charts[root] = Chart(best[root], x, y, right - x, bottom - y)
        }

        // если всё не помещается в отведённые страницы, уменьшаем масштаб
        val sorted = charts.values.sortedByDescending { it.h }
        var scale = 1f
        while (!pack(sorted, scale, pageSize, maxPages)) scale *= 0.85f

        val gains = gains(mesh, views, best)
        val blits = sorted.map {
            Blit(it.view, it.page, it.x, it.y, it.w, it.h, it.dx, it.dy, it.dw, it.dh, gains[it.view])
        }

        // вершины на стыке кусков дублируются: у каждого куска свои координаты текстуры
        val pages = (sorted.maxOfOrNull { it.page } ?: -1) + 1
        val remap = HashMap<Long, Int>()
        val source = ArrayList<Int>()
        val uv = ArrayList<Float>()
        val indices = IntArray(mesh.indices.size)
        val groups = ArrayList<Group>()
        val byPage = Array(pages + 1) { ArrayList<Int>() }
        for (t in 0 until triangles) byPage[if (best[t] < 0) pages else charts.getValue(find(t)).page].add(t)
        var at = 0
        for ((page, list) in byPage.withIndex()) {
            val start = at
            for (t in list) {
                val chart = if (page < pages) charts.getValue(find(t)) else null
                val root = if (chart == null) 0 else find(t) + 1
                for (i in 0..2) {
                    val v = mesh.indices[t * 3 + i]
                    indices[at++] = remap.getOrPut((root.toLong() shl 32) or v.toLong()) {
                        source.add(v)
                        if (chart == null) {
                            uv.add(0f)
                            uv.add(0f)
                        } else {
                            val u = chart.dx + (projected[t * 6 + i * 2] - chart.x) * chart.dw / chart.w
                            val w = chart.dy + (projected[t * 6 + i * 2 + 1] - chart.y) * chart.dh / chart.h
                            uv.add(u / pageSize)
                            uv.add(w / pageSize)
                        }
                        source.size - 1
                    }
                }
            }
            if (at > start) groups.add(Group(if (page < pages) page else -1, start, at - start))
        }
        val textured = Mesh(
            FloatArray(source.size * 3) { mesh.positions[source[it / 3] * 3 + it % 3] },
            IntArray(source.size) { mesh.colors[source[it]] },
            indices,
            FloatArray(source.size * 3) { mesh.normals[source[it / 3] * 3 + it % 3] },
            uv.toFloatArray(),
            groups,
            mesh.mini,
        )
        return Atlas(textured, blits)
    }

    private fun <T, R> List<T>.parallel(f: (T) -> R): List<R> {
        val out = MutableList<R?>(size) { null }
        indices.toList().parallelStream().forEach { out[it] = f(this[it]) }
        @Suppress("UNCHECKED_CAST")
        return out as List<R>
    }

    /** Что камера видела ближе всего: по вершинам, этого хватает для проверки заслонения. */
    private fun depthBuffer(mesh: Mesh, view: View): FloatArray {
        val w = view.thumbWidth
        val h = view.thumbHeight
        val out = FloatArray(w * h) { Float.MAX_VALUE }
        val m = view.pose
        for (i in 0 until mesh.vertexCount) {
            val px = mesh.positions[i * 3] - m[12]
            val py = mesh.positions[i * 3 + 1] - m[13]
            val pz = mesh.positions[i * 3 + 2] - m[14]
            val z = -(m[8] * px + m[9] * py + m[10] * pz)
            if (z < 0.1f) continue
            val u = ((view.fx * (m[0] * px + m[1] * py + m[2] * pz) / z + view.cx) * w / view.width).toInt()
            val v = ((-view.fy * (m[4] * px + m[5] * py + m[6] * pz) / z + view.cy) * h / view.height).toInt()
            for (y in v - 1..v + 1) for (x in u - 1..u + 1) {
                if (x in 0 until w && y in 0 until h && z < out[y * w + x]) out[y * w + x] = z
            }
        }
        return out
    }

    private fun neighbors(mesh: Mesh): IntArray {
        val out = IntArray(mesh.indices.size) { -1 }
        val open = HashMap<Long, Int>(mesh.indices.size)
        for (e in mesh.indices.indices) {
            val a = mesh.indices[e]
            val b = mesh.indices[if (e % 3 == 2) e - 2 else e + 1]
            val key = (min(a, b).toLong() shl 32) or max(a, b).toLong()
            val other = open.remove(key)
            if (other == null) open[key] = e else {
                out[e] = other / 3
                out[other] = e / 3
            }
        }
        return out
    }

    private fun pack(charts: List<Chart>, scale: Float, size: Int, maxPages: Int): Boolean {
        var page = 0
        var x = 0
        var y = 0
        var row = 0
        for (c in charts) {
            c.dw = (c.w * scale).toInt().coerceIn(1, size)
            c.dh = (c.h * scale).toInt().coerceIn(1, size)
            if (x + c.dw > size) {
                x = 0
                y += row
                row = 0
            }
            if (y + c.dh > size) {
                page++
                x = 0
                y = 0
                row = 0
                if (page >= maxPages) return false
            }
            c.page = page
            c.dx = x
            c.dy = y
            x += c.dw
            row = max(row, c.dh)
        }
        return true
    }

    /** Камера меняет экспозицию на ходу: приводим каждый кадр к усреднённым цветам модели. */
    private fun gains(mesh: Mesh, views: List<View>, best: IntArray): List<FloatArray> {
        val model = Array(views.size) { FloatArray(3) }
        val image = Array(views.size) { FloatArray(3) }
        for (t in best.indices) {
            val n = best[t]
            if (n < 0) continue
            val view = views[n]
            val m = view.pose
            val v = mesh.indices[t * 3]
            val px = mesh.positions[v * 3] - m[12]
            val py = mesh.positions[v * 3 + 1] - m[13]
            val pz = mesh.positions[v * 3 + 2] - m[14]
            val z = -(m[8] * px + m[9] * py + m[10] * pz)
            val x = ((view.fx * (m[0] * px + m[1] * py + m[2] * pz) / z + view.cx) * view.thumbWidth / view.width).toInt()
            val y = ((-view.fy * (m[4] * px + m[5] * py + m[6] * pz) / z + view.cy) * view.thumbHeight / view.height).toInt()
            if (x !in 0 until view.thumbWidth || y !in 0 until view.thumbHeight) continue
            val seen = view.thumb[y * view.thumbWidth + x]
            val color = mesh.colors[v]
            for (c in 0..2) {
                model[n][c] += (color shr (16 - c * 8) and 255).toFloat()
                image[n][c] += (seen shr (16 - c * 8) and 255).toFloat()
            }
        }
        return views.indices.map { n ->
            FloatArray(3) { c -> if (image[n][c] < 1f) 1f else (model[n][c] / image[n][c]).coerceIn(0.7f, 1.4f) }
        }
    }
}
