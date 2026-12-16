package com.example.xszvideo

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.PowerManager
import android.system.Os
import java.io.File
import java.nio.FloatBuffer

const val CPU = 0
const val GPU = 1
const val NPU = 2
val ENGINES = listOf("CPU", "GPU", "NPU")

/** Метка варианта, где неподдержанные NPU узлы досчитывает CPU. В параметры QNN не передаётся. */
private const val MIXED = "mixed"

class Prefs(context: Context) {
    private val p = context.getSharedPreferences("xsz", Context.MODE_PRIVATE)
    var engine: Int get() = p.getInt("engine", NPU); set(v) { p.edit().putInt("engine", v).apply() }
    /** Какой процессор пробовался, когда приложение в последний раз упало: CPU значит «ничего не пробовалось». */
    var probing: Int get() = p.getInt("probing", CPU); set(v) { p.edit().putInt("probing", v).commit() }
    fun verified(id: String) = p.getInt("ok/$id", -1)
    fun setVerified(id: String, index: Int) = p.edit().putInt("ok/$id", index).apply()
    var scale: Float get() = p.getFloat("scale", 2f); set(v) { p.edit().putFloat("scale", v).apply() }
    var quality: Int get() = p.getInt("quality", 1); set(v) { p.edit().putInt("quality", v).apply() }
    var interpolate: Boolean get() = p.getBoolean("fps", false); set(v) { p.edit().putBoolean("fps", v).apply() }
    var hdr: Boolean get() = p.getBoolean("hdr", false); set(v) { p.edit().putBoolean("hdr", v).apply() }
    var anime: Boolean get() = p.getBoolean("anime", false); set(v) { p.edit().putBoolean("anime", v).apply() }
}

/** Что именно сверять с CPU и как: у каждой сети свой выход. */
class Spec(
    val model: String,
    val shape: LongArray,
    val probe: FloatBuffer,
    /** Среднее расхождение с CPU, выше которого вариант считается бракованным. */
    val tolerance: Float,
    val difference: (FloatBuffer, FloatBuffer) -> Float,
)

/** Открытая сессия вместе с описанием того, на чём она реально считает. */
class Net(private val env: OrtEnvironment, private val session: OrtSession, val shape: LongArray, val label: String) :
    AutoCloseable {
    /** Прогон; результат валиден только внутри block. */
    fun <T> run(input: FloatBuffer, block: (FloatBuffer) -> T): T {
        input.rewind()
        return OnnxTensor.createTensor(env, input, shape).use { t ->
            session.run(mapOf(session.inputNames.first() to t)).use { r ->
                block((r[0] as OnnxTensor).floatBuffer)
            }
        }
    }

    override fun close() = session.close()
}

/** Подбор процессора для сети: NPU, затем GPU или CPU, с проверкой результата. Вызывать из одного потока. */
class Nn(private val context: Context, private val prefs: Prefs) {
    private val env = OrtEnvironment.getEnvironment()
    private val open = HashMap<String, Net>()
    val log = ArrayList<String>()

    init {
        Os.setenv("ADSP_LIBRARY_PATH", context.applicationInfo.nativeLibraryDir, true)
    }

    private val assets by lazy { context.assets.list("")!!.toSet() }
    fun has(model: String) = "$model.onnx" in assets

