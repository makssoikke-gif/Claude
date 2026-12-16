package com.example.xszvideo

import android.media.Image
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Преобразования между YUV кодеков и RGB кадрами. */
object Convert {
    private const val P010 = 54 // ImageFormat.YCBCR_P010

    /** Как читать YUV исходника. */
    class Matrix(val standard: Int, val fullRange: Boolean) {
        // коэффициенты: R = Y + rv*Cr; G = Y - gu*Cb - gv*Cr; B = Y + bu*Cb
        val rv: Float; val gu: Float; val gv: Float; val bu: Float
        init {
            when (standard) {
                MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC ->
                    { rv = 1.402f; gu = 0.344136f; gv = 0.714136f; bu = 1.772f }
                MediaFormat.COLOR_STANDARD_BT2020 -> { rv = 1.4746f; gu = 0.16455f; gv = 0.57135f; bu = 1.8814f }
                else -> { rv = 1.5748f; gu = 0.187324f; gv = 0.468124f; bu = 1.8556f }
            }
        }
    }

    /** Кадр декодера в RGB. left/top: начало видимой области, w/h её размер. */
    fun yuvToRgb(image: Image, left: Int, top: Int, w: Int, h: Int, m: Matrix, out: RgbImage) {
        val planes = image.planes
        val wide = image.format == P010
        fun bytes(i: Int) = ByteArray(planes[i].buffer.remaining()).also { planes[i].buffer.get(it) }
        val ya = bytes(0)
        val ua = bytes(1)
        val va = bytes(2)
        val ys = planes[0].rowStride; val yp = planes[0].pixelStride
        val us = planes[1].rowStride; val up = planes[1].pixelStride
        val vs = planes[2].rowStride; val vp = planes[2].pixelStride
        val hi = if (wide) 1 else 0 // у P010 значащие 8 бит старшие, во втором байте
        val yScale = if (m.fullRange) 1f else 255f / 219f
        val cScale = if (m.fullRange) 1f else 255f / 224f
        val yOff = if (m.fullRange) 0f else 16f
        Par.rows(h, 16) { from, to ->
            val view = out.mem.view()
            val row = ByteArray(w * 3)
            for (y in from until to) {
                val sy = y + top
                for (x in 0 until w) {
                    val sx = x + left
                    val yy = ((ya[sy * ys + sx * yp + hi].toInt() and 255) - yOff) * yScale
                    val cu = (((ua[(sy shr 1) * us + (sx shr 1) * up + hi].toInt() and 255) - 128f) * cScale)
                    val cv = (((va[(sy shr 1) * vs + (sx shr 1) * vp + hi].toInt() and 255) - 128f) * cScale)
                    val r = yy + m.rv * cv
                    val g = yy - m.gu * cu - m.gv * cv
                    val b = yy + m.bu * cu
                    val o = x * 3
                    row[o] = clamp8(r)
                    row[o + 1] = clamp8(g)
                    row[o + 2] = clamp8(b)
                }
                view.position(y * w * 3)
                view.put(row, 0, w * 3)
            }
        }
    }

    private fun clamp8(v: Float): Byte {
        val i = (v + 0.5f).toInt()
        return (if (i < 0) 0 else if (i > 255) 255 else i).toByte()
    }

