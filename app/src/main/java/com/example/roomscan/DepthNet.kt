package com.example.roomscan

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.Image
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/** Depth Anything V2 Small. Пробует NPU, затем GPU, затем CPU; ускоритель сверяется с CPU. */
class DepthNet private constructor(private val session: OrtSession, val name: String) {
    private val env = OrtEnvironment.getEnvironment()

    fun run(input: FloatArray): FloatArray {
        val buffer = ByteBuffer.allocateDirect(input.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        buffer.put(input).rewind()
        return OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, HEIGHT.toLong(), WIDTH.toLong())).use { t ->
            session.run(mapOf(session.inputNames.first() to t)).use { result ->
                val out = (result[0] as OnnxTensor).floatBuffer
                FloatArray(out.remaining()).also { out.get(it) }
            }
        }
    }

    fun close() = session.close()

    private class Option(val label: String, val file: String, val backend: String, val extra: Map<String, String>)

    companion object {
        // портретный вход: телефон держат вертикально, а сети нужна картинка «головой вверх»
        const val WIDTH = 252
        const val HEIGHT = 336

        private val options = listOf(
            Option("NPU", "depth-npu.onnx", "libQnnHtp.so", mapOf("enable_htp_fp16_precision" to "0", "htp_performance_mode" to "sustained_high_performance")),
            Option("NPU FP16", "depth.onnx", "libQnnHtp.so", mapOf("enable_htp_fp16_precision" to "1")),
            Option("GPU", "depth.onnx", "libQnnGpu.so", emptyMap()),
        )

        fun open(context: Context, progress: (String) -> Unit): DepthNet {
            Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
            val env = OrtEnvironment.getEnvironment()
            val version = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
            val prefs = context.getSharedPreferences("net-$version", Context.MODE_PRIVATE)
            val assets = context.assets.list("").orEmpty().toSet()
            val bad = prefs.getStringSet("bad", emptySet()).orEmpty().toMutableSet()
            // приложение закрылось посреди пробы: этот вариант роняет драйвер, больше не трогаем
            prefs.getString("probing", null)?.let { bad.add(it) }
            prefs.edit().remove("probing").putStringSet("bad", bad).commit()

            val dir = File(context.filesDir, "net").apply { mkdirs() }
            fun extract(name: String): String {
                val file = File(dir, "$version-$name")
                if (!file.exists()) {
                    dir.listFiles()?.filter { !it.name.startsWith("$version-") }?.forEach { it.delete() }
                    val part = File(dir, "$version-$name.part")
                    context.assets.open(name).use { input -> part.outputStream().use { input.copyTo(it) } }
                    part.renameTo(file)
                }
                return file.absolutePath
            }

            fun cpu() = OrtSession.SessionOptions().use {
                it.setIntraOpNumThreads(4)
                env.createSession(extract("depth.onnx"), it)
            }

            fun accelerated(option: Option) = OrtSession.SessionOptions().use {
                it.addQnn(option.extra + ("backend_path" to option.backend))
                // без тихого отката: иначе «NPU» на деле мог бы считаться на CPU
                it.addConfigEntry("session.disable_cpu_ep_fallback", "1")
                env.createSession(extract(option.file), it)
            }

            val saved = prefs.getString("chosen", null)
            if (saved == "CPU") return DepthNet(cpu(), "CPU")
            options.firstOrNull { it.label == saved && it.label !in bad }?.let { option ->
                progress("загружается (${option.label})…")
                runCatching { return DepthNet(accelerated(option), option.label) }
            }

            progress("первый запуск, проверка (до пары минут)…")
            val probe = probe()
            val reference = DepthNet(cpu(), "CPU")
            val expected = reference.run(probe)
            for (option in options) {
                if (option.label in bad || option.file !in assets) continue
                progress("проверяю ${option.label}…")
                prefs.edit().putString("probing", option.label).commit()
                var candidate: DepthNet? = null
                try {
                    candidate = DepthNet(accelerated(option), option.label)
                    if (similarity(expected, candidate.run(probe)) > 0.98f) {
                        prefs.edit().remove("probing").putString("chosen", option.label).commit()
                        reference.close()
                        return candidate
                    }
                    candidate.close()
                } catch (e: Throwable) {
                    candidate?.close()
                }
                prefs.edit().remove("probing").commit()
            }
            prefs.edit().putString("chosen", "CPU").commit()
            return reference
        }

        /** Корреляция двух карт: сети важна форма, а не абсолютные числа. */
        private fun similarity(a: FloatArray, b: FloatArray): Float {
            val ma = a.average()
            val mb = b.average()
            var ab = 0.0
            var aa = 0.0
            var bb = 0.0
            for (i in a.indices) {
                ab += (a[i] - ma) * (b[i] - mb)
                aa += (a[i] - ma) * (a[i] - ma)
                bb += (b[i] - mb) * (b[i] - mb)
            }
            return (ab / sqrt(aa * bb + 1e-20)).toFloat()
        }

        private val MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val STD = floatArrayOf(0.229f, 0.224f, 0.225f)

        /** Нарисованная «комната» для сверки ускорителя с CPU. */
        private fun probe() = FloatArray(3 * WIDTH * HEIGHT) {
            val c = it / (WIDTH * HEIGHT)
            val x = it % WIDTH
            val y = it / WIDTH % HEIGHT
            val floor = if (y > HEIGHT * 2 / 3) 0.25f + 0.3f * ((x / 24 + y / 24) % 2) else 0.7f - 0.2f * x / WIDTH
            val box = if (x in 60..150 && y in 150..270) 0.15f * c else floor
            (box - MEAN[c]) / STD[c]
        }

        /** Камера даёт кадр «лёжа»: поворачиваем на 90° по часовой и сжимаем до входа сети. */
        fun prepare(image: Image): FloatArray {
            val out = FloatArray(3 * WIDTH * HEIGHT)
            val (yPlane, uPlane, vPlane) = image.planes
            val yBuffer = yPlane.buffer
            val uBuffer = uPlane.buffer
            val vBuffer = vPlane.buffer
            val area = WIDTH * HEIGHT
            for (j in 0 until HEIGHT) for (i in 0 until WIDTH) {
                val x = ((j + 0.5f) / HEIGHT * image.width).toInt().coerceIn(0, image.width - 1)
                val y = ((1f - (i + 0.5f) / WIDTH) * image.height).toInt().coerceIn(0, image.height - 1)
                val luma = (yBuffer.get(y * yPlane.rowStride + x * yPlane.pixelStride).toInt() and 255).toFloat()
                val cb = (uBuffer.get(y / 2 * uPlane.rowStride + x / 2 * uPlane.pixelStride).toInt() and 255) - 128
                val cr = (vBuffer.get(y / 2 * vPlane.rowStride + x / 2 * vPlane.pixelStride).toInt() and 255) - 128
                val at = j * WIDTH + i
                out[at] = (((luma + 1.402f * cr) / 255f).coerceIn(0f, 1f) - MEAN[0]) / STD[0]
                out[area + at] = (((luma - 0.344f * cb - 0.714f * cr) / 255f).coerceIn(0f, 1f) - MEAN[1]) / STD[1]
                out[2 * area + at] = (((luma + 1.772f * cb) / 255f).coerceIn(0f, 1f) - MEAN[2]) / STD[2]
            }
            return out
        }

        /**
         * Переносит выход сети в пиксели карты глубины. [corners] - где на кадре камеры (0..1)
         * лежат углы (0,0), (1,0), (0,1) карты глубины.
         */
        fun sample(output: FloatArray, corners: FloatArray, width: Int, height: Int) = FloatArray(width * height) {
            val a = (it % width + 0.5f) / width
            val b = (it / width + 0.5f) / height
            val x = corners[0] + a * (corners[2] - corners[0]) + b * (corners[4] - corners[0])
            val y = corners[1] + a * (corners[3] - corners[1]) + b * (corners[5] - corners[1])
            val u = ((1f - y) * WIDTH - 0.5f).coerceIn(0f, WIDTH - 1f)
            val v = (x * HEIGHT - 0.5f).coerceIn(0f, HEIGHT - 1f)
            val u0 = u.toInt()
            val v0 = v.toInt()
            val u1 = minOf(u0 + 1, WIDTH - 1)
            val v1 = minOf(v0 + 1, HEIGHT - 1)
            val tu = u - u0
            val tv = v - v0
            val top = output[v0 * WIDTH + u0] * (1 - tu) + output[v0 * WIDTH + u1] * tu
            val bottom = output[v1 * WIDTH + u0] * (1 - tu) + output[v1 * WIDTH + u1] * tu
            top * (1 - tv) + bottom * tv
        }
    }
}
