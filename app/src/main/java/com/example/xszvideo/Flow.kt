package com.example.xszvideo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/**
 * Промежуточный кадр по RIFE. Сеть считает поток и маску на уменьшенных копиях (384x640, на NPU это быстро),
 * а сам кадр собирается в полном разрешении из уже увеличенных соседей: так детали не размываются и
 * сеть не нужно гонять по 8K.
 * Вертикальные видео подаются в сеть транспонированными: модель одна, с ориентацией «горизонтально».
 */
class Interp(private val nn: Nn) {
    companion object {
        const val FW = 640
        const val FH = 384
        const val MODEL = "rife"
    }

    private var net: Net? = null
    val label get() = net?.label ?: ""

    private fun buffer(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun spec(): Spec {
        val probe = buffer(6 * FH * FW)
        val plane = FH * FW
        for (j in 0 until FH) for (i in 0 until FW) {
            fun pattern(x: Float, y: Float, c: Int) =
                0.5f + 0.25f * sin(x * 0.045f + c) + 0.2f * sin(y * 0.06f + x * 0.02f) + 0.05f * sin((x + y) * 0.3f)
            val at = j * FW + i
            for (c in 0..2) {
                probe.put(c * plane + at, pattern(i.toFloat(), j.toFloat(), c))
                probe.put((3 + c) * plane + at, pattern(i - 6f, j - 3f, c))
            }
        }
        return Spec(MODEL, longArrayOf(1, 6, FH.toLong(), FW.toLong()), probe, 0.25f) { a, b ->
            var sum = 0f
            val n = a.remaining()
            for (i in 0 until n) sum += abs(a.get(a.position() + i) - b.get(b.position() + i))
            sum / n
        }
    }

    fun prepare(engine: Int) {
        if (net == null) net = nn.open(spec(), "Кадры (RIFE)", engine)
    }

    /** Уменьшенная копия кадра для сети: планарный float, в «горизонтальной» ориентации. */
    fun lowres(src: RgbImage): FloatArray {
        val portrait = src.height > src.width
        val tw = if (portrait) FH else FW
        val th = if (portrait) FW else FH
        val small = ByteArray(tw * th * 3)
        val local = ThreadLocal<ByteBuffer>()
        Resizer(src.width, src.height, tw, th).run(true,
            { y, out -> val v = local.get() ?: src.mem.view().also { local.set(it) }; v.position(y * src.rowBytes); v.get(out, 0, src.rowBytes) },
            { y, row -> System.arraycopy(row, 0, small, y * tw * 3, tw * 3) })
        val result = FloatArray(3 * FH * FW)
        val plane = FH * FW
        for (y in 0 until th) for (x in 0 until tw) {
            // net[yn][xn]: у вертикального кадра xn это исходная y, yn это исходная x
            val at = if (portrait) x * FW + y else y * FW + x
            for (c in 0..2) result[c * plane + at] = (small[(y * tw + x) * 3 + c].toInt() and 255) / 255f
        }
        return result
    }

    /** Резкая смена сцены: интерполировать нельзя, будет двоение. */
    fun isCut(a: FloatArray, b: FloatArray): Boolean {
        var sum = 0f
        var i = 0
        while (i < a.size) { sum += abs(a[i] - b[i]); i += 7 }
        return sum / (a.size / 7) > 0.22f
    }

    /** Поток и маска для пары кадров: 5 плоскостей FH x FW (flow к первому кадру xy, ко второму xy, маска). */
    fun flow(a: FloatArray, b: FloatArray): FloatArray {
        val n = net ?: error("сеть кадров не открыта")
        val input = buffer(6 * FH * FW)
        input.put(a); input.put(b)
        return n.run(input) { out -> FloatArray(out.remaining()).also { out.get(it) } }
    }

    /** Собирает средний кадр из соседей полного разрешения. */
    fun mid(first: RgbImage, second: RgbImage, flow: FloatArray, dst: RgbImage) {
        val w = dst.width
        val h = dst.height
        val portrait = h > w
        val plane = FH * FW
        Par.rows(h, 8) { from, to ->
            val va = first.mem.view()
            val vb = second.mem.view()
            val out = dst.mem.view()
            val row = ByteArray(w * 3)
            val acc = FloatArray(3)
            for (y in from until to) {
                for (x in 0 until w) {
                    // положение в сетке потока
                    val u = if (portrait) (y + 0.5f) * FW / h - 0.5f else (x + 0.5f) * FW / w - 0.5f
                    val v = if (portrait) (x + 0.5f) * FH / w - 0.5f else (y + 0.5f) * FH / h - 0.5f
                    val uc = u.coerceIn(0f, FW - 1f)
                    val vc = v.coerceIn(0f, FH - 1f)
                    val u0 = uc.toInt(); val v0 = vc.toInt()
                    val u1 = min(FW - 1, u0 + 1); val v1 = min(FH - 1, v0 + 1)
                    val fu = uc - u0; val fv = vc - v0
                    val i00 = v0 * FW + u0; val i01 = v0 * FW + u1; val i10 = v1 * FW + u0; val i11 = v1 * FW + u1
                    fun at(c: Int): Float {
                        val o = c * plane
                        val t = flow[o + i00] + (flow[o + i01] - flow[o + i00]) * fu
                        val b = flow[o + i10] + (flow[o + i11] - flow[o + i10]) * fu
                        return t + (b - t) * fv
                    }
                    val f0x = at(0); val f0y = at(1); val f1x = at(2); val f1y = at(3)
                    val m = at(4).coerceIn(0f, 1f)
                    val dx0: Float; val dy0: Float; val dx1: Float; val dy1: Float
                    if (portrait) {
                        dx0 = f0y * w / FH; dy0 = f0x * h / FW; dx1 = f1y * w / FH; dy1 = f1x * h / FW
                    } else {
                        dx0 = f0x * w / FW; dy0 = f0y * h / FH; dx1 = f1x * w / FW; dy1 = f1y * h / FH
                    }
                    val o = x * 3
                    acc[0] = 0f; acc[1] = 0f; acc[2] = 0f
                    sample(va, w, h, x + dx0, y + dy0, acc, m)
                    sample(vb, w, h, x + dx1, y + dy1, acc, 1f - m)
                    row[o] = (acc[0] + 0.5f).toInt().coerceIn(0, 255).toByte()
                    row[o + 1] = (acc[1] + 0.5f).toInt().coerceIn(0, 255).toByte()
                    row[o + 2] = (acc[2] + 0.5f).toInt().coerceIn(0, 255).toByte()
                }
                out.position(y * w * 3)
                out.put(row, 0, w * 3)
            }
        }
    }

    /** Билинейная выборка с весом: добавляет в acc (3 числа). */
    private fun sample(v: ByteBuffer, w: Int, h: Int, px: Float, py: Float, acc: FloatArray, weight: Float) {
        val x = px.coerceIn(0f, w - 1f)
        val y = py.coerceIn(0f, h - 1f)
        val x0 = x.toInt(); val y0 = y.toInt()
        val x1 = min(w - 1, x0 + 1); val y1 = min(h - 1, y0 + 1)
        val fx = x - x0; val fy = y - y0
        val p00 = (y0 * w + x0) * 3; val p01 = (y0 * w + x1) * 3
        val p10 = (y1 * w + x0) * 3; val p11 = (y1 * w + x1) * 3
        for (c in 0..2) {
            val t = (v.get(p00 + c).toInt() and 255) * (1 - fx) + (v.get(p01 + c).toInt() and 255) * fx
            val b = (v.get(p10 + c).toInt() and 255) * (1 - fx) + (v.get(p11 + c).toInt() and 255) * fx
            acc[c] += (t + (b - t) * fy) * weight
        }
    }
}