    /** RGB в YUV 4:2:0 по BT.709, ограниченный диапазон, 8 бит. */
    fun rgbToYuv8(src: RgbImage, image: Image) {
        val w = src.width
        val h = src.height
        val pl = image.planes
        val yb = pl[0].buffer; val ub = pl[1].buffer; val vb = pl[2].buffer
        val ys = pl[0].rowStride; val yp = pl[0].pixelStride
        val us = pl[1].rowStride; val up = pl[1].pixelStride
        val vs = pl[2].rowStride; val vp = pl[2].pixelStride
        Par.rows(h / 2, 8) { from, to ->
            val view = src.mem.view()
            val a = ByteArray(w * 3)
            val b = ByteArray(w * 3)
            val yRow0 = ByteArray(w)
            val yRow1 = ByteArray(w)
            val yd = yb.duplicate(); val ud = ub.duplicate(); val vd = vb.duplicate()
            for (r in from until to) {
                view.position(2 * r * w * 3); view.get(a, 0, w * 3)
                view.position((2 * r + 1) * w * 3); view.get(b, 0, w * 3)
                for (x in 0 until w) {
                    yRow0[x] = luma8(a, x * 3)
                    yRow1[x] = luma8(b, x * 3)
                }
                putRow(yd, (2 * r) * ys, yp, yRow0, w)
                putRow(yd, (2 * r + 1) * ys, yp, yRow1, w)
                for (cx in 0 until w / 2) {
                    val i = cx * 6
                    val rr = (a[i].toInt() and 255) + (a[i + 3].toInt() and 255) + (b[i].toInt() and 255) + (b[i + 3].toInt() and 255)
                    val gg = (a[i + 1].toInt() and 255) + (a[i + 4].toInt() and 255) + (b[i + 1].toInt() and 255) + (b[i + 4].toInt() and 255)
                    val bb = (a[i + 2].toInt() and 255) + (a[i + 5].toInt() and 255) + (b[i + 2].toInt() and 255) + (b[i + 5].toInt() and 255)
                    // суммы четырёх пикселей: делим на 4 вместе с масштабом 256
                    val cb = ((-26 * rr - 87 * gg + 113 * bb + 512) shr 10) + 128
                    val cr = ((112 * rr - 102 * gg - 10 * bb + 512) shr 10) + 128
                    ud.put(r * us + cx * up, min(255, max(0, cb)).toByte())
                    vd.put(r * vs + cx * vp, min(255, max(0, cr)).toByte())
                }
            }
        }
    }

    private fun luma8(a: ByteArray, i: Int): Byte {
        val v = ((47 * (a[i].toInt() and 255) + 157 * (a[i + 1].toInt() and 255) + 16 * (a[i + 2].toInt() and 255) + 128) shr 8) + 16
        return min(255, v).toByte()
    }

    private fun putRow(dst: ByteBuffer, start: Int, pixelStride: Int, row: ByteArray, w: Int) {
        if (pixelStride == 1) { dst.position(start); dst.put(row, 0, w) }
        else for (x in 0 until w) dst.put(start + x * pixelStride, row[x])
    }

    // ---- HDR: sRGB -> линейный свет -> BT.2020 -> PQ -> YCbCr 10 бит (P010) ----

    private val linear = FloatArray(256) { i ->
        val v = i / 255f
        if (v <= 0.04045f) v / 12.92f else ((v + 0.055f) / 1.055f).pow(2.4f)
    }

    private const val PQ_STEPS = 4096
    private const val PQ_MAX_U = 0.5f // таблица по u = sqrt(v), v до 0.25 (2500 нит)
    private val pq = FloatArray(PQ_STEPS + 1) { i ->
        val u = i * PQ_MAX_U / PQ_STEPS
        val y = (u * u).toDouble()
        val m1 = 2610.0 / 16384; val m2 = 2523.0 / 4096 * 128
        val c1 = 3424.0 / 4096; val c2 = 2413.0 / 4096 * 32; val c3 = 2392.0 / 4096 * 32
        val p = y.pow(m1)
        (((c1 + c2 * p) / (1 + c3 * p)).pow(m2)).toFloat()
    }

    private fun pqEncode(v: Float): Float {
        val u = sqrt(if (v < 0f) 0f else v) * (PQ_STEPS / PQ_MAX_U)
        if (u >= PQ_STEPS) return pq[PQ_STEPS]
        val i = u.toInt()
        val f = u - i
        return pq[i] * (1 - f) + pq[i + 1] * f
    }

    const val SDR_WHITE_NITS = 203f

