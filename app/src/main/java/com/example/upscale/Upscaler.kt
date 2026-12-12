package com.example.upscale

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val TILE = 128
private const val PAD = 10
private const val CORE = TILE - 2 * PAD
private const val S = 4

class Upscaler(private val context: Context) {
    private val env = OrtEnvironment.getEnvironment()

    private fun open(name: String): OrtSession {
        // ONNX Runtime читает модель из файла, поэтому копируем из assets
        val file = File(context.cacheDir, name)
        context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(4)
            env.createSession(file.absolutePath, o)
        }
    }

    private fun infer(s: OrtSession, input: FloatBuffer): FloatArray {
        input.rewind()
        OnnxTensor.createTensor(env, input, longArrayOf(1, 3, TILE.toLong(), TILE.toLong())).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r ->
                val buf = (r[0] as OnnxTensor).floatBuffer
                return FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
    }

    /** denoise: 1 = только основная модель, 0 = только weakModel */
    fun run(src: Bitmap, model: String, weakModel: String?, denoise: Float, progress: (Int, Int) -> Unit): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        val out = Bitmap.createBitmap(w * S, h * S, Bitmap.Config.ARGB_8888)
        val useWeak = weakModel != null && denoise < 1f
        val main = if (!useWeak || denoise > 0f) open(model) else null
        var weak: OrtSession? = null
        try {
            if (useWeak) weak = open(weakModel!!)
            val input = ByteBuffer.allocateDirect(3 * TILE * TILE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val total = ((w + CORE - 1) / CORE) * ((h + CORE - 1) / CORE)
            var n = 0
            val o = TILE * S
            for (y in 0 until h step CORE) for (x in 0 until w step CORE) {
                for (j in 0 until TILE) for (i in 0 until TILE) {
                    val p = px[(y - PAD + j).coerceIn(0, h - 1) * w + (x - PAD + i).coerceIn(0, w - 1)]
                    val at = j * TILE + i
                    input.put(at, (p shr 16 and 255) / 255f)
                    input.put(TILE * TILE + at, (p shr 8 and 255) / 255f)
                    input.put(2 * TILE * TILE + at, (p and 255) / 255f)
                }
                val a = main?.let { infer(it, input) }
                val b = weak?.let { infer(it, input) }
                val cw = minOf(CORE, w - x) * S
                val ch = minOf(CORE, h - y) * S
                val tile = IntArray(cw * ch)
                for (j in 0 until ch) for (i in 0 until cw) {
                    val at = (j + PAD * S) * o + i + PAD * S
                    var rgb = 0xFF
                    for (c in 0..2) {
                        val k = c * o * o + at
                        val v = if (a != null && b != null) denoise * a[k] + (1 - denoise) * b[k] else (a ?: b)!![k]
                        rgb = (rgb shl 8) or (v * 255f + 0.5f).toInt().coerceIn(0, 255)
                    }
                    tile[j * cw + i] = rgb
                }
                out.setPixels(tile, 0, cw, x * S, y * S, cw, ch)
                progress(++n, total)
            }
        } finally {
            main?.close()
            weak?.close()
        }
        return out
    }
}
