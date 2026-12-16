package com.example.xszvideo

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow

/** Карта усиления яркости в ориентации кадра: значения от 1 до MAX. */
class Gain(val w: Int, val h: Int, val data: FloatArray)

/**
 * Нейро-HDR. ExpandNet смотрит на уже увеличенный кадр (в 960x540) и восстанавливает, где в сцене
 * были света, которые SDR срезал. Из её ответа получается карта усиления: во сколько раз сделать ярче
 * каждый участок. Саму яркость и цвет мы считаем по пикселям полного кадра (см. Convert.rgbToP010),
 * поэтому детали не мылятся, а сеть работает на небольшом размере.
 */
class HdrAi(private val nn: Nn) {
    companion object {
        const val W = 960
        const val H = 540
        const val MODEL = "hdrnet"
        const val MAX_GAIN = 4f // 4 x 203 = около 800 нит
    }

    private var net: Net? = null
    val label get() = net?.label ?: ""
    private var k = 0f
    private var previous: FloatArray? = null
    private var previousSmall: FloatArray? = null

    private fun buffer(n: Int) = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun spec(): Spec {
        val probe = buffer(3 * H * W)
        val plane = H * W
        for (j in 0 until H) for (i in 0 until W) {
            val at = j * W + i
            val spot = if ((i - 700) * (i - 700) + (j - 150) * (j - 150) < 3000) 0.35f else 0f
            probe.put(at, 0.15f + 0.5f * i / W + spot)
            probe.put(plane + at, 0.2f + 0.4f * j / H + spot)
            probe.put(2 * plane + at, if ((i / 24 + j / 24) % 2 == 0) 0.3f else 0.55f)
        }
        return Spec(MODEL, longArrayOf(1, 3, H.toLong(), W.toLong()), probe, 0.04f) { a, b ->
            var sum = 0f
            val n = a.remaining()
            for (i in 0 until n) sum += abs(a.get(a.position() + i) - b.get(b.position() + i))
            sum / n
        }
    }

    fun prepare(engine: Int) {
        if (net == null) net = nn.open(spec(), "HDR (ExpandNet)", engine)
    }

    private val linear = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    /** Карта усиления для кадра. */
    fun analyze(frame: RgbImage): Gain {
        val n = net ?: error("сеть HDR не открыта")
        val portrait = frame.height > frame.width
        val gw = if (portrait) H else W
        val gh = if (portrait) W else H
        val small = ByteArray(gw * gh * 3)
        val local = ThreadLocal<ByteBuffer>()
        Resizer(frame.width, frame.height, gw, gh).run(true,
            { y, out -> val v = local.get() ?: frame.mem.view().also { local.set(it) }; v.position(y * frame.rowBytes); v.get(out, 0, frame.rowBytes) },
            { y, row -> System.arraycopy(row, 0, small, y * gw * 3, gw * 3) })

        // вход сети: горизонтальная ориентация, поэтому вертикальный кадр транспонируется
        val input = buffer(3 * H * W)
        val plane = H * W
        for (y in 0 until gh) for (x in 0 until gw) {
            val at = if (portrait) x * W + y else y * W + x
            for (c in 0..2) input.put(c * plane + at, (small[(y * gw + x) * 3 + c].toInt() and 255) / 255f)
        }
        val e = FloatArray(gw * gh) // яркость ответа сети в ориентации кадра
        n.run(input) { out ->
            for (y in 0 until gh) for (x in 0 until gw) {
                val at = if (portrait) x * W + y else y * W + x
                e[y * gw + x] = 0.2126f * out.get(at) + 0.7152f * out.get(plane + at) + 0.0722f * out.get(2 * plane + at)
            }
        }
        val s = FloatArray(gw * gh) { i ->
            0.2126f * linear[small[i * 3].toInt() and 255] + 0.7152f * linear[small[i * 3 + 1].toInt() and 255] +
                0.0722f * linear[small[i * 3 + 2].toInt() and 255]
        }

        // Выход сети в своих единицах: привязываем к SDR по средним тонам (медиана отношения),
        // чтобы свет распределялся по сети, а общая экспозиция не уезжала.
        val ratios = ArrayList<Float>()
        var i = 0
        while (i < s.size) {
            if (s[i] in 0.08f..0.5f && e[i] > 1e-4f) ratios.add(s[i] / e[i])
            i += 7
        }
        val sceneCut = previousSmall?.let { p -> var d = 0f; var j = 0; while (j < s.size) { d += abs(p[j] - s[j]); j += 11 }; d / (s.size / 11) > 0.12f } ?: true
        if (ratios.size > 50) {
            ratios.sort()
            val frameK = ratios[ratios.size / 2]
            k = if (k == 0f || sceneCut) frameK else 0.9f * k + 0.1f * frameK
        } else if (k == 0f) k = 1f

        val raw = FloatArray(gw * gh) { j -> ((k * e[j] + 0.02f) / (s[j] + 0.02f)).coerceIn(1f, MAX_GAIN) }
        val blurred = blur(blur(raw, gw, gh, 3), gw, gh, 3)
        val prev = previous
        val result = if (prev != null && !sceneCut && prev.size == blurred.size) {
            FloatArray(blurred.size) { j -> 0.5f * prev[j] + 0.5f * blurred[j] }
        } else blurred
        previous = result
        previousSmall = s
        return Gain(gw, gh, result)
    }

    /** Для интерполированного кадра: среднее усиление соседей. */
    fun average(a: Gain, b: Gain) = Gain(a.w, a.h, FloatArray(a.data.size) { 0.5f * (a.data[it] + b.data[it]) })

    /** Размытие прямоугольником по двум осям. */
    private fun blur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) {
            var sum = 0f
            for (x in -r..r) sum += src[y * w + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[y * w + x] = sum / (2 * r + 1)
                sum += src[y * w + (x + r + 1).coerceIn(0, w - 1)] - src[y * w + (x - r).coerceIn(0, w - 1)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / (2 * r + 1)
                sum += tmp[(y + r + 1).coerceIn(0, h - 1) * w + x] - tmp[(y - r).coerceIn(0, h - 1) * w + x]
            }
        }
        return out
    }
}