    private fun extract(name: String): String {
        val file = File(context.cacheDir, "$version-$name")
        if (!file.exists() || file.length() == 0L) {
            context.cacheDir.listFiles()?.filter { it.name.endsWith(".onnx") && !it.name.startsWith("$version-") }?.forEach { it.delete() }
            context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        return file.absolutePath
    }

    private fun build(path: String, quantized: Boolean, engine: Int, threads: Int, extra: Map<String, String>,
        save: File?): OrtSession =
        OrtSession.SessionOptions().use { o ->
            o.setIntraOpNumThreads(threads)
            o.addConfigEntry("session.intra_op.allow_spinning", "0")
            if (engine != CPU) {
                val options = mutableMapOf("backend_path" to if (engine == NPU) "libQnnHtp.so" else "libQnnGpu.so")
                if (engine == NPU) {
                    // сжатой модели FP16 не нужен, а обычная без него не пойдёт
                    options["enable_htp_fp16_precision"] = if (quantized) "0" else "1"
                    options.putAll(extra - MIXED)
                }
                o.addQnn(options)
                // без тихого отката: иначе «NPU» мог бы на деле считаться на CPU
                if (MIXED !in extra) o.addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            if (save != null) {
                o.addConfigEntry("ep.context_enable", "1")
                o.addConfigEntry("ep.context_file_path", save.absolutePath)
                o.addConfigEntry("ep.context_embed_mode", "1")
            }
            env.createSession(path, o)
        }

    private fun create(name: String, engine: Int, threads: Int, extra: Map<String, String> = emptyMap(),
        cache: File? = null): OrtSession {
        val quantized = name.endsWith("-npu.onnx")
        // готовый скомпилированный граф грузится за секунды, компиляция под NPU занимает минуты
        if (cache != null && cache.exists()) {
            try { return build(cache.absolutePath, quantized, engine, threads, extra, null) } catch (e: Throwable) { cache.delete() }
        }
        val path = extract(name)
        if (cache != null) {
            try { return build(path, quantized, engine, threads, extra, cache) } catch (e: Throwable) { cache.delete() }
        }
        return build(path, quantized, engine, threads, extra, null)
    }

    private val version get() = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    private fun compiled(name: String, variant: Int): File {
        val dir = File(context.filesDir, "compiled").apply { mkdirs() }
        dir.listFiles()?.filter { !it.name.startsWith("$version-") }?.forEach { it.delete() }
        return File(dir, "$version-$variant-$name")
    }

    private fun attempts(model: String, engine: Int): List<Pair<String, Pair<String, Map<String, String>>>> {
        val quantized = "$model-npu.onnx"
        val files = if (engine == NPU && quantized in assets) listOf(quantized, "$model.onnx") else listOf("$model.onnx")
        return files.flatMap { name ->
            val variants = if (engine == NPU && name.endsWith("-npu.onnx")) listOf(
                "" to mapOf("htp_performance_mode" to "sustained_high_performance"),
                " без режима мощности" to emptyMap(),
                " v69" to mapOf("htp_arch" to "69"),
                " v69, SoC 36" to mapOf("htp_arch" to "69", "soc_model" to "36"),
                " + CPU" to mapOf(MIXED to "1"),
            ) else if (engine == NPU) {
                // FP16 на Hexagon включается только вместе с архитектурой и SoC
                val (arch, soc) = hexagon()
                val base = mapOf("htp_arch" to arch, "soc_model" to soc)
                listOf(
                    "" to (base + ("htp_performance_mode" to "sustained_high_performance")),
                    " без режима мощности" to base,
                    " + CPU" to (base + (MIXED to "1")),
                )
            } else listOf("" to emptyMap())
            variants.map { name to it }
        }
    }

    /** Архитектура Hexagon и номер SoC для QNN по модели чипа; по умолчанию v69 (Snapdragon 8 Gen 1). */
    private fun hexagon(): Pair<String, String> {
        val soc = if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL.uppercase() else ""
        return when (soc) {
            "SM8475" -> "69" to "42"
            "SM8550" -> "73" to "43"
            "SM8650" -> "75" to "57"
            "SM8750" -> "79" to "69"
            else -> "69" to "36"
        }
    }

    private fun copy(b: FloatBuffer): FloatBuffer {
        val out = java.nio.ByteBuffer.allocateDirect(b.remaining() * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
        out.put(b.duplicate()); out.rewind(); return out
    }

    private fun probeRun(s: OrtSession, spec: Spec): FloatBuffer {
        spec.probe.rewind()
        return OnnxTensor.createTensor(env, spec.probe, spec.shape).use { t ->
            s.run(mapOf(s.inputNames.first() to t)).use { r -> copy((r[0] as OnnxTensor).floatBuffer) }
        }
    }

    /** Открывает сеть на нужном процессоре. Повторный вызов с тем же ключом возвращает уже открытую. */
    fun open(spec: Spec, what: String, wanted: Int): Net {
        val threads = Par.threads.coerceAtMost(6)
        val key = "${spec.model}/$wanted"
        open[key]?.let { return it }
        val label = StringBuilder()
        var chosen: OrtSession? = null
        var used = "CPU ×$threads"
        var note: String? = null
        if (wanted != CPU) {
            val variants = attempts(spec.model, wanted)
            val id = "$version/${spec.model}/$wanted"
            val index = prefs.verified(id)
            fun cache(name: String, variant: Int) = if (wanted == NPU) compiled(name, variant) else null
            fun describe(v: Pair<String, Pair<String, Map<String, String>>>) = ENGINES[wanted] +
                (if (MIXED in v.second.second) "+CPU" else "") + if (v.first.endsWith("-npu.onnx")) " (INT8/16)" else " (FP16)"
            val known = variants.getOrNull(index)
            if (known != null) {
                prefs.probing = wanted
                var s: OrtSession? = null
                try {
                    s = create(known.first, wanted, threads, known.second.second, cache(known.first, index))
                    probeRun(s, spec)
                    chosen = s
                    used = describe(known)
                } catch (e: Throwable) { s?.close() }
                prefs.probing = CPU
            }
            if (chosen == null) {
                val reference = create("${spec.model}.onnx", CPU, threads).use { probeRun(it, spec) }
                prefs.probing = wanted
                for ((i, v) in variants.withIndex()) {
                    var s: OrtSession? = null
                    try {
                        s = create(v.first, wanted, threads, v.second.second, cache(v.first, i))
                        val diff = spec.difference(reference, probeRun(s, spec))
                        if (diff < spec.tolerance) {
                            chosen = s
                            used = describe(v)
                            prefs.setVerified(id, i)
                            break
                        }
                        note = note ?: "${ENGINES[wanted]}: результат расходится с CPU на ${"%.3f".format(diff)}"
                        s.close()
                    } catch (e: Throwable) {
                        s?.close()
                        note = note ?: "${ENGINES[wanted]}: ${e.message?.take(200)}"
                    }
                }
                prefs.probing = CPU
            }
        }
        val session = chosen ?: create("${spec.model}.onnx", CPU, threads)
        label.append(used)
        log.add("$what: $used" + (if (chosen == null && note != null) " (откат: $note)" else ""))
        return Net(env, session, spec.shape, used).also { open[key] = it }
    }

    fun closeAll() {
        open.values.forEach { runCatching { it.close() } }
        open.clear()
    }

    /** Паузы, если Android сообщает о перегреве. */
    fun cool() {
        val status = context.getSystemService(PowerManager::class.java).currentThermalStatus
        if (status >= PowerManager.THERMAL_STATUS_SEVERE) Thread.sleep(700)
        else if (status >= PowerManager.THERMAL_STATUS_MODERATE) Thread.sleep(80)
    }
}
