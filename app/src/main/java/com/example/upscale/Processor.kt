package com.example.upscale

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/** Очередь: сначала мгновенно сохраняет снимок, потом в фоне делает AI-версию. */
@SuppressLint("StaticFieldLeak") // только applicationContext
object Processor {
    private val io = Executors.newSingleThreadExecutor()
    // приоритет чуть ниже обычного, чтобы оболочка не подтормаживала
    private val ai = Executors.newSingleThreadExecutor { task ->
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 2)
            task.run()
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private var upscaler: Upscaler? = null

    var pending = 0
        private set
    var percent = 0
        private set
    var last: Uri? = null
        private set
    var error: String? = null
        private set
    var info: String? = null
        private set
    var busyText: String? = null
        private set
    var listener: (() -> Unit)? = null
    var preparing = false
        private set

    /** Вызывать из главного потока: грузит модель в фоне до первого снимка. */
    fun prepare(context: Context) {
        val app = context.applicationContext
        if (preparing || pending > 0) return
        val model = Prefs(app).modelFile
        preparing = true
        ai.execute {
            try {
                val u = engine(app)
                update { if (pending == 0) info = "Готовлю модель…" }
                val loaded = u.prepare(model)
                update {
                    if (pending == 0) info = if (loaded && u.loadSeconds > 0) "Модель готова за ${"%.1f".format(u.loadSeconds)} с · ${u.used}" else null
                }
            } catch (e: Throwable) {
                update { if (pending == 0) info = null }
            } finally {
                update { preparing = false }
            }
        }
    }

    private fun engine(app: Context) = upscaler ?: Upscaler(app).also { upscaler = it }

    fun benchmark(context: Context, report: (String) -> Unit) {
        val app = context.applicationContext
        ai.execute {
            try {
                engine(app).benchmark(Prefs(app).modelFile) { line -> main.post { report(line) } }
            } catch (e: Throwable) {
                main.post { report("Ошибка замера: ${e.message}") }
            }
            main.post { report("Замер окончен.") }
        }
    }

    private fun update(block: () -> Unit) {
        main.post { block(); listener?.invoke() }
    }

    /** Вызывать из главного потока. crop: во сколько раз вырезать центр. */
    fun add(context: Context, jpeg: ByteArray, crop: Float, keepOriginal: Boolean, realSide: Int = 0, aspect: Float = 0f) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val model = prefs.modelFile
        // настройка задаёт только верхний предел: выше реального разрешения не поднимаемся
        val side = if (realSide > 0) minOf(prefs.side, maxOf(realSide, 64)) else prefs.side
        val look = Look(prefs)
        val chroma = prefs.chroma
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        pending++
        error = null
        listener?.invoke()
        io.execute {
            var original: Uri? = null
            try {
                // без кропа пишем исходные байты, чтобы не терять качество и EXIF
                original = save(app, "$name.jpg") { out ->
                    if (crop <= 1.01f && aspect == 0f) out.write(jpeg)
                    else decode(jpeg, crop, 8192, aspect).compress(Bitmap.CompressFormat.JPEG, 97, out)
                }
                update { last = original }
            } catch (e: Throwable) {
                update { error = "Не удалось сохранить: ${e.message}" }
            }
            ai.execute {
                try {
                    val input = denoise(decode(jpeg, crop, side, aspect), Chroma.strength(chroma, iso(jpeg)))
                    val u = engine(app)
                    val start = System.currentTimeMillis()
                    val inputSize = "${input.width}×${input.height}"
                    var result = look.apply(u.run(input, model) { p -> update { percent = p } })
                    // маленький результат плавно растягиваем, чтобы просмотрщик не показывал квадраты
                    val long = maxOf(result.width, result.height)
                    if (long < 2048) {
                        val k = 2048f / long
                        result = Bitmap.createScaledBitmap(result, (result.width * k).toInt(), (result.height * k).toInt(), true)
                    }
                    if (prefs.watermark) result = Watermark.stamp(result)
                    val uri = save(app, "${name}_AI.jpg") { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    result.recycle()
                    val seconds = "%.1f".format((System.currentTimeMillis() - start) / 1000f)
                    val load = if (u.loadSeconds > 0) " (загрузка модели ${"%.1f".format(u.loadSeconds)} с)" else ""
                    update { info = "Готово за $seconds с$load · ${u.used} · вход $inputSize" + (u.note?.let { "\n$it" } ?: "") }
                    val saved = original
                    if (!keepOriginal && saved != null) app.contentResolver.delete(saved, null, null)
                    update { last = uri }
                } catch (e: Throwable) {
                    update { error = "AI не сработал: ${e.message}" }
                } finally {
                    update { pending--; percent = 0 }
                }
            }
        }
    }

