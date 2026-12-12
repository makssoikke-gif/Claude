package com.example.upscale

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.io.ByteArrayInputStream
import kotlin.concurrent.thread

private class Model(val title: String, val file: String, val weak: String? = null)

class MainActivity : Activity() {
    private val models = listOf(
        Model("Быстрая (general v3) + шумодав", "realesr-general-x4v3.onnx", "realesr-general-wdn-x4v3.onnx"),
        Model("Качественная (x4plus), очень медленно", "RealESRGAN_x4plus.onnx"),
        Model("Аниме и рисунки (anime 6B)", "RealESRGAN_x4plus_anime_6B.onnx"),
    )
    private val sides = listOf(256, 512, 1024)

    private lateinit var texture: TextureView
    private lateinit var image: ImageView
    private lateinit var status: TextView
    private lateinit var modelBox: Spinner
    private lateinit var sideBox: Spinner
    private lateinit var denoise: SeekBar
    private lateinit var zoom: SeekBar
    private lateinit var shootButton: Button
    private lateinit var runButton: Button
    private var camera: Camera? = null
    private var source: Bitmap? = null   // кроп, уменьшенный до нужного размера
    private var photo: ByteArray? = null // исходный JPEG для повторного кропа
    private var result: Bitmap? = null

    private val zoomValue get() = 1 + zoom.progress / 10f

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        val width = resources.displayMetrics.widthPixels - 48
        val frame = FrameLayout(this)
        texture = TextureView(this)
        image = ImageView(this).apply { visibility = View.GONE }
        frame.addView(texture)
        frame.addView(image)
        root.addView(frame, LinearLayout.LayoutParams(width, width * 4 / 3))
        status = text(root, "")
        val zoomLabel = text(root, "Кроп 1.0×")
        zoom = SeekBar(this).apply { max = 290 }
        root.addView(zoom)
        shootButton = button(root, "Камера") { onShoot() }
        button(root, "Выбрать из галереи") {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), 1)
        }
        text(root, "Модель")
        modelBox = spinner(root, models.map { it.title })
        text(root, "Вход модели, длинная сторона (выход ×4)")
        sideBox = spinner(root, sides.map { "$it px" }).apply { setSelection(1) }
        text(root, "Шумоподавление (только быстрая модель)")
        denoise = SeekBar(this).apply { max = 4; progress = 4 }
        root.addView(denoise)
        runButton = button(root, "Улучшить") { onRun() }
        button(root, "Сохранить результат") { onSave() }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(root) })

        zoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                zoomLabel.text = "Кроп %.1f×".format(zoomValue)
                texture.scaleX = zoomValue
                texture.scaleY = zoomValue
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) { if (photo != null) crop() }
        })
    }

    private fun text(parent: LinearLayout, value: String) =
        TextView(this).apply { text = value; setPadding(0, 16, 0, 0) }.also { parent.addView(it) }

    private fun button(parent: LinearLayout, title: String, action: () -> Unit) =
        Button(this).apply { text = title; setOnClickListener { action() } }.also { parent.addView(it) }

    private fun spinner(parent: LinearLayout, items: List<String>) = Spinner(this).apply {
        adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, items)
    }.also { parent.addView(it) }

    private fun onShoot() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
            return
        }
        if (camera != null) {
            status.text = "Снимаю, держите телефон ровно…"
            camera?.shoot()
        } else startCamera()
    }

    private fun startCamera() {
        photo = null
        source = null
        image.visibility = View.GONE
        texture.visibility = View.VISIBLE
        shootButton.text = "Сделать снимок"
        // TextureView появляется не сразу после смены visibility
        texture.post {
            val surface = texture.surfaceTexture
            if (surface == null) { status.text = "Нажмите ещё раз"; shootButton.text = "Камера"; return@post }
            camera?.close()
            try {
                camera = Camera(this, surface,
                    { msg -> runOnUiThread { status.text = msg } },
                    { bytes -> runOnUiThread { photo = bytes; stopCamera(); crop() } }
                ).also { it.open() }
            } catch (e: Exception) {
                status.text = "Камера: ${e.message}"
            }
        }
    }

    private fun stopCamera() {
        camera?.close()
        camera = null
        shootButton.text = "Камера"
        texture.visibility = View.INVISIBLE
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (code == 2 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, code: Int, data: Intent?) {
        val uri: Uri = data?.data ?: return
        if (request != 1 || code != RESULT_OK) return
        stopCamera()
        try {
            photo = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            zoom.progress = 0
            crop()
        } catch (e: Throwable) {
            status.text = "Не удалось открыть: ${e.message}"
        }
    }

    /** Вырезает центр из JPEG без декодирования всего кадра и учитывает поворот. */
    private fun crop() {
        val bytes = photo ?: return
        val z = zoomValue
        val side = sides[sideBox.selectedItemPosition]
        try {
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)!!
            val w = (decoder.width / z).toInt().coerceAtLeast(1)
            val h = (decoder.height / z).toInt().coerceAtLeast(1)
            val left = (decoder.width - w) / 2
            val top = (decoder.height - h) / 2
            val opts = BitmapFactory.Options()
            var sample = 1
            while (maxOf(w, h) / (sample * 2) >= side) sample *= 2
            opts.inSampleSize = sample
            val region = decoder.decodeRegion(Rect(left, top, left + w, top + h), opts)
            val full = "${decoder.width}×${decoder.height}"
            decoder.recycle()
            val k = minOf(1f, side.toFloat() / maxOf(region.width, region.height))
            val degrees = when (ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                3 -> 180f
                6 -> 90f
                8 -> 270f
                else -> 0f
            }
            val m = Matrix().apply { postScale(k, k); postRotate(degrees) }
            val cropped = Bitmap.createBitmap(region, 0, 0, region.width, region.height, m, true)
            source = cropped
            result = null
            image.setImageBitmap(cropped)
            image.visibility = View.VISIBLE
            texture.visibility = View.INVISIBLE
            status.text = "Исходник $full, кроп $w×$h, на вход ${cropped.width}×${cropped.height}"
        } catch (e: Throwable) {
            status.text = "Ошибка кропа: ${e.message}"
        }
    }

    private fun onRun() {
        if (photo == null) { status.text = "Сначала сделайте или выберите фото"; return }
        crop() // применяет текущие кроп и размер
        val src = source ?: return
        val model = models[modelBox.selectedItemPosition]
        val strength = denoise.progress / 4f
        runButton.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread {
            val start = System.currentTimeMillis()
            try {
                val out = Upscaler(applicationContext).run(src, model.file, model.weak, strength) { n, total ->
                    runOnUiThread { status.text = "Плитка $n из $total" }
                }
                runOnUiThread {
                    result = out
                    image.setImageBitmap(out)
                    image.visibility = View.VISIBLE
                    texture.visibility = View.INVISIBLE
                    status.text = "Готово за ${(System.currentTimeMillis() - start) / 1000} с: ${out.width}×${out.height}"
                }
            } catch (e: Throwable) {
                runOnUiThread { status.text = "Ошибка: ${e.message}" }
            } finally {
                runOnUiThread {
                    runButton.isEnabled = true
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    private fun onSave() {
        val bitmap = result ?: run { status.text = "Пока нечего сохранять"; return }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "upscale_${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Upscale")
        }
        try {
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
            contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            status.text = "Сохранено в Pictures/Upscale"
        } catch (e: Exception) {
            status.text = "Не сохранилось: ${e.message}"
        }
    }

    override fun onPause() {
        super.onPause()
        if (camera != null) stopCamera()
    }
}
