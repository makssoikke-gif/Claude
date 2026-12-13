package com.example.upscale

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.PowerManager
import android.system.Os
import java.io.File
import org.json.JSONArray
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

private const val TILE = 128
private const val PAD = 10
private const val CORE = TILE - 2 * PAD

/** Метка варианта, где неподдержанные NPU узлы досчитывает CPU. В параметры QNN не передаётся. */
private const val MIXED = "mixed"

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
    /** Сколько секунд заняла последняя загрузка модели; 0, если она уже была в памяти. */
    var loadSeconds = 0f
        private set

    init {
        Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
    }

    private fun extract(name: String): String {
        val file = File(context.cacheDir, name)
        context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        return file.absolutePath
    }

    private fun create(name: String, engine: Int, threads: Int, extra: Map<String, String> = emptyMap(),
        profile: String? = null, cache: File? = null): OrtSession {
        // готовый скомпилированный граф грузится за секунды, компиляция под NPU занимает минуту
        if (cache != null && cache.exists()) {
            try {
                return build(cache.absolutePath, name, engine, threads, extra, profile, null)
            } catch (e: Throwable) {
                cache.delete()
            }
        }
        val path = extract(name)
        if (cache != null) {
            try {
                return build(path, name, engine, threads, extra, profile, cache)
            } catch (e: Throwable) {
                // либо модель не идёт на NPU, либо не вышло записать кэш: пробуем без него
                cache.delete()
            }
        }
        return build(path, name, engine, threads, extra, profile, null)
    }

    private fun build(path: String, name: String, engine: Int, threads: Int, extra: Map<String, String>,
        profile: String?, save: File?): OrtSession =
        OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            // потоки не крутятся вхолостую: меньше нагрев
            o.addConfigEntry("session.intra_op.allow_spinning", "0")
            if (engine != CPU) {
                val options = mutableMapOf("backend_path" to if (engine == NPU) "libQnnHtp.so" else "libQnnGpu.so")
                if (engine == NPU) {
                    // по умолчанию FP16 включён; сжатой модели он не нужен, а чип может его не уметь
                    options["enable_htp_fp16_precision"] = if (name.endsWith("-npu.onnx")) "0" else "1"
                    options.putAll(extra - MIXED)
                }
                o.addQnn(options)
                // без тихого отката: иначе «NPU» мог бы на деле считаться на CPU
                if (MIXED !in extra) o.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            if (profile != null) o.enableProfiling(profile)
            if (save != null) {
                o.addConfigEntry("ep.context_enable", "1")
                o.addConfigEntry("ep.context_file_path", save.absolutePath)
                o.addConfigEntry("ep.context_embed_mode", "1")
            }
            env.createSession(path, o)
        }

    private val version get() = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    /** Файл скомпилированного графа. Кэш прошлых версий приложения удаляется. */
    private fun compiled(name: String, variant: Int): File {
        val dir = File(context.filesDir, "compiled").apply { mkdirs() }
        dir.listFiles()?.filter { !it.name.startsWith("$version-") }?.forEach { it.delete() }
        return File(dir, "$version-$variant-$name")
    }

    /** Для NPU сначала пробуем квантованную модель, затем обычную в FP16. */
    private fun candidates(model: String, engine: Int): List<String> {
        val quantized = model.removeSuffix(".onnx") + "-npu.onnx"
        val has = context.assets.list("")!!.contains(quantized)
        return if (engine == NPU && has) listOf(quantized, model) else listOf(model)
    }

    /** Пары (файл модели, (название настройки, параметры QNN)). */
    private fun attempts(model: String, engine: Int) = candidates(model, engine).flatMap { name ->
        val variants = if (engine == NPU && name.endsWith("-npu.onnx")) listOf(
            "" to mapOf("htp_performance_mode" to "sustained_high_performance"),
            " без режима мощности" to emptyMap(),
            " v69" to mapOf("htp_arch" to "69"),
            " v69, SoC 36" to mapOf("htp_arch" to "69", "soc_model" to "36"),
            // последним: часть узлов на CPU, в интерфейсе это видно как NPU+CPU
            " + CPU" to mapOf(MIXED to "1"),
        ) else listOf("" to emptyMap())
        variants.map { name to it }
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
        loadSeconds = 0f
        session?.let { if (loaded == key) return it }
        val started = System.currentTimeMillis()
        session?.close()
        session = null
        note = null
        var chosen: OrtSession? = null
        if (engine != CPU) {
            val variants = attempts(model, engine)
            // вариант, уже сверенный с CPU в этой версии: у тяжёлых моделей эталон считается долго
            val id = "$version/$model/$engine"
            val index = prefs.verified(id)
            val known = variants.getOrNull(index)
            fun cache(name: String, variant: Int) = if (engine == NPU) compiled(name, variant) else null
            fun label(variant: Pair<String, Pair<String, Map<String, String>>>) = ENGINES[engine] +
                (if (MIXED in variant.second.second) "+CPU" else "") + if (variant.first != model) " (INT8/16)" else " (FP16)"
            if (known != null) {
                prefs.probing = engine
                var s: OrtSession? = null
                try {
                    s = create(known.first, engine, threads, known.second.second, cache = cache(known.first, index))
                    infer(s, probe)
                    chosen = s
                    used = label(known)
                } catch (e: Throwable) {
                    s?.close()
                }
                prefs.probing = CPU
            }
            if (chosen == null) {
                val reference = create(model, CPU, threads).use { infer(it, probe) }
                prefs.probing = engine
                for ((i, variant) in variants.withIndex()) {
                    val (name, extra) = variant
                    var s: OrtSession? = null
                    try {
                        s = create(name, engine, threads, extra.second, cache = cache(name, i))
                        val diff = difference(reference, infer(s, probe))
                        if (diff < 0.04f) {
                            chosen = s
                            used = label(variant)
                            note = null
                            prefs.setVerified(id, i)
                            break
                        }
                        note = note ?: "${ENGINES[engine]}: результат расходится с CPU на ${"%.3f".format(diff)}"
                        s.close()
                    } catch (e: Throwable) {
                        s?.close()
                        note = note ?: "${ENGINES[engine]}: ${e.message?.take(300)}"
                    }
                }
                prefs.probing = CPU
            }
        }
        val result = chosen ?: create(model, CPU, threads).also { used = "CPU ×$threads" }
        session = result
        loaded = key
        loadSeconds = (System.currentTimeMillis() - started) / 1000f
        return result
    }

    /** Загружает модель заранее, чтобы первый снимок не ждал. true, если что-то пришлось грузить. */
    fun prepare(model: String): Boolean {
        if (loaded == "$model/${prefs.engine}/${prefs.threads}" && session != null) return false
        // гладкая картинка с деталями: на ней же сверяется NPU с CPU, если ещё не сверялся
        val probe = buffer()
        for (j in 0 until TILE) for (i in 0 until TILE) {
            val at = j * TILE + i
            val ring = if ((i - 64) * (i - 64) + (j - 64) * (j - 64) < 900) 0.3f else 0f
            probe.put(at, 0.2f + 0.5f * i / TILE + ring)
            probe.put(TILE * TILE + at, 0.2f + 0.5f * j / TILE)
            probe.put(2 * TILE * TILE + at, if ((i / 8 + j / 8) % 2 == 0) 0.35f else 0.6f)
        }
        open(model, probe)
        // не вышло на синтетике: пусть настоящий снимок проверит ещё раз, а не сидит на CPU
        if (prefs.engine != CPU && used.startsWith("CPU")) {
            session?.close()
            session = null
        }
        return true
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

    /** Проверки NPU без logcat: на месте ли библиотеки и грузятся ли они. */
    private fun npuCheck(report: (String) -> Unit) {
        report("\n--- Проверка NPU ---")
        val dir = File(context.applicationInfo.nativeLibraryDir)
        val libs = dir.list()?.filter { it.startsWith("libQnn") }?.sorted().orEmpty()
        report("Библиотеки в APK: " + if (libs.isEmpty()) "не распакованы" else libs.joinToString { it.removePrefix("lib").removeSuffix(".so") })
        for (lib in listOf("cdsprpc", "QnnSystem", "QnnHtp", "QnnHtpPrepare", "QnnHtpV69Stub")) {
            try {
                System.loadLibrary(lib)
                report("$lib: загружается")
            } catch (e: Throwable) {
                report("$lib: ${e.message?.take(200)}")
            }
        }
    }

    /** Прогоняет плитку с профилировщиком и считает, какие узлы достались CPU. */
    private fun placement(name: String, input: FloatBuffer, report: (String) -> Unit) {
        val prefix = File(context.cacheDir, "profile").absolutePath
        val file = create(name, NPU, 4, mapOf(MIXED to "1"), prefix).use { s ->
            infer(s, input)
            File(s.endProfiling())
        }
        val events = JSONArray(file.readText())
        file.delete()
        val nodes = (0 until events.length()).map { events.getJSONObject(it) }
            .filter { it.optString("cat") == "Node" && it.optString("name").endsWith("_kernel_time") }
        val (cpu, other) = nodes.partition { it.optJSONObject("args")?.optString("provider") == "CPUExecutionProvider" }
        report("на NPU частей графа: ${other.size}, узлов на CPU: ${cpu.size}, " +
            "время на CPU: ${cpu.sumOf { it.optLong("dur") } / 1000} мс")
        for ((op, list) in cpu.groupBy { it.optJSONObject("args")?.optString("op_name").orEmpty() }) {
            report("$op ×${list.size}: " + list.take(3).joinToString { it.optString("name").removeSuffix("_kernel_time") })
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
            for ((name, extra) in attempts(model, engine)) {
                val label = if (engine == CPU) "CPU ×$threads" else ENGINES[engine] + (if (name != model) " INT8/16" else " FP16") + extra.first
                try {
                    if (engine != CPU) prefs.probing = engine
                    create(name, engine, threads, extra.second).use { s ->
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
        val quantized = candidates(model, NPU).first()
        if (quantized != model) {
            report("\n--- Какие узлы не берёт NPU ---")
            try {
                prefs.probing = NPU
                placement(quantized, input, report)
            } catch (e: Throwable) {
                report("не удалось выяснить: ${e.message?.take(900)}")
            } finally {
                prefs.probing = CPU
            }
        }
        npuCheck(report)
    }
}
