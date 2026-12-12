package com.example.upscale

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaActionSound
import android.os.Bundle
import android.util.Size
import android.view.*
import android.widget.*
import kotlin.math.abs

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var texture: TextureView
    private lateinit var overlay: Overlay
    private lateinit var wheel: ZoomWheel
    private lateinit var status: TextView
    private lateinit var flashButton: TextView
    private lateinit var timerButton: TextView
    private lateinit var thumb: ImageView
    private lateinit var aiMode: TextView
    private lateinit var photoMode: TextView
    private val rotating = mutableListOf<View>()
    private val sound = MediaActionSound()

    private var camera: Camera? = null
    private var front = false
    private var ai = true
    private var rotation = 0
    private var sensorLabel = ""
    private var counting = false
    private var resumed = false
    private var shownThumb: String? = null

    private val orientation by lazy {
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(angle: Int) {
                if (angle == ORIENTATION_UNKNOWN) return
                val next = ((angle + 45) / 90 * 90) % 360
                if (next == rotation) return
                rotation = next
                val target = when (next) { 90 -> -90f; 270 -> 90f; else -> next.toFloat() }
                rotating.forEach { it.animate().rotation(target).setDuration(200).start() }
            }
        }
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(text: String, size: Float = 14f, action: (() -> Unit)? = null) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(px(12), px(8), px(12), px(8))
        if (action != null) setOnClickListener { action() }
    }

    private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }

        // верхняя панель
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        flashButton = label("", 15f) { prefs.flash = (prefs.flash + 1) % 3; showToggles(); camera?.setFlash(prefs.flash) }
        timerButton = label("", 15f) { prefs.timer = when (prefs.timer) { 0 -> 3; 3 -> 10; else -> 0 }; showToggles() }
        val import = label("Из галереи", 15f) {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), 1)
        }
        val settings = label("⚙", 22f) { startActivity(Intent(this, SettingsActivity::class.java)) }
        for (v in listOf(flashButton, timerButton, import, settings)) {
            top.addView(v, LinearLayout.LayoutParams(0, px(52), 1f))
        }
        root.addView(top)

        // видоискатель с колесом зума поверх
        val middle = FrameLayout(this)
        val frame = AspectFrame(this)
        texture = TextureView(this)
        overlay = Overlay(this)
        frame.addView(texture)
        frame.addView(overlay)
        middle.addView(frame, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        status = label("", 13f).apply { setShadowLayer(6f, 0f, 0f, Color.BLACK) }
        middle.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        wheel = ZoomWheel(this) { applyZoom(it) }
        middle.addView(wheel, FrameLayout.LayoutParams(-1, px(130), Gravity.BOTTOM))
        root.addView(middle, LinearLayout.LayoutParams(-1, 0, 1f))

        // режимы
        val modes = LinearLayout(this).apply { gravity = Gravity.CENTER }
        photoMode = label("ФОТО") { ai = false; showToggles() }
        aiMode = label("AI ФОТО") { ai = true; showToggles() }
        modes.addView(photoMode)
        modes.addView(aiMode)
        root.addView(modes, LinearLayout.LayoutParams(-1, px(44)))

        // нижняя панель
        val bottom = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = circle(0xFF222222.toInt())
            clipToOutline = true
            contentDescription = "Последнее фото"
            setOnClickListener { openLast() }
        }
        val shutter = Shutter(this).apply { contentDescription = "Снять"; setOnClickListener { onShutter() } }
        val flip = label("⟲", 28f) { front = !front; wheel.set(1f); restart() }.apply {
            background = circle(0xFF222222.toInt())
            contentDescription = "Сменить камеру"
        }
        bottom.addView(thumb, FrameLayout.LayoutParams(px(56), px(56), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = px(36) })
        bottom.addView(shutter, FrameLayout.LayoutParams(px(80), px(80), Gravity.CENTER))
        bottom.addView(flip, FrameLayout.LayoutParams(px(56), px(56), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = px(36) })
        root.addView(bottom, LinearLayout.LayoutParams(-1, px(120)))
        setContentView(root)
        rotating.addAll(listOf(flashButton, timerButton, settings, thumb, flip))

        // касание: фокус, щипок: зум
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                wheel.set(wheel.zoom * d.scaleFactor)
                return true
            }
        })
        var pinched = false
        frame.setOnTouchListener { _, e ->
            pinch.onTouchEvent(e)
            if (e.actionMasked == MotionEvent.ACTION_DOWN) pinched = false
            if (e.pointerCount > 1) pinched = true
            if (e.actionMasked == MotionEvent.ACTION_UP && !pinched) {
                overlay.showFocus(e.x, e.y)
                val k = digitalZoom()
                camera?.focus(0.5f + (e.x / frame.width - 0.5f) / k, 0.5f + (e.y / frame.height - 0.5f) / k)
            }
            true
        }

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = restart()
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { stop(); return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    /** Часть зума, которую камера не умеет сама: растягиваем превью. */
    private fun digitalZoom(): Float {
        val max = camera?.maxHardwareZoom ?: 1f
        return (wheel.zoom / max).coerceAtLeast(1f)
    }

    private fun applyZoom(value: Float) {
        camera?.setZoom(value)
        texture.scaleX = digitalZoom()
        texture.scaleY = digitalZoom()
    }

    private fun showToggles() {
        flashButton.text = listOf("⚡ выкл", "⚡ авто", "⚡ вкл")[prefs.flash]
        flashButton.setTextColor(if (prefs.flash == 0) Color.WHITE else ACCENT)
        timerButton.text = if (prefs.timer == 0) "⏱ выкл" else "⏱ ${prefs.timer}с"
        timerButton.setTextColor(if (prefs.timer == 0) Color.WHITE else ACCENT)
        aiMode.setTextColor(if (ai) ACCENT else Color.WHITE)
        photoMode.setTextColor(if (ai) Color.WHITE else ACCENT)
        overlay.grid = prefs.grid
    }

    private fun showProgress() {
        val error = Processor.error
        status.text = when {
            error != null -> error
            Processor.pending > 0 -> "AI обработка ${Processor.percent}%" +
                if (Processor.pending > 1) " · в очереди ${Processor.pending}" else ""
            else -> sensorLabel
        }
        val uri = Processor.last ?: return
        if (uri.toString() == shownThumb) return
        shownThumb = uri.toString()
        try {
            thumb.setImageBitmap(contentResolver.loadThumbnail(uri, Size(256, 256), null))
        } catch (e: Exception) {
            thumb.setImageDrawable(null)
        }
    }

    private fun openLast() {
        val uri = Processor.last ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            status.text = "Нет приложения для просмотра"
        }
    }

    private fun restart() {
        stop()
        if (!resumed || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val surface = texture.surfaceTexture ?: return
        try {
            camera = Camera(this, front, prefs.fullRes, surface,
                onReady = { label ->
                    sensorLabel = label
                    wheel.minZoom = camera?.minZoom ?: 1f
                    camera?.setFlash(prefs.flash)
                    applyZoom(wheel.zoom)
                    showProgress()
                },
                onPhoto = { bytes, crop ->
                    if (ai) Processor.add(this, bytes, crop, prefs.keepOriginal) else savePlain(bytes, crop)
                },
                onError = { status.text = it })
        } catch (e: Exception) {
            status.text = "Камера: ${e.message}"
        }
    }

    private fun savePlain(bytes: ByteArray, crop: Float) = Processor.savePlain(this, bytes, crop)

    private fun stop() {
        camera?.close()
        camera = null
    }

    private fun onShutter() {
        if (counting) return
        if (Processor.pending >= 5) { status.text = "Подождите, очередь обработки заполнена"; return }
        var left = prefs.timer
        if (left == 0) { shoot(); return }
        counting = true
        val tick = object : Runnable {
            override fun run() {
                if (!counting) return
                overlay.countdown = left
                if (left-- == 0) { counting = false; shoot() } else overlay.postDelayed(this, 1000)
            }
        }
        tick.run()
    }

    private fun shoot() {
        if (camera?.shoot(wheel.zoom, rotation) != true) return
        if (prefs.sound) sound.play(MediaActionSound.SHUTTER_CLICK)
        texture.alpha = 0.3f
        texture.animate().alpha(1f).setDuration(200).start()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) onShutter()
            return true
        }
        return super.onKeyDown(code, event)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        orientation.enable()
        showToggles()
        Processor.listener = { showProgress() }
        shownThumb = null
        showProgress()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        } else if (texture.isAvailable) restart()
    }

    override fun onPause() {
        resumed = false
        counting = false
        overlay.countdown = 0
        orientation.disable()
        Processor.listener = null
        stop()
        super.onPause()
    }

    override fun onDestroy() {
        sound.release()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) status.text = "Нужно разрешение на камеру"
        else if (texture.isAvailable) restart()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, code: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request != 1 || code != RESULT_OK) return
        try {
            val bytes = contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            // выбранный файл уже есть в галерее, поэтому копию оригинала не оставляем
            Processor.add(this, bytes, 1f, false)
        } catch (e: Throwable) {
            status.text = "Не удалось открыть: ${e.message}"
        }
    }
}
