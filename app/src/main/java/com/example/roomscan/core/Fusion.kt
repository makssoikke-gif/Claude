package com.example.roomscan.core

import kotlin.math.abs
import kotlin.math.max

/**
 * Нейросеть видит форму всей сцены, но не знает метров: она выдаёт обратную глубину с точностью
 * до масштаба и сдвига. ARCore знает метры, но только там, где есть текстура. Здесь первое
 * подгоняется под второе.
 */
object Fusion {
    const val NET_CONFIDENCE = 70
    private const val TRUSTED = 128
    private const val MIN_POINTS = 150
    private const val GRID_X = 8
    private const val GRID_Y = 5
    private const val MAX_DEPTH = 4.5f

    /** [net] - выход сети в пикселях карты глубины. null, если подогнать не к чему. */
    fun fuse(frame: DepthFrame, net: FloatArray): DepthFrame? {
        val w = frame.width
        val h = frame.height
        val xs = FloatArray(w * h)
        val ys = FloatArray(w * h)
        val trust = FloatArray(w * h)
        val at = IntArray(w * h)
        var n = 0
        for (i in 0 until w * h) {
            val conf = frame.confidence[i].toInt() and 255
            val z = (frame.depthMm[i].toInt() and 0xffff) * 0.001f
            if (conf < Volume.MIN_CONFIDENCE || z < Volume.MIN_DEPTH || z > MAX_DEPTH || !net[i].isFinite()) continue
            xs[n] = net[i]
            ys[n] = 1f / z
            trust[n] = conf / 255f
            at[n] = i
            n++
        }
        if (n < MIN_POINTS) return null
        val (a, b) = fit(xs, ys, trust, n) ?: return null

        // местная поправка: масштаб в разных частях кадра подгоняется отдельно
        val ratios = Array(GRID_X * GRID_Y) { ArrayList<Float>() }
        var inliers = 0
        for (k in 0 until n) {
            val predicted = a * xs[k] + b
            if (predicted <= 0f) continue
            val ratio = predicted / ys[k] // z из ARCore / z из сети
            if (abs(ratio - 1f) > 0.2f) continue
            inliers++
            val cx = (at[k] % w) * GRID_X / w
            val cy = (at[k] / w) * GRID_Y / h
            ratios[cy * GRID_X + cx].add(ratio)
        }
        if (inliers < n * 0.6f) return null
        val grid = FloatArray(GRID_X * GRID_Y) {
            val cell = ratios[it]
            if (cell.size < 8) 1f else {
                cell.sort()
                cell[cell.size / 2]
            }
        }

        val dense = FloatArray(w * h) {
            val inverse = a * net[it] + b
            if (!inverse.isFinite() || inverse <= 1f / (MAX_DEPTH * 2)) 0f else {
                val gx = ((it % w + 0.5f) * GRID_X / w - 0.5f).coerceIn(0f, GRID_X - 1f)
                val gy = ((it / w + 0.5f) * GRID_Y / h - 0.5f).coerceIn(0f, GRID_Y - 1f)
                val x0 = gx.toInt()
                val y0 = gy.toInt()
                val x1 = minOf(x0 + 1, GRID_X - 1)
                val y1 = minOf(y0 + 1, GRID_Y - 1)
                val tx = gx - x0
                val ty = gy - y0
                val top = grid[y0 * GRID_X + x0] * (1 - tx) + grid[y0 * GRID_X + x1] * tx
                val bottom = grid[y1 * GRID_X + x0] * (1 - tx) + grid[y1 * GRID_X + x1] * tx
                (top * (1 - ty) + bottom * ty) / inverse
            }
        }

        val depth = frame.depthMm.copyOf()
        val confidence = frame.confidence.copyOf()
        for (v in 1 until h - 1) for (u in 1 until w - 1) {
            val i = v * w + u
            if ((confidence[i].toInt() and 255) >= TRUSTED) continue
            val z = dense[i]
            if (z < Volume.MIN_DEPTH || z > MAX_DEPTH) continue
            // на краях предметов сеть размазывает глубину - такие пиксели не берём
            val jump = max(
                max(abs(dense[i - 1] - z), abs(dense[i + 1] - z)),
                max(abs(dense[i - w] - z), abs(dense[i + w] - z)),
            )
            if (jump > 0.06f * z) continue
            // на тёмном сеть обычно «проваливает» глубину: там верим только измерениям
            val c = frame.color[(v * frame.colorHeight / h) * frame.colorWidth + u * frame.colorWidth / w]
            if (0.3f * (c shr 16 and 255) + 0.59f * (c shr 8 and 255) + 0.11f * (c and 255) < 50f) continue
            depth[i] = (z * 1000).toInt().toShort()
            confidence[i] = NET_CONFIDENCE.toByte()
        }
        return DepthFrame(
            w, h, depth, confidence, frame.fx, frame.fy, frame.cx, frame.cy,
            frame.pose, frame.color, frame.colorWidth, frame.colorHeight,
        )
    }

    /** y = a*x + b, устойчиво к выбросам. */
    private fun fit(x: FloatArray, y: FloatArray, trust: FloatArray, n: Int): Pair<Float, Float>? {
        var meanY = 0.0
        for (i in 0 until n) meanY += y[i]
        meanY /= n
        var spread = 0.0
        for (i in 0 until n) spread += (y[i] - meanY) * (y[i] - meanY)
        // всё на одном расстоянии: сдвиг из таких данных не найти, подгоняем только масштаб
        if (kotlin.math.sqrt(spread / n) < 0.12 * meanY) {
            val ratios = FloatArray(n) { if (x[it] > 1e-6f) y[it] / x[it] else 0f }
            ratios.sort()
            val a = ratios[n / 2]
            return if (a > 0f) a to 0f else null
        }
        val weight = FloatArray(n) { trust[it] }
        var a = 0.0
        var b = 0.0
        repeat(6) {
            var s = 0.0
            var sx = 0.0
            var sy = 0.0
            var sxx = 0.0
            var sxy = 0.0
            for (i in 0 until n) {
                val w = weight[i].toDouble()
                s += w
                sx += w * x[i]
                sy += w * y[i]
                sxx += w * x[i] * x[i]
                sxy += w * x[i] * y[i]
            }
            val det = s * sxx - sx * sx
            if (det <= 1e-12) return null
            a = (s * sxy - sx * sy) / det
            b = (sy - a * sx) / s
            for (i in 0 until n) {
                val error = abs(a * x[i] + b - y[i]) / y[i]
                weight[i] = (trust[i] * if (error < 0.05) 1.0 else 0.05 / error).toFloat()
            }
        }
        return if (a > 0) a.toFloat() to b.toFloat() else null
    }
}
