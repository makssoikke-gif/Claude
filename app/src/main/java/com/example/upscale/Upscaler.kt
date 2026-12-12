package com.example.upscale

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.system.Os
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

private const val TILE = 128
private const val PAD = 10
private const val CORE = TILE - 2 * PAD

const val CPU = 0
const val GPU = 1
const val NPU = 2
val ENGINES = listOf("CPU", "GPU", "NPU")

/** Вызывать из одного потока. Сессия держится открытой между снимками. */
class Upscaler(private val context: Context) {
    private val env = OrtEnvironment.getEnvironment()
    private val prefs = Prefs(context)
    private var session: OrtSession? = null
    private var loaded = ""

    /** Чем реально считался последний кадр и почему, если не тем, что выбрано. */
    var used = "CPU"
        private set
    var note: String? = null
        private set

    init {
        Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
    }

    private fun extract(name: String): String {
        val file = File(context.cacheDir, name)
        context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return file.absolutePath
    }

    private fun create(name: String, engine: Int, threads: Int, verbose: Boolean = false): OrtSession {
        val path = extract(name)
        return OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            if (verbose) o.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_VERBOSE)
            // потоки не крутятся вхолостую: меньше нагрев
            o.addConfigEntry("session.intra_op.allow_spinning", "0")
            if (engine != CPU) {
                val options = mutableMapOf("backend_path" to if (engine == NPU) "libQnnHtp.so" else "libQnnGpu.so")
                if (engine == NPU) {
                    options["htp_performance_mode"] = "sustained_high_performance"
                    options["enable_htp_fp16_precision"] = "1"
                }
                o.addQnn(options)
                // без тихого отката: иначе «NPU» мог бы на деле считаться на CPU
                o.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            env.createSession(path, o)
        }
    }

    /** Для NPU сначала пробуем квантованную модель, затем обычную в FP16. */
    private fun candidates(model: String, engine: Int): List<String> {
        val quantized = model.removeSuffix(".onnx") + "-npu.onnx"
        val has = context.assets.list("")!!.contains(quantized)
        return if (engine == NPU && has) listOf(quantized, model) else listOf(model)
    }

    private fun infer(s: OrtSession, input: FloatBuffer): FloatArray {
        input.rewind()
        return OnnxTensor.createTensor(env, input, longArrayOf(1, 3, TILE.toLong(), TILE.toLong())).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r ->
                val buf = (r[0] as OnnxTensor).floatBuffer
                FloatArray(buf.remaining()).also { buf.get(it) }
            }
        }
    }

    private fun difference(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += abs(a[i].coerceIn(0f, 1f) - b[i].coerceIn(0f, 1f))
        return sum / a.size
    }

    /** Открывает сессию на выбранном процессоре и сверяет первую плитку с CPU. */
    private fun open(model: String, probe: FloatBuffer): OrtSession {
        val engine = prefs.engine
        val threads = prefs.threads
        val key = "$model/$engine/$threads"
        session?.let { if (loaded == key) return it }
        session?.close()
        session = null
        note = null
        var chosen: OrtSession? = null
        if (engine != CPU) {
            val reference = create(model, CPU, threads).use { infer(it, probe) }
            prefs.probing = engine
            for (name in candidates(model, engine)) {
                var s: OrtSession? = null
                try {
                    s = create(name, engine, threads)
                    val diff = difference(reference, infer(s, probe))
                    if (diff < 0.04f) {
                        chosen = s
                        used = ENGINES[engine] + if (name != model) " (INT8/16)" else " (FP16)"
                        note = null
                        break
                    }
                    note = "${ENGINES[engine]}: результат расходится с CPU на ${"%.3f".format(diff)}"
                    s.close()
                } catch (e: Throwable) {
                    s?.close()
                    note = "${ENGINES[engine]}: ${e.message?.take(300)}"
                }
            }
            prefs.probing = CPU
        }
        val result = chosen ?: create(model, CPU, threads).also { used = "CPU ×$threads" }
        session = result
        loaded = key
        return result
    }

    private fun fill(input: FloatBuffer, px: IntArray, w: Int, h: Int, x: Int, y: Int) {
        for (j in 0 until TILE) for (i in 0 until TILE) {
            val p = px[(y - PAD + j).coerceIn(0, h - 1) * w + (x - PAD + i).coerceIn(0, w - 1)]
            val at = j * TILE + i
            input.put(at, (p shr 16 and 255) / 255f)
            input.put(TILE * TILE + at, (p shr 8 and 255) / 255f)
            input.put(2 * TILE * TILE + at, (p and 255) / 255f)
        }
    }

    private fun buffer() = ByteBuffer.allocateDirect(3 * TILE * TILE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** Паузы между плитками, если Android сообщает о перегреве. */
    private fun cool() {
        val status = context.getSystemService(PowerManager::class.java).currentThermalStatus
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) Thread.sleep(700)
        else if (status >= PowerManager.THERMAL_STATUS_MODERATE) Thread.sleep(80)
    }

    fun run(src: Bitmap, model: String, progress: (Int) -> Unit): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h).also { src.getPixels(it, 0, w, 0, 0, w, h) }
        var out: Bitmap? = null
        val input = buffer()
        fill(input, px, w, h, 0, 0)
        val s = open(model, input)
        val total = ((w + CORE - 1) / CORE) * ((h + CORE - 1) / CORE)
        var n = 0
        for (y in 0 until h step CORE) for (x in 0 until w step CORE) {
            cool()
            fill(input, px, w, h, x, y)
            val data = infer(s, input)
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

    /** Повторяет запуск NPU с подробным логом и достаёт из logcat строки своего процесса. */
    private fun npuLog(name: String, report: (String) -> Unit) {
        try {
            prefs.probing = NPU
            val mark = "npu-log-${System.nanoTime()}"
            Log.i("Upscale", mark)
            try {
                create(name, NPU, 4, verbose = true).close()
                return // запустился, лог не нужен
            } catch (e: Throwable) {
                Log.i("Upscale", "NPU failed")
            }
            Thread.sleep(500)
            val process = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "brief", "--pid=${android.os.Process.myPid()}"))
            val lines = process.inputStream.bufferedReader().readLines()
            val start = lines.indexOfLast { it.contains(mark) }
            val wanted = Regex("(?i)qnn|htp|cdsp|adsp|fastrpc|remote_handle|skel|dlopen|linker")
            val bad = Regex("(?i)fail|error|unable|cannot|can't|not found|not support|unsupported|denied|invalid|^[EW]/")
            val found = lines.drop(start + 1).filter { wanted.containsMatchIn(it) && bad.containsMatchIn(it) }
                .map { it.take(300) }.distinct()
            report("\n--- Лог NPU ($name) ---")
            if (found.isEmpty()) report("Подходящих строк нет, всего строк в логе: ${lines.size - start - 1}")
            else found.take(40).forEach(report)
        } catch (e: Throwable) {
            report("Лог NPU не получен: ${e.message}")
        } finally {
            prefs.probing = CPU
        }
    }

    /** Замер одной плитки на всех вариантах для выбранной модели. */
    fun benchmark(model: String, report: (String) -> Unit) {
        session?.close()
        session = null
        loaded = ""
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE
        val hexagon = listOf("/vendor/lib/rfsa/adsp", "/vendor/lib64").flatMap { File(it).list()?.toList().orEmpty() }
            .mapNotNull { Regex("(?i)(?:QnnHtp|snpeHtp)V(\\d+)").find(it)?.groupValues?.get(1) }.distinct()
        report("SoC: $soc, Android ${Build.VERSION.RELEASE}")
        report("Hexagon: " + if (hexagon.isEmpty()) "не определяется" else hexagon.joinToString { "v$it" })
        report("Модель: $model, плитка 128×128\n")
        val random = java.util.Random(1)
        val px = IntArray(TILE * TILE) { i ->
            val v = ((i % TILE) + i / TILE + random.nextInt(24)).coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or ((255 - v) shl 8) or (v / 2)
        }
        val input = buffer()
        fill(input, px, TILE, TILE, PAD, PAD)
        var reference: FloatArray? = null
        val variants = listOf(CPU to 4, CPU to 6, CPU to 7, GPU to 4, NPU to 4)
        for ((engine, threads) in variants) {
            val names = candidates(model, engine)
            for (name in names) {
                val label = if (engine == CPU) "CPU ×$threads" else ENGINES[engine] + if (name != model) " INT8/16" else " FP16"
                try {
                    if (engine != CPU) prefs.probing = engine
                    create(name, engine, threads).use { s ->
                        var output = infer(s, input) // прогрев
                        val start = System.nanoTime()
                        repeat(3) { output = infer(s, input) }
                        val ms = (System.nanoTime() - start) / 3_000_000
                        val ref = reference ?: output.also { reference = it }
                        report("$label: $ms мс, расхождение ${"%.3f".format(difference(ref, output))}")
                    }
                } catch (e: Throwable) {
                    report("$label: не работает (${e.message?.take(600)})")
                } finally {
                    prefs.probing = CPU
                }
                cool()
            }
        }
        report("\nРасхождение больше 0.040 означает брак, такой вариант не используется.")
        npuLog(candidates(model, NPU).first(), report)
    }
}
