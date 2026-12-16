package com.example.xszvideo

import android.content.ContentValues
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlin.math.roundToInt

class Options(
    val uri: Uri,
    val scale: Float,
    /** 0 быстро (без ИИ), 1 нормально, 2 медленно. */
    val quality: Int,
    val interpolate: Boolean,
    val hdr: Boolean,
    val anime: Boolean,
    val engine: Int,
    /** Только первые N секунд; 0 значит всё видео. */
    val limitSeconds: Int,
)

class Progress(val text: String, val fraction: Float, val done: Boolean = false, val result: Uri? = null, val error: String? = null)

object Sizes {
    const val MAX_SOURCE = 4096
    const val MAX_OUT_W = 8192
    const val MAX_OUT_H = 4608

    private fun alignment(): Pair<Int, Int> = try {
        val caps = Probe.encoders(MediaFormat.MIMETYPE_VIDEO_HEVC).first()
            .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities
        maxOf(2, caps.widthAlignment) to maxOf(2, caps.heightAlignment)
    } catch (e: Throwable) { 2 to 2 }

    /** Размер результата: кратен тому, что требует кодер. */
    fun output(width: Int, height: Int, scale: Float): Pair<Int, Int> {
        val (aw, ah) = alignment()
        fun fit(v: Int, a: Int) = maxOf(a, (v * scale / a).roundToInt() * a)
        return fit(width, aw) to fit(height, ah)
    }

    fun allowed(width: Int, height: Int, scale: Float): Boolean {
        val (w, h) = output(width, height, scale)
        val long = maxOf(w, h)
        val short = minOf(w, h)
        return long <= MAX_OUT_W && short <= MAX_OUT_H && Probe.encoderCheck(w, h, false) == null
    }
}