    /**
     * gain: карта усиления gw x gh (в ориентации кадра), значения от 1. Усиление применяется к светлым участкам,
     * тени остаются как в SDR.
     */
    fun rgbToP010(src: RgbImage, gain: FloatArray, gw: Int, gh: Int, image: Image) {
        val w = src.width
        val h = src.height
        val pl = image.planes
        val ys = pl[0].rowStride; val yp = pl[0].pixelStride
        val us = pl[1].rowStride; val up = pl[1].pixelStride
        val vs = pl[2].rowStride; val vp = pl[2].pixelStride
        // горизонтальная часть билинейной выборки карты усиления одинакова для всех строк
        val gx0 = IntArray(w); val gx1 = IntArray(w); val gfx = FloatArray(w)
        for (x in 0 until w) {
            val p = ((x + 0.5f) * gw / w - 0.5f).coerceIn(0f, gw - 1f)
            gx0[x] = p.toInt(); gx1[x] = min(gw - 1, gx0[x] + 1); gfx[x] = p - gx0[x]
        }
        val scale = SDR_WHITE_NITS / 10000f
        val wide = image.format == P010 // иначе кодер взял только 8 бит: тот же PQ, но в 8-битных плоскостях
        Par.rows(h / 2, 8) { from, to ->
            val view = src.mem.view()
            val yd = pl[0].buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val ud = pl[1].buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val vd = pl[2].buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val rows = Array(2) { ByteArray(w * 3) }
            val er = Array(2) { FloatArray(w) }
            val eg = Array(2) { FloatArray(w) }
            val eb = Array(2) { FloatArray(w) }
            for (r in from until to) {
                for (k in 0..1) {
                    val y = 2 * r + k
                    view.position(y * w * 3); view.get(rows[k], 0, w * 3)
                    val gp = ((y + 0.5f) * gh / h - 0.5f).coerceIn(0f, gh - 1f)
                    val gy0 = gp.toInt(); val gy1 = min(gh - 1, gy0 + 1); val gfy = gp - gy0
                    val line = rows[k]
                    for (x in 0 until w) {
                        val lr = linear[line[x * 3].toInt() and 255]
                        val lg = linear[line[x * 3 + 1].toInt() and 255]
                        val lb = linear[line[x * 3 + 2].toInt() and 255]
                        val g00 = gain[gy0 * gw + gx0[x]]; val g01 = gain[gy0 * gw + gx1[x]]
                        val g10 = gain[gy1 * gw + gx0[x]]; val g11 = gain[gy1 * gw + gx1[x]]
                        val top = g00 + (g01 - g00) * gfx[x]
                        val bot = g10 + (g11 - g10) * gfx[x]
                        val g = top + (bot - top) * gfy
                        // усиливаем по яркости пикселя: тени не трогаем, света плавно
                        val lum = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                        val t = ((lum - 0.18f) / (0.80f - 0.18f)).coerceIn(0f, 1f)
                        val weight = t * t * (3 - 2 * t)
                        val s = scale * (1f + (g - 1f) * weight)
                        val r2 = (0.6274f * lr + 0.3293f * lg + 0.0433f * lb) * s
                        val g2 = (0.0691f * lr + 0.9195f * lg + 0.0114f * lb) * s
                        val b2 = (0.0164f * lr + 0.0880f * lg + 0.8956f * lb) * s
                        er[k][x] = pqEncode(r2)
                        eg[k][x] = pqEncode(g2)
                        eb[k][x] = pqEncode(b2)
                    }
                    for (x in 0 until w) {
                        val yy = 0.2627f * er[k][x] + 0.6780f * eg[k][x] + 0.0593f * eb[k][x]
                        val code = (64f + 876f * yy + 0.5f).toInt().coerceIn(64, 940)
                        if (wide) yd.putShort(y * ys + x * yp, (code shl 6).toShort()) else yd.put(y * ys + x * yp, (code shr 2).toByte())
                    }
                }
                for (cx in 0 until w / 2) {
                    val x = cx * 2
                    val rr = (er[0][x] + er[0][x + 1] + er[1][x] + er[1][x + 1]) * 0.25f
                    val gg = (eg[0][x] + eg[0][x + 1] + eg[1][x] + eg[1][x + 1]) * 0.25f
                    val bb = (eb[0][x] + eb[0][x + 1] + eb[1][x] + eb[1][x + 1]) * 0.25f
                    val yy = 0.2627f * rr + 0.6780f * gg + 0.0593f * bb
                    val cb = ((bb - yy) / 1.8814f * 896f + 512.5f).toInt().coerceIn(64, 960)
                    val cr = ((rr - yy) / 1.4746f * 896f + 512.5f).toInt().coerceIn(64, 960)
                    if (wide) {
                        ud.putShort(r * us + cx * up, (cb shl 6).toShort())
                        vd.putShort(r * vs + cx * vp, (cr shl 6).toShort())
                    } else {
                        ud.put(r * us + cx * up, (cb shr 2).toByte())
                        vd.put(r * vs + cx * vp, (cr shr 2).toByte())
                    }
                }
            }
        }
    }
}
