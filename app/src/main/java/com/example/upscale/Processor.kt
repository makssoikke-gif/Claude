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
    var listener: (() -> Unit)? = null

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
    fun add(context: Context, jpeg: ByteArray, crop: Float, keepOriginal: Boolean, realSide: Int = 0) {
        val app = context.applicationContext
        val prefs = Prefs(app)
        val model = prefs.modelFile
        // настройка задаёт только верхний предел: выше реального разрешения не поднимаемся
        val side = if (realSide > 0) minOf(prefs.side, maxOf(realSide, 64)) else prefs.side
        val look = Look(prefs)
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        pending++
        error = null
        listener?.invoke()
        io.execute {
            var original: Uri? = null
            try {
                // без кропа пишем исходные байты, чтобы не терять качество и EXIF
                original = save(app, "$name.jpg") { out ->
                    if (crop <= 1.01f) out.write(jpeg)
                    else decode(jpeg, crop, 8192).compress(Bitmap.CompressFormat.JPEG, 97, out)
                }
                update { last = original }
            } catch (e: Throwable) {
                update { error = "Не удалось сохранить: ${e.message}" }
            }
            ai.execute {
                try {
                    val input = decode(jpeg, crop, side)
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
                    val uri = save(app, "${name}_AI.jpg") { result.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    result.recycle()
                    val seconds = "%.1f".format((System.currentTimeMillis() - start) / 1000f)
                    update { info = "Готово за $seconds с · ${u.used} · вход $inputSize" + (u.note?.let { "\n$it" } ?: "") }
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

    fun skipped(from: Int) {
        info = "AI не нужен: зум до $from×"
        listener?.invoke()
    }

    /** Режим без AI: только кроп и сохранение. */
    fun savePlain(context: Context, jpeg: ByteArray, crop: Float) {
        val app = context.applicationContext
        val look = Look(Prefs(app))
        val name = "IMG_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        io.execute {
            try {
                val uri = save(app, "$name.jpg") { out ->
                    if (crop <= 1.01f && !look.active) out.write(jpeg)
                    else look.apply(decode(jpeg, crop, if (look.active) 6144 else 8192))
                        .compress(Bitmap.CompressFormat.JPEG, 97, out)
                }
                update { last = uri }
            } catch (e: Throwable) {
                update { error = "Не удалось сохранить: ${e.message}" }
            }
        }
    }

    /** Центральный кроп, поворот по EXIF и уменьшение до maxSide. */
    private fun decode(jpeg: ByteArray, crop: Float, maxSide: Int): Bitmap {
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)!!
        val w = (decoder.width / crop).toInt().coerceAtLeast(1)
        val h = (decoder.height / crop).toInt().coerceAtLeast(1)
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