/** Весь путь одного видео: декодер, нейросети, кодер. Работает в вызывающем потоке. */
class Pipeline(
    private val context: Context,
    private val o: Options,
    private val cancelled: () -> Boolean,
    private val report: (Progress) -> Unit,
) {
    private val prefs = Prefs(context)
    private val nn = Nn(context, prefs)

    private fun name(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) return it.getString(0).substringBeforeLast('.')
        }
        return "video"
    }

    fun run(): Uri {
        val info = Probe.read(context, o.uri)
        require(maxOf(info.width, info.height) <= Sizes.MAX_SOURCE) { "Исходник больше 4K (${info.width}x${info.height})" }
        require(!info.hdrSource) { "Исходник уже в HDR (HLG или PQ). Эта версия работает только с SDR-видео" }
        require(Sizes.allowed(info.width, info.height, o.scale)) { "Результат получится больше 8K" }
        val limitUs = o.limitSeconds * 1_000_000L
        val outFps = info.fps * if (o.interpolate) 2f else 1f
        val total = run {
            val seconds = if (info.durationUs > 0) info.durationUs / 1e6f else 0f
            val cut = if (o.limitSeconds > 0) minOf(seconds, o.limitSeconds.toFloat()) else seconds
            maxOf(1, (cut * info.fps).roundToInt())
        }

        // сначала сети: первая загрузка на NPU может занять минуты, и лучше узнать об ошибке до кодирования
        val useAi = o.quality > 0
        val srModel = when {
            o.quality == 2 && nn.has("nomosweb") -> "nomosweb"
            o.quality >= 1 && o.anime && nn.has("animevideov3") -> "animevideov3"
            else -> "general-dn50"
        }
        val firstSize = Sizes.output(info.width, info.height, o.scale)
        Probe.encoderCheck(firstSize.first, firstSize.second, false)?.let {
            throw IllegalArgumentException("Кодер телефона не берёт HEVC ${firstSize.first}x${firstSize.second}. Измени увеличение.\n$it")
        }
        val sr: Sr? = if (useAi) {
            require(nn.has(srModel)) { "В этой сборке нет модели $srModel" }
            report(Progress("Готовлю нейросеть апскейла ($srModel). Первый запуск на NPU может занять несколько минут", 0f))
            Sr(nn, srModel).also { it.prepare(o.engine) }
        } else null
        val interp: Interp? = if (o.interpolate) {
            require(nn.has(Interp.MODEL)) { "В этой сборке нет модели кадров (RIFE)" }
            report(Progress("Готовлю нейросеть кадров. Первый запуск на NPU может занять несколько минут", 0f))
            Interp(nn).also { it.prepare(o.engine) }
        } else null
        val hdrAi: HdrAi? = if (o.hdr) {
            require(nn.has(HdrAi.MODEL)) { "В этой сборке нет модели HDR (ExpandNet)" }
            Probe.encoderCheck(firstSize.first, firstSize.second, true)?.let {
                throw IllegalArgumentException("HDR недоступен: кодер не берёт HEVC 10 бит ${firstSize.first}x${firstSize.second}.\n$it")
            }
            report(Progress("Готовлю нейросеть HDR. Первый запуск на NPU может занять несколько минут", 0f))
            HdrAi(nn).also { it.prepare(o.engine) }
        } else null
        val engines = nn.log.joinToString("\n")

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "${name(o.uri)}_xsz_${"%.1f".format(o.scale).removeSuffix(".0")}x.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/XSZ Video")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("не удалось создать файл в Movies")
        var ok = false
        var decoder: Decoder? = null
        var encoder: Encoder? = null
        var mux: Mux? = null
        var srcPool: FramePool? = null
        var outPool: FramePool? = null
        try {
            resolver.openFileDescriptor(target, "rw")!!.use { pfd ->
                var audioFormat: MediaFormat? = null
                if (info.hasAudio) {
                    val ex = MediaExtractor()
                    try {
                        ex.setDataSource(context, o.uri, null)
                        for (i in 0 until ex.trackCount) {
                            val f = ex.getTrackFormat(i)
                            if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) { audioFormat = f; break }
                        }
                    } finally { ex.release() }
                }
                mux = Mux(pfd.fileDescriptor, info.rotation, audioFormat)
                decoder = Decoder(context, o.uri, limitUs)

                val timer = System.nanoTime()
                var index = 0
                var prevUp: RgbImage? = null
                var prevLow: FloatArray? = null
                var prevGain: Gain? = null
                var prevPts = 0L
                var outW = 0
                var outH = 0
                var cutScenes = 0

                fun status(text: String, within: Float) {
                    val frames = index + within
                    val fraction = (frames / total).coerceIn(0f, 0.999f)
                    val elapsed = (System.nanoTime() - timer) / 1e9
                    val eta = if (frames >= 0.05f) (elapsed / frames * (total - frames)).toLong() else -1L
                    report(Progress("$text\nКадр ${index + 1} из ~$total" + (if (eta >= 0) ", осталось ${duration(eta)}" else "") + "\n\n" + nn.log.joinToString("\n"), fraction))
                }

                fun emit(image: RgbImage, pts: Long, gain: Gain?) {
                    encoder!!.frame(pts) { target ->
                        if (gain != null) Convert.rgbToP010(image, gain.data, gain.w, gain.h, target)
                        else Convert.rgbToYuv8(image, target)
                    }
                }

                while (true) {
                    if (cancelled()) throw CancelledException()
                    val frame = decoder!!.next { w, h ->
                        if (srcPool == null) srcPool = FramePool(w, h)
                        srcPool!!.get()
                    } ?: break
                    val (src, pts) = frame
                    if (encoder == null) {
                        val (w, h) = Sizes.output(src.width, src.height, o.scale)
                        outW = w; outH = h
                        outPool = FramePool(w, h)
                        encoder = Encoder(w, h, outFps, o.hdr, mux!!)
                        nn.log.add("Кодер: ${encoder!!.name}, ${w}x$h, ${"%.1f".format(outFps)} к/с" + if (o.hdr) (if (encoder!!.tenBit) ", HDR10 10 бит" else ", HDR (PQ) только в 8 бит: кодер телефона не берёт 10 бит, возможны полосы в градиентах") else "")
                    }
                    val low = interp?.lowres(src)

                    val up: RgbImage
                    if (outW == src.width && outH == src.height && sr == null) {
                        up = outPool!!.get()
                        val from = src.mem.view()
                        from.position(0); from.limit(src.width * src.height * 3)
                        up.mem.view().put(from)
                    } else {
                        up = outPool!!.get()
                        if (sr != null) {
                            sr.run(src, up, cancelled) { done, tiles -> status("Апскейл ${sr.label}: плитки $done/$tiles", done.toFloat() / tiles) }
                        } else {
                            status("Быстрый апскейл (Lanczos)", 0.5f)
                            Resizer.frame(src, up)
                        }
                    }
                    srcPool!!.put(src)
                    val gain = hdrAi?.let { status("HDR (${it.label})", 0.9f); it.analyze(up) }

                    val before = prevUp
                    if (before != null) {
                        emit(before, prevPts, prevGain)
                        if (interp != null) {
                            val mid = outPool!!.get()
                            try {
                                status("Промежуточный кадр (${interp.label})", 0.95f)
                                val l0 = prevLow!!
                                if (interp.isCut(l0, low!!)) {
                                    cutScenes++
                                    // смена сцены: вместо двоения повторяем предыдущий кадр
                                    emit(before, (prevPts + pts) / 2, prevGain)
                                } else {
                                    interp.mid(before, up, interp.flow(l0, low), mid)
                                    emit(mid, (prevPts + pts) / 2, if (gain != null && prevGain != null) hdrAi!!.average(prevGain!!, gain) else null)
                                }
                            } finally { outPool!!.put(mid) }
                        }
                        outPool!!.put(before)
                    }
                    prevUp = up; prevLow = low; prevGain = gain; prevPts = pts
                    index++
                }
                // последний кадр
                if (prevUp != null) {
                    emit(prevUp!!, prevPts, prevGain)
                    outPool!!.put(prevUp)
                }
                if (encoder == null) error("в видео не нашлось ни одного кадра")
                encoder!!.finish()
                report(Progress("Копирую звук", 0.995f))
                mux!!.copyAudio(context, o.uri, limitUs)
                if (cutScenes > 0) nn.log.add("Смен сцены без интерполяции: $cutScenes")
            }
            ok = true
        } finally {
            runCatching { sr?.close() }
            runCatching { encoder?.release() }
            runCatching { decoder?.close() }
            runCatching { mux?.finish() }
            runCatching { srcPool?.close() }
            runCatching { outPool?.close() }
            nn.closeAll()
            if (ok) {
                resolver.update(target, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            } else {
                runCatching { resolver.delete(target, null, null) }
            }
        }
        lastLog = nn.log.joinToString("\n")
        return target
    }

    var lastLog = ""
        private set

    companion object {
        fun duration(seconds: Long): String {
            val h = seconds / 3600
            val m = seconds % 3600 / 60
            val s = seconds % 60
            return if (h > 0) "${h} ч ${m} мин" else if (m > 0) "${m} мин ${s} с" else "${s} с"
        }
    }
}
