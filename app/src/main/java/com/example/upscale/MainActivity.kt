package com.example.upscale

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaActionSound
import android.os.Bundle
import android.util.Size
import android.view.*
import android.widget.*
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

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
    private lateinit var panel: LinearLayout
    private lateinit var exposureButton: TextView
    private lateinit var colorButton: TextView
    private lateinit var burstButton: TextView
    private var openPanel = 0 // 0 закрыта, 1 экспозиция, 2 цвет
    private var manualExposure = false
    private var ev = 0
    private var iso = 200
    private var shutterNanos = 16_666_666L
    private val rotating = mutableListOf<View>()
    private val sound = MediaActionSound()

    private var camera: Camera? = null
    private var front = false
    private var ai = true
    private var rotation = 0
    private var sensorLabel = ""
    private var counting = false
    private var shotZoom = 1f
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
        // прошлая проба GPU/NPU уронила приложение: возвращаемся на CPU
        val crashed = prefs.probing
        if (crashed != CPU && Processor.pending == 0) {
            prefs.engine = CPU
            prefs.probing = CPU
            Toast.makeText(this, "${ENGINES[crashed]} уронил приложение, включён CPU", Toast.LENGTH_LONG).show()
        }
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
        status = label("", 13f).apply { setShadowLayer(6f, 0f, 0f, Color.BLACK); maxLines = 5 }
        middle.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        wheel = ZoomWheel(this) { applyZoom(it) }
        middle.addView(wheel, FrameLayout.LayoutParams(-1, px(130), Gravity.BOTTOM))
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xCC000000.toInt())
            setPadding(px(16), px(4), px(16), px(8))
            visibility = View.GONE
        }
        middle.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = px(130) })
        root.addView(middle, LinearLayout.LayoutParams(-1, 0, 1f))

        val tools = LinearLayout(this).apply { gravity = Gravity.CENTER }
        exposureButton = label("☀ Экспозиция", 13f) { openPanel = if (openPanel == 1) 0 else 1; showPanel() }
        colorButton = label("◐ Цвет", 13f) { openPanel = if (openPanel == 2) 0 else 2; showPanel() }
        tools.addView(exposureButton)
        tools.addView(colorButton)
        burstButton = label("▣ Серия", 13f) { prefs.burst = !prefs.burst; showToggles() }
        tools.addView(burstButton)
        root.addView(tools, LinearLayout.LayoutParams(-1, px(36)))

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
        val flip = label("⟲", 28f) { front = !front; wheel.set(1f); manualExposure = false; ev = 0; restart() }.apply {
            background = circle(0xFF222222.toInt())
            contentDescription = "Сменить камеру"
        }
        bottom.addView(thumb, FrameLayout.LayoutParams(px(56), px(56), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = px(36) })
        bottom.addView(shutter, FrameLayout.LayoutParams(px(80), px(80), Gravity.CENTER))
        bottom.addView(flip, FrameLayout.LayoutParams(px(56), px(56), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = px(36) })
        root.addView(bottom, LinearLayout.LayoutParams(-1, px(108)))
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

    private fun choices(items: List<String>, selected: Int, pick: (Int) -> Unit) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        items.forEachIndexed { i, item ->
            row.addView(label(item, 14f) { pick(i) }.apply { setTextColor(if (i == selected) ACCENT else Color.WHITE) })
        }
        panel.addView(row)
    }

    private fun slider(max: Int, value: Int, text: (Int) -> String, change: (Int) -> Unit) {
        val title = label(text(value), 12f).apply { setPadding(0, 0, 0, 0) }
        panel.addView(title)
        panel.addView(SeekBar(this).apply {
            this.max = max
            progress = value
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
                    if (!user) return
                    title.text = text(p)
                    change(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        })
    }

    private fun sendExposure() {
        camera?.setExposure(manualExposure, ev, iso, shutterNanos)
        exposureButton.setTextColor(if (manualExposure || ev != 0) ACCENT else Color.WHITE)
    }

    private fun showColor() {
        val look = Look(prefs)
        texture.setLayerPaint(if (look.mode == 2) Paint().apply { colorFilter = ColorMatrixColorFilter(look.manualMatrix()) } else null)
        colorButton.setTextColor(if (look.active) ACCENT else Color.WHITE)
    }

    private fun shutterText(nanos: Long) =
        if (nanos >= 500_000_000L) "%.1f с".format(nanos / 1e9) else "1/${(1e9 / nanos).roundToInt()} с"

    private fun showPanel() {
        panel.removeAllViews()
        panel.visibility = if (openPanel == 0) View.GONE else View.VISIBLE
        if (openPanel == 1) {
            val cam = camera ?: return
            choices(listOf("Авто", "Вручную"), if (manualExposure) 1 else 0) {
                if (it == 1 && cam.isoRange == null) status.text = "Камера не даёт ручную экспозицию"
                else { manualExposure = it == 1; sendExposure(); showPanel() }
            }
            val isoRange = cam.isoRange
            val timeRange = cam.timeRange
            if (manualExposure && isoRange != null && timeRange != null) {
                // обе шкалы логарифмические
                val isoSpan = ln(isoRange.upper.toDouble() / isoRange.lower)
                slider(100, (ln(iso.toDouble() / isoRange.lower) / isoSpan * 100).roundToInt().coerceIn(0, 100),
                    { "ISO ${(isoRange.lower * (isoRange.upper.toDouble() / isoRange.lower).pow(it / 100.0)).roundToInt()}" }) {
                    iso = (isoRange.lower * (isoRange.upper.toDouble() / isoRange.lower).pow(it / 100.0)).roundToInt()
                    sendExposure()
                }
                val low = timeRange.lower.toDouble()
                val high = minOf(timeRange.upper, 1_000_000_000L).toDouble()
                fun time(p: Int) = (low * (high / low).pow(p / 100.0)).toLong()
                slider(100, (ln(shutterNanos / low) / ln(high / low) * 100).roundToInt().coerceIn(0, 100),
                    { "Выдержка ${shutterText(time(it))}" }) { shutterNanos = time(it); sendExposure() }
            } else {
                val range = cam.evRange
                slider(range.upper - range.lower, ev - range.lower,
                    { "Коррекция %+.1f EV".format((it + range.lower) * cam.evStep) }) { ev = it + range.lower; sendExposure() }
            }
        } else if (openPanel == 2) {
            choices(listOf("Выкл", "Авто", "Вручную"), prefs.colorMode) { prefs.colorMode = it; showColor(); showPanel() }
            if (prefs.colorMode == 1) panel.addView(label("Баланс белого и уровни подбираются при сохранении", 12f))
            if (prefs.colorMode == 2) {
                for ((key, name) in listOf("temp" to "Температура", "tint" to "Оттенок", "sat" to "Насыщенность",
                    "contrast" to "Контраст", "bright" to "Яркость")) {
                    slider(200, prefs.color(key) + 100, { "$name ${it - 100}" }) { prefs.setColor(key, it - 100); showColor() }
                }
            }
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
        burstButton.setTextColor(if (prefs.burst) ACCENT else Color.WHITE)
    }

    private fun showProgress() {
        val error = Processor.error
        status.text = when {
            error != null -> error
            Processor.pending > 0 -> "Обработка ${Processor.percent}%" +
                if (Processor.pending > 1) " · в очереди ${Processor.pending}" else ""
            else -> Processor.info ?: sensorLabel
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
        // REVIEW: галерея открывает снимок как из камеры, со всей лентой; VIEW запасной вариант
        for (action in listOf("com.android.camera.action.REVIEW", Intent.ACTION_VIEW)) {
            try {
                startActivity(Intent(action).setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                return
            } catch (e: Exception) {
                status.text = "Нет приложения для просмотра"
            }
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
                    sendExposure()
                    showPanel()
                    applyZoom(wheel.zoom)
                    showProgress()
                },
                onPhoto = { frames, crop ->
                    val skip = ai && prefs.aiFrom > 0 && shotZoom <= prefs.aiFrom + 0.05f
                    // реальных пикселей сенсора в кадре: остальное дорисовано интерполяцией
                    val real = ((camera?.nativeSide ?: 0) / maxOf(shotZoom, 1f)).toInt()
                    when {
                        frames.size > 1 -> Processor.addBurst(this, frames, crop, ai && !skip, prefs.keepOriginal, real)
                        !ai || skip -> {
                            savePlain(frames[0], crop)
                            if (skip) Processor.skipped(prefs.aiFrom)
                        }
                        else -> Processor.add(this, frames[0], crop, prefs.keepOriginal, real)
                    }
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
        if (Processor.pending >= (if (prefs.burst) 2 else 5)) { status.text = "Подождите, очередь обработки заполнена"; return }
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
        val zoom = wheel.zoom
        val frames = if (prefs.burst) prefs.burstFrames else 1
        if (camera?.shoot(zoom, rotation, frames) != true) return
        if (frames > 1) status.text = "Серия $frames кадров, держите ровно…"
        shotZoom = zoom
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
        showColor()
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