    /** Серия: склейка кадров, затем по желанию AI. */
    fun addBurst(context: Context, jpegs: List<ByteArray>, crop: Float, useAi: Boolean, keepOriginal: Boolean, realSide: Int, aspect: Float = 0f) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val model = prefs.modelFile
        val cap = prefs.side
        val chroma = prefs.chroma
        val look = Look(prefs)
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        pending++
        error = null
        listener?.invoke()
        ai.execute {
            try {
                val start = System.currentTimeMillis()
                if (keepOriginal) {
                    val uri = save(app, "$name.jpg") { out ->
                        if (crop <= 1.01f && aspect == 0f) out.write(jpegs[0])
                        else decode(jpegs[0], crop, 8192, aspect).compress(Bitmap.CompressFormat.JPEG, 97, out)
                    }
                    update { last = uri }
                }
                val fused = look.apply(denoise(fuse(jpegs, crop, aspect), Chroma.strength(chroma, iso(jpegs[0]))))
                var result = fused
                var how = "серия ${jpegs.size}"
                if (useAi) {
                    // склейка восстанавливает часть деталей, поэтому вход можно взять чуть больше одиночного
                    val side = if (realSide > 0) minOf(cap, maxOf(realSide * 3 / 2, 64)) else cap
                    val k = minOf(1f, side.toFloat() / maxOf(fused.width, fused.height))
                    val input = Bitmap.createScaledBitmap(fused, (fused.width * k).toInt(), (fused.height * k).toInt(), true)
                    val u = engine(app)
                    result = u.run(input, model) { percentNow -> update { percent = percentNow } }
                    how += " · ${u.used} · вход ${input.width}×${input.height}"
                }
                val suffix = if (useAi) "_AI" else "_SERIES"
                if (prefs.watermark) result = Watermark.stamp(result)
                val uri = save(app, "$name$suffix.jpg") { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                val seconds = "%.1f".format((System.currentTimeMillis() - start) / 1000f)
                update { info = "Готово за $seconds с · $how"; last = uri }
            } catch (e: Throwable) {
                update { error = "Серия не обработана: ${e.message}" }
                // не теряем снимок: хотя бы первый кадр
                if (!keepOriginal) savePlain(app, jpegs[0], crop, aspect)
            } finally {
                update { pending--; percent = 0 }
            }
        }
    }

    /** Три кадра с разной экспозицией в один. Средний кадр это обычный снимок. */
    fun addHdr(context: Context, jpegs: List<ByteArray>, crop: Float, keepOriginal: Boolean, aspect: Float = 0f) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val look = Look(prefs)
        val chroma = prefs.chroma
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val middle = jpegs[jpegs.size / 2]
        pending++
        error = null
        listener?.invoke()
        ai.execute {
            try {
                val start = System.currentTimeMillis()
                if (keepOriginal) {
                    val uri = save(app, "$name.jpg") { decode(middle, crop, 4096, aspect).compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    update { last = uri }
                }
                val bitmaps = jpegs.map { decode(it, crop, 4096, aspect) }
                val w = bitmaps[0].width
                val h = bitmaps[0].height
                val frames = bitmaps.map { b -> Frame(w, h) { y0, rows, out -> b.getPixels(out, 0, w, 0, y0, w, rows) } }
                val merged = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Hdr.merge(frames, jpegs.size / 2, { y, rows, pixels -> merged.setPixels(pixels, 0, w, 0, y, w, rows) },
                    { p -> update { percent = p } })
                bitmaps.forEach { it.recycle() }
                var result = look.apply(denoise(merged, Chroma.strength(chroma, iso(middle))))
                if (prefs.watermark) result = Watermark.stamp(result)
                val uri = save(app, "${name}_HDR.jpg") { result.compress(Bitmap.CompressFormat.JPEG, 96, it) }
                val seconds = "%.1f".format((System.currentTimeMillis() - start) / 1000f)
                update { info = "Super HDR за $seconds с"; last = uri }
            } catch (e: Throwable) {
                update { error = "HDR не получился: ${e.message}" }
                if (!keepOriginal) savePlain(app, middle, crop, aspect)
            } finally {
                update { pending--; percent = 0 }
            }
        }
    }

