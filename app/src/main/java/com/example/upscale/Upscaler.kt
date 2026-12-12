package com.example.upscale

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TILE = 128
private const val PAD = 10
private const val CORE = TILE - 2 * PAD

/** Вызывать из одного потока. Сессия держится открытой между снимками. */
class Upscaler(private val context: Context) {
    private val env = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var loaded = ""

    private fun open(name: String): OrtSession {
        session?.let { if (loaded == name) return it }
        session?.close()
        session = null
        val file = File(context.cacheDir, name)
        context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(4)
            env.createSession(file.absolutePath, o)
        }.also { session = it; loaded = name }
    }

    fun run(src: Bitmap, model: String, progress: (Int) -> Unit): Bitmap {
        val s = open(model)
        val w = src.width
        val h = src.height
        val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        var out: Bitmap? = null
        val input = ByteBuffer.allocateDirect(3 * TILE * TILE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        val total = ((w + CORE - 1) / CORE) * ((h + CORE - 1) / CORE)
        var n = 0
        for (y in 0 until h step CORE) for (x in 0 until w step CORE) {
            for (j in 0 until TILE) for (i in 0 until TILE) {
                val p = px[(y - PAD + j).coerceIn(0, h - 1) * w + (x - PAD + i).coerceIn(0, w - 1)]
                val at = j * TILE + i
                input.put(at, (p shr 16 and 255) / 255f)
                input.put(TILE * TILE + at, (p shr 8 and 255) / 255f)
                input.put(2 * TILE * TILE + at, (p and 255) / 255f)
            }
            input.rewind()
            val data = OnnxTensor.createTensor(env, input, longArrayOf(1, 3, TILE.toLong(), TILE.toLong())).use { t ->
                s.run(mapOf(s.inputNames.first() to t)).use { r ->
                    val buf = (r[0] as OnnxTensor).floatBuffer
                    FloatArray(buf.remaining()).also { buf.get(it) }
                }
            }
            // масштаб модели (1, 2 или 4) виден по размеру выхода
            val scale = Math.round(Math.sqrt(data.size / 3.0)).toInt() / TILE
            val o = TILE * scale
            val result = out ?: Bitmap.createBitmap(w * scale, h * scale, Bitmap.Config.ARGB_8888).also { out = it }
            val cw = minOf(CORE, w - x) * scale
            val ch = minOf(CORE, h - y) * scale
            val tile = IntArray(cw * ch)
            for (j in 0 until ch) for (i in 0 until cw) {
                val at = (j + PAD * scale) * o + i + PAD * scale
                var rgb = 0xFF
                for (c in 0..2) rgb = (rgb shl 8) or (data[c * o * o + at] * 255f + 0.5f).toInt().coerceIn(0, 255)
                tile[j * cw + i] = rgb
            }
            result.setPixels(tile, 0, cw, x * scale, y * scale, cw, ch)
            progress(++n * 100 / total)
        }
        return out!!
    }
}