    /** Долгая задача в той же очереди, что и снимки: видео «нейрослоп». */
    fun background(context: Context, failure: String, work: (Upscaler, (Int, String?) -> Unit) -> Pair<Uri, String>) {
        val app = context.applicationContext
        pending++
        error = null
        listener?.invoke()
        ai.execute {
            try {
                val (uri, text) = work(engine(app)) { p, note -> update { percent = p; if (note != null) info = note; busyText = note } }
                update { last = uri; info = text }
            } catch (e: Throwable) {
                update { error = "$failure: ${e.message}" }
            } finally {
                update { pending--; percent = 0; busyText = null }
            }
        }
    }

    /** Кроп всех кадров с полями, склейка и поворот по EXIF. */
    private fun fuse(jpegs: List<ByteArray>, crop: Float, aspect: Float): Bitmap {
        val margin = 48
        var scale = 1
        val bitmaps = jpegs.map { jpeg ->
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)!!
            val (w, h) = frameSize(decoder.width, decoder.height, crop, aspect)
            val mx = minOf(margin, (decoder.width - w) / 2)
            val my = minOf(margin, (decoder.height - h) / 2)
            val m = minOf(mx, my)
            val region = decoder.decodeRegion(Rect((decoder.width - w) / 2 - m, (decoder.height - h) / 2 - m,
                (decoder.width + w) / 2 + m, (decoder.height + h) / 2 + m), BitmapFactory.Options())
            decoder.recycle()
            region to m
        }
        val m = bitmaps[0].second
        val first = bitmaps[0].first
        // маленький кроп собираем на сетке вдвое плотнее
        if (maxOf(first.width, first.height) - 2 * m <= 2048) scale = 2
        val frames = bitmaps.map { (bitmap, _) ->
            Frame(bitmap.width, bitmap.height) { y0, rows, out ->
                bitmap.getPixels(out, 0, bitmap.width, 0, y0, bitmap.width, rows)
            }
        }
        val width = (first.width - 2 * m) * scale
        val out = Bitmap.createBitmap(width, (first.height - 2 * m) * scale, Bitmap.Config.ARGB_8888)
        val threads = minOf(Prefs.FUSION_THREADS, Runtime.getRuntime().availableProcessors())
        Fusion.fuse(frames, m, scale, threads, { y, rows, pixels -> out.setPixels(pixels, 0, width, 0, y, width, rows) },
            { p -> update { percent = p } })
        bitmaps.forEach { it.first.recycle() }
        val degrees = when (ExifInterface(ByteArrayInputStream(jpegs[0])).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            3 -> 180f
            6 -> 90f
            8 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return out
        return Bitmap.createBitmap(out, 0, 0, out.width, out.height, Matrix().apply { postRotate(degrees) }, true)
    }

    /** Готовое видео: чтобы миниатюра открывала его. */
    fun saved(uri: Uri) {
        last = uri
        listener?.invoke()
    }

    fun skipped(from: Int) {
        info = "AI не нужен: зум до $from×"
        listener?.invoke()
    }

    /** Режим без AI: только кроп и сохранение. */
    fun savePlain(context: Context, jpeg: ByteArray, crop: Float, aspect: Float = 0f) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val look = Look(prefs)
        val chroma = prefs.chroma
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        io.execute {
            try {
                val uri = save(app, "$name.jpg") { out ->
                    // 200 Мп не уменьшаем ради чистки: разрешение там важнее
                    val strength = if (fits(jpeg, crop)) Chroma.strength(chroma, iso(jpeg)) else null
                    // на 200 Мп подпись не ставим: ради неё пришлось бы уменьшать снимок
                    val mark = prefs.watermark && fits(jpeg, crop)
                    if (crop <= 1.01f && aspect == 0f && !look.active && strength == null && !mark) out.write(jpeg)
                    else {
                        var result = look.apply(denoise(decode(jpeg, crop, if (look.active) 6144 else 8192, aspect), strength))
                        if (mark) result = Watermark.stamp(result)
                        result.compress(Bitmap.CompressFormat.JPEG, 97, out)
                    }
                }
                update { last = uri }
            } catch (e: Throwable) {
                update { error = "Не удалось сохранить: ${e.message}" }
            }
        }
    }

    private fun iso(jpeg: ByteArray) =
        ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)

    /** Убирает цветной шум, по возможности прямо в этом же bitmap. */
    private fun denoise(bitmap: Bitmap, strength: Chroma.Strength?): Bitmap {
        if (strength == null) return bitmap
        return try {
            val out = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true)
            val w = out.width
            Chroma.clean(w, out.height, strength,
                { y0, rows, pixels -> out.getPixels(pixels, 0, w, 0, y0, w, rows) },
                { y0, rows, pixels -> out.setPixels(pixels, 0, w, 0, y0, w, rows) })
            out
        } catch (e: OutOfMemoryError) {
            // лучше шумный снимок, чем никакого
            bitmap
        }
    }

    /** Кадр целиком без уменьшения помещается в предел декодера. */
    private fun fits(jpeg: ByteArray, crop: Float): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        return maxOf(bounds.outWidth, bounds.outHeight) / crop <= 8192
    }

    /** Центральный кроп, поворот по EXIF и уменьшение до maxSide. */
    private fun decode(jpeg: ByteArray, crop: Float, maxSide: Int, aspect: Float = 0f): Bitmap {
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)!!
        val (w, h) = frameSize(decoder.width, decoder.height, crop, aspect)
        val left = (decoder.width - w) / 2
        val top = (decoder.height - h) / 2
        var sample = 1
        while (maxOf(w, h) / (sample * 2) >= maxSide) sample *= 2
        val region = decoder.decodeRegion(Rect(left, top, left + w, top + h),
            BitmapFactory.Options().apply { inSampleSize = sample })
        decoder.recycle()
        val k = minOf(1f, maxSide.toFloat() / maxOf(region.width, region.height))
        val degrees = when (ExifInterface(ByteArrayInputStream(jpeg)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            3 -> 180f
            6 -> 90f
            8 -> 270f
            else -> 0f
        }
        val m = Matrix().apply { postScale(k, k); postRotate(degrees) }
        return Bitmap.createBitmap(region, 0, 0, region.width, region.height, m, true)
    }

    /** Размер центрального кропа: сначала зум, затем формат кадра. */
    private fun frameSize(width: Int, height: Int, crop: Float, aspect: Float): Pair<Int, Int> {
        var w = width / crop
        var h = height / crop
        if (aspect > 0f) {
            var long = maxOf(w, h)
            var short = minOf(w, h)
            if (long / short > aspect) long = short * aspect else short = long / aspect
            if (w >= h) { w = long; h = short } else { w = short; h = long }
        }
        return w.toInt().coerceAtLeast(1) to h.toInt().coerceAtLeast(1)
    }

    /** Время съёмки из имени файла, если в EXIF его нет: чтобы галерея сортировала всё одинаково. */
    private fun stamp(context: Context, uri: Uri, name: String) {
        try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.use { file ->
                val exif = ExifInterface(file.fileDescriptor)
                if (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) != null) return
                val taken = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(name.substring(4, 19)) ?: return
                val text = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(taken)
                exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, text)
                exif.setAttribute(ExifInterface.TAG_DATETIME, text)
                exif.saveAttributes()
            }
        } catch (e: Exception) {
            // без метки времени фото всё равно сохранено
        }
    }

    private fun save(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Camera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        try {
            resolver.openOutputStream(uri)!!.use(write)
            stamp(context, uri, name)
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        return uri
    }
}
