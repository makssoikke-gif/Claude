package com.example.upscale

import kotlin.math.abs
import android.widget.HorizontalScrollView
import android.view.animation.OvershootInterpolator
import android.view.animation.DecelerateInterpolator
import android.os.Build
import android.app.ApplicationExitInfo
import android.app.ActivityManager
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
    private companion object {
        const val HDR = 3
        const val VIDEO = 4
    }

    private lateinit var prefs: Prefs
    private lateinit var texture: TextureView
    private lateinit var overlay: Overlay
    private lateinit var wheel: ZoomWheel
    private lateinit var status: TextView
    private lateinit var thumb: ImageView
    private lateinit var panel: LinearLayout
    private lateinit var menu: LinearLayout
    private lateinit var screen: CameraRoot
    private lateinit var finder: Viewfinder
    private lateinit var flashIcon: Icon
    private lateinit var chevron: Icon
    private lateinit var evIcon: Icon
    private lateinit var wandIcon: Icon
    private lateinit var seriesIcon: Icon
    private lateinit var timerLabel: TextView
    private lateinit var modes: ModeWheel
    private lateinit var shutter: Shutter
    private lateinit var flip: View
    private lateinit var importIcon: View
    private var video: VideoMode? = null
    private var menuOpen = false
    private var askedAudio = false
    private var openPanel = 0 // 0 закрыта, 1 экспозиция, 2 цвет
    private var manualExposure = false
    private var ev = 0
    private var iso = 200
    private var shutterNanos = 16_666_666L
    private val rotating = mutableListOf<View>()
    private val sound = MediaActionSound()

    private var camera: Camera? = null
    private var front = false
    /** 0 Ultra HD, 1 фото, 2 AI фото, 3 Super HDR, 4 видео */
    private var mode = 2
    private var shotMode = 2
    private var shotAspect = 0f
    /** EV до того, как его сдвинули ползунком у рамки фокуса. */
    private var evBefore: Int? = null
    private var wheelOpen = false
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

    private var splash: Splash? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        prefs = Prefs(this)
        Feel.init(this)
        // прошлая проба GPU/NPU уронила приложение: возвращаемся на CPU
        val crashed = prefs.probing
        if (crashed != CPU && Processor.pending == 0 && !Processor.preparing && reallyCrashed()) {
            prefs.engine = CPU
            prefs.probing = CPU
            Toast.makeText(this, "${ENGINES[crashed]} уронил приложение, включён CPU", Toast.LENGTH_LONG).show()
        }
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mode = prefs.mode

        texture = TextureView(this)
        overlay = Overlay(this)
        finder = Viewfinder(this, texture, overlay)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // верхняя панель: вспышка, галерея, стрелка меню посередине
        val top = FrameLayout(this)
        flashIcon = icon(Icon.Kind.FLASH, "Вспышка") {
            // фото: выкл, авто, вспышка, фонарик; видео: только фонарик
            prefs.flash = if (mode == VIDEO) (if (prefs.flash == 3) 0 else 3) else (prefs.flash + 1) % 4
            showToggles()
            camera?.setFlash(prefs.flash)
            video?.setTorch(prefs.flash == 3)
        }
        importIcon = icon(Icon.Kind.IMPORT, "Из галереи") {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*"), 1)
        }
        chevron = icon(Icon.Kind.CHEVRON, "Меню") { toggleMenu() }
        timerLabel = label("", 14f) { cycleTimer() }.apply { setTextColor(ACCENT) }
        fun inTop(v: View, gravity: Int, start: Int, w: Int = 48) = top.addView(v,
            FrameLayout.LayoutParams(px(w), px(48), gravity or Gravity.CENTER_VERTICAL).apply { marginStart = px(start) })
        inTop(flashIcon, Gravity.START, 10)
        inTop(importIcon, Gravity.START, 66)
        inTop(chevron, Gravity.CENTER_HORIZONTAL, 0, 64)
        top.addView(timerLabel, FrameLayout.LayoutParams(-2, -2, Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = px(16) })
        column.addView(top, LinearLayout.LayoutParams(-1, 0, 1.6f))

        // место под видоискатель и всё, что лежит поверх него
        val slot = FrameLayout(this)
        status = label("", 13f).apply { setShadowLayer(6f, 0f, 0f, Color.BLACK); maxLines = 5 }
        slot.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        wheel = ZoomWheel(this) { applyZoom(it) }
        slot.addView(wheel, FrameLayout.LayoutParams(-1, px(130), Gravity.BOTTOM))
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xCC000000.toInt(), 16)
            setPadding(px(16), px(4), px(16), px(8))
            visibility = View.GONE
        }
        slot.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = px(58) })
        evIcon = icon(Icon.Kind.EXPOSURE, "Экспозиция") { openPanel = if (openPanel == 1) 0 else 1; showPanel() }
        wandIcon = icon(Icon.Kind.WAND, "Цвет") { openPanel = if (openPanel == 2) 0 else 2; showPanel() }
        seriesIcon = icon(Icon.Kind.SERIES, "Серия включена, нажмите чтобы выключить") { prefs.burst = false; showToggles() }
        seriesIcon.color = ACCENT
        slot.addView(evIcon, FrameLayout.LayoutParams(px(48), px(48), Gravity.BOTTOM or Gravity.START).apply {
            marginStart = px(18); bottomMargin = px(4) })
        slot.addView(wandIcon, FrameLayout.LayoutParams(px(48), px(48), Gravity.BOTTOM or Gravity.END).apply {
            marginEnd = px(18); bottomMargin = px(4) })
        slot.addView(seriesIcon, FrameLayout.LayoutParams(px(48), px(48), Gravity.BOTTOM or Gravity.START).apply {
            marginStart = px(18); bottomMargin = px(64) })
        wheel.onWheel = { wheelOpen = it; showSideButtons() }
        val metrics = resources.displayMetrics
        val slotHeight = minOf(metrics.widthPixels * 4 / 3, metrics.heightPixels - px(250))
        column.addView(slot, LinearLayout.LayoutParams(-1, slotHeight))

        val handle = icon(Icon.Kind.HANDLE, "Меню") { toggleMenu() }
        pull(handle)
        pull(top)
        column.addView(handle, LinearLayout.LayoutParams(px(72), px(18)).apply { gravity = Gravity.CENTER_HORIZONTAL })

        // режимы: по кругу
        modes = ModeWheel(this, listOf(VIDEO to "Видео", 1 to "Фото", 2 to "AI Фото", HDR to "Super HDR", 0 to "Ultra HD")) {
            setMode(it)
        }
        column.addView(modes, LinearLayout.LayoutParams(-1, px(52)))

        // нижняя панель
        val bottom = FrameLayout(this)
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(0xFF222222.toInt(), 6)
            clipToOutline = true
            contentDescription = "Последнее фото"
            setOnClickListener { openLast() }
        }
        shutter = Shutter(this).apply { contentDescription = "Снять"; setOnClickListener { onShutter() } }
        flip = icon(Icon.Kind.FLIP, "Сменить камеру") {
            front = !front; wheel.set(1f); manualExposure = false; ev = 0; evBefore = null; restart()
            flip.animate().rotationBy(180f).setDuration(300).start()
        }
        bottom.addView(thumb, FrameLayout.LayoutParams(px(44), px(44), Gravity.CENTER_VERTICAL or Gravity.START).apply { marginStart = px(30) })
        bottom.addView(shutter, FrameLayout.LayoutParams(px(78), px(78), Gravity.CENTER))
        bottom.addView(flip, FrameLayout.LayoutParams(px(52), px(52), Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = px(26) })
        column.addView(bottom, LinearLayout.LayoutParams(-1, px(100)))
        column.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))

        menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(0xF21A1A1A.toInt(), 24)
            setPadding(px(12), px(12), px(12), px(12))
            visibility = View.GONE
            isClickable = true
        }
        screen = CameraRoot(this, finder, column, slot, menu, px(60)).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        setContentView(screen)
        // только при настоящем запуске, не при возврате и не поверх запроса разрешения
        if (state == null && prefs.splash && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            splash = Splash(this).also { it.show() }
        }
        rotating.addAll(listOf(flashIcon, importIcon, timerLabel, thumb, flip, evIcon, wandIcon, seriesIcon))
        listenToFinder()
        listOf(flashIcon, importIcon, chevron, evIcon, wandIcon, seriesIcon, thumb).forEach { it.springy() }
        shutter.springy()

        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = restart()
            // TextureView при смене размера сбрасывает буфер, а он должен остаться 4:3
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = s.setDefaultBufferSize(1440, 1080)
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { stop(); return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
    }

    private fun icon(kind: Icon.Kind, description: String, action: () -> Unit) = Icon(this, kind).apply {
        contentDescription = description
        setOnClickListener { action() }
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = px(radius).toFloat()
    }

    /** Касание: фокус; удержание: блокировка; ползунок у рамки: яркость; щипок: зум. */
    @SuppressLint("ClickableViewAccessibility")
    private fun listenToFinder() {
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                wheel.set(wheel.zoom * d.scaleFactor)
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            // вбок: соседний режим, вверх или вниз: шторка
            override fun onFling(from: MotionEvent?, to: MotionEvent, vx: Float, vy: Float): Boolean {
                if (from == null) return false
                val dx = to.x - from.x
                val dy = to.y - from.y
                if (abs(dx) > px(70) && abs(dx) > 1.5f * abs(dy)) {
                    if (modes.isEnabled) modes.step(if (dx < 0) 1 else -1)
                } else if (abs(dy) > px(90)) toggleMenu()
                return true
            }
            override fun onSingleTapUp(e: MotionEvent): Boolean { focusAt(e.x, e.y, false); return true }
            override fun onLongPress(e: MotionEvent) {
                finder.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                focusAt(e.x, e.y, true)
            }
        })
        var sliding = false
        var ignore = false
        var startY = 0f
        var startEv = 0
        finder.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                ignore = menuOpen
                if (ignore) toggleMenu()
                sliding = !ignore && overlay.onSlider(e.x, e.y)
                if (sliding) { startY = e.y; startEv = ev; overlay.hold() }
            }
            val range = camera?.evRange
            when {
                ignore -> {}
                sliding && range != null -> {
                    if (e.actionMasked == MotionEvent.ACTION_MOVE) {
                        val steps = ((startY - e.y) / overlay.sliderLength * (range.upper - range.lower)).roundToInt()
                        val next = (startEv + steps).coerceIn(range.lower, range.upper)
                        if (next != ev) {
                            if (evBefore == null) evBefore = ev
                            ev = next
                            sendExposure()
                        }
                    }
                    if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) overlay.keep()
                }
                else -> {
                    pinch.onTouchEvent(e)
                    if (e.pointerCount > 1) {
                        // два пальца это зум, а не касание и не удержание
                        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                        taps.onTouchEvent(cancel)
                        cancel.recycle()
                        ignore = false
                    } else if (!pinch.isInProgress) taps.onTouchEvent(e)
                }
            }
            true
        }
    }

    private fun focusAt(x: Float, y: Float, lock: Boolean) {
        restoreBrightness()
        video?.let {
            Feel.tick()
            overlay.showFocus(x, y, false)
            overlay.brightness = -1f
            it.focus(x / finder.width, y / finder.height)
            return
        }
        overlay.showFocus(x, y, lock)
        updateBrightness()
        // превью может быть шире окна (16:9, 1:1), считаем от полного кадра
        val k = digitalZoom()
        val fx = 0.5f + ((x - texture.left) / texture.width - 0.5f) / k
        val fy = 0.5f + ((y - texture.top) / texture.height - 0.5f) / k
        if (lock) camera?.lock(fx, fy) else { camera?.unlock(); camera?.focus(fx, fy) }
    }

    private fun restoreBrightness() {
        ev = evBefore ?: return
        evBefore = null
        sendExposure()
    }

    private fun updateBrightness() {
        val range = camera?.evRange
        overlay.brightness = if (manualExposure || range == null || range.upper <= range.lower) -1f
            else (ev - range.lower).toFloat() / (range.upper - range.lower)
    }

    private fun cycleTimer() {
        prefs.timer = when (prefs.timer) { 0 -> 3; 3 -> 10; else -> 0 }
        showToggles()
    }

    /** Шторку можно не только нажать, но и дёрнуть. */
    @SuppressLint("ClickableViewAccessibility")
    private fun pull(view: View) {
        var startY = 0f
        var done = false
        view.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) { startY = e.rawY; done = false }
            if (e.actionMasked == MotionEvent.ACTION_MOVE && !done && abs(e.rawY - startY) > px(24)) {
                done = true
                toggleMenu()
            }
            if (e.actionMasked == MotionEvent.ACTION_UP && !done) v.performClick()
            true
        }
    }

    private fun toggleMenu() {
        if (video?.recording == true) return
        menuOpen = !menuOpen
        Feel.click()
        menu.animate().cancel()
        if (menuOpen) {
            openPanel = 0
            showPanel()
            showMenu()
            menu.visibility = View.VISIBLE
            menu.alpha = 0f
            menu.translationY = -px(48).toFloat()
            menu.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(OvershootInterpolator(1.1f)).start()
        } else {
            menu.animate().alpha(0f).translationY(-px(32).toFloat()).setDuration(170)
                .setInterpolator(DecelerateInterpolator()).withEndAction { menu.visibility = View.GONE }.start()
        }
        chevron.animate().rotation(if (menuOpen) 180f else 0f).setDuration(220).start()
    }

    private fun showMenu() {
        menu.removeAllViews()
        fun row() = LinearLayout(this).also { menu.addView(it) }
        fun tile(to: LinearLayout, value: String, caption: String, on: Boolean, action: () -> Unit) {
            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = rounded(if (on) 0xFF3A3220.toInt() else 0xFF2B2B2B.toInt(), 18)
                setOnClickListener { Feel.click(); action() }
                springy()
            }
            for ((text, size) in listOf(value to 16f, caption to 11f)) {
                box.addView(label(text, size).apply {
                    setPadding(0, 0, 0, 0)
                    setTextColor(if (on) ACCENT else Color.WHITE)
                })
            }
            to.addView(box, LinearLayout.LayoutParams(0, px(60), 1f).apply { setMargins(px(4), px(4), px(4), px(4)) })
        }
        fun refresh() { showToggles(); showMenu() }
        fun all() = tile(menu.getChildAt(menu.childCount - 1) as LinearLayout, "⚙", "все настройки", false) {
            toggleMenu(); startActivity(Intent(this, SettingsActivity::class.java))
        }

        if (mode == VIDEO) {
            val v = video ?: return
            fun chips(items: List<Pair<String, Boolean>>, pick: (Int) -> Unit) {
                val line = LinearLayout(this)
                items.forEachIndexed { i, (text, on) ->
                    val chip = label(text, 14f) { Feel.click(); pick(i) }.apply {
                        setTextColor(if (on) Color.BLACK else Color.WHITE)
                        background = rounded(if (on) ACCENT else 0xFF2B2B2B.toInt(), 18)
                    }
                    line.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { setMargins(px(4), px(4), px(4), px(4)) })
                }
                menu.addView(HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = false
                    addView(line)
                })
            }
            fun choose(f: VideoFormat) { prefs.videoFormat = f.key; prefs.slop = 0; restart(); showMenu() }
            fun toggle(change: () -> Unit) { change(); restart(); showMenu() }
            val current = v.format
            val sizes = v.formats.distinctBy { it.size }
            chips(sizes.map { it.sizeName to (it.size == current.size) }) { i ->
                // по возможности сохраняем частоту кадров
                val same = v.formats.filter { it.size == sizes[i].size }
                choose(same.firstOrNull { it.fps == current.fps } ?: same.firstOrNull { it.fps == 30 } ?: same.first())
            }
            val rates = v.formats.filter { it.size == current.size }
            chips(rates.map { "${it.fps} fps" to (it == current) }) { choose(rates[it]) }

            val stab = row()
            tile(stab, if (!v.hasOis) "нет" else if (prefs.ois) "вкл" else "выкл", "оптическая", v.hasOis && prefs.ois) {
                toggle { prefs.ois = !prefs.ois }
            }
            tile(stab, if (!v.hasEis) "нет" else if (prefs.eis) "вкл" else "выкл", "цифровая", v.hasEis && prefs.eis) {
                toggle { prefs.eis = !prefs.eis }
            }
            tile(stab, if (!v.ownStabilizers) "нет" else if (prefs.gyro) "вкл" else "выкл", "супер-стаб", v.ownStabilizers && prefs.gyro) {
                toggle { prefs.gyro = !prefs.gyro }
            }
            val more = row()
            tile(more, if (!v.ownStabilizers) "нет" else if (prefs.horizon) "вкл" else "выкл", "горизонт", v.ownStabilizers && prefs.horizon) {
                toggle { prefs.horizon = !prefs.horizon }
            }
            tile(more, if (!v.ownStabilizers) "нет" else if (prefs.antiblur) "вкл" else "выкл", "антисмаз", v.ownStabilizers && prefs.antiblur) {
                toggle { prefs.antiblur = !prefs.antiblur }
            }
            tile(more, if (prefs.slowmo) "вкл" else "выкл", "слоу-мо 120+", prefs.slowmo) { prefs.slowmo = !prefs.slowmo; showMenu() }
            tile(row(), listOf("выкл", "240p/15 → 480p · лёгкая", "120p/15 → 240p · тяжёлая")[prefs.slop], "нейрослоп", prefs.slop != 0) {
                toggle { prefs.slop = (prefs.slop + 1) % 3 }
            }
            val last = row()
            tile(last, if (prefs.timer == 0) "выкл" else "${prefs.timer} с", "таймер", prefs.timer != 0) { cycleTimer(); showMenu() }
            tile(last, if (prefs.grid) "вкл" else "выкл", "сетка", prefs.grid) { prefs.grid = !prefs.grid; refresh() }
            tile(last, "±", "экспозиция", ev != 0) { toggleMenu(); openPanel = 1; showPanel() }
            all()
            return
        }

        val formats = row()
        listOf("4:3", "16:9", "1:1").forEachIndexed { i, name ->
            tile(formats, name, "формат", prefs.format == i) { prefs.format = i; overlay.hideFocus(); refresh() }
        }
        val first = row()
        tile(first, if (prefs.timer == 0) "выкл" else "${prefs.timer} с", "таймер", prefs.timer != 0) { cycleTimer(); showMenu() }
        tile(first, if (prefs.burst) "${prefs.burstFrames} кадр." else "выкл", "серия", prefs.burst) { prefs.burst = !prefs.burst; refresh() }
        tile(first, if (prefs.grid) "вкл" else "выкл", "сетка", prefs.grid) { prefs.grid = !prefs.grid; refresh() }
        val second = row()
        tile(second, "±", "экспозиция", manualExposure || ev != 0) { toggleMenu(); openPanel = 1; showPanel() }
        tile(second, "◐", "цвет", prefs.colorMode != 0) { toggleMenu(); openPanel = 2; showPanel() }
        tile(second, if (prefs.sound) "вкл" else "выкл", "звук", prefs.sound) { prefs.sound = !prefs.sound; refresh() }
        val third = row()
        tile(third, listOf("выкл", "авто", "вкл")[prefs.chroma], "цветной шум", prefs.chroma != 0) {
            prefs.chroma = (prefs.chroma + 1) % 3; refresh()
        }
        tile(third, if (prefs.watermark) "вкл" else "выкл", "водяной знак", prefs.watermark) {
            prefs.watermark = !prefs.watermark; refresh()
        }
        all()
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
        video?.setExposure(ev)
        evIcon.color = if (manualExposure || ev != 0) ACCENT else Color.WHITE
        updateBrightness()
    }

    private fun showColor() {
        val look = Look(prefs)
        texture.setLayerPaint(if (look.mode == 2) Paint().apply { colorFilter = ColorMatrixColorFilter(look.manualMatrix()) } else null)
        wandIcon.color = if (look.active) ACCENT else Color.WHITE
    }

    private fun shutterText(nanos: Long) =
        if (nanos >= 500_000_000L) "%.1f с".format(nanos / 1e9) else "1/${(1e9 / nanos).roundToInt()} с"

    private fun showPanel() {
        panel.removeAllViews()
        panel.visibility = if (openPanel == 0) View.GONE else View.VISIBLE
        showSideButtons()
        if (openPanel == 1 && mode == VIDEO) {
            val v = video ?: return
            val range = v.evRange
            slider(range.upper - range.lower, ev - range.lower,
                { "Коррекция %+.1f EV".format((it + range.lower) * v.evStep) }) { ev = it + range.lower; evBefore = null; sendExposure() }
        } else if (openPanel == 1) {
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
                    { "Коррекция %+.1f EV".format((it + range.lower) * cam.evStep) }) { ev = it + range.lower; evBefore = null; sendExposure() }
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
        video?.let { it.setZoom(value); return }
        camera?.setZoom(value)
        texture.scaleX = digitalZoom()
        texture.scaleY = digitalZoom()
    }

    private fun showToggles() {
        val recording = video?.recording == true
        flashIcon.state = prefs.flash
        flashIcon.color = if (prefs.flash == 0 || (mode == VIDEO && prefs.flash != 3)) Color.WHITE else ACCENT
        timerLabel.text = if (recording) timeText() else if (prefs.timer == 0) "" else "${prefs.timer} с"
        timerLabel.setTextColor(if (recording) 0xFFFF5252.toInt() else ACCENT)
        modes.show(mode)
        shutter.state(mode == VIDEO, recording)
        // во время записи остаются только затвор, фонарик и зум
        modes.isEnabled = !recording
        for (v in listOf(modes, flip, importIcon, chevron)) {
            v.animate().alpha(if (recording) 0f else 1f).setDuration(200).start()
            v.isEnabled = !recording
        }
        overlay.grid = prefs.grid
        screen.ratio = video?.ratio ?: listOf(4f / 3f, 16f / 9f, 1f)[prefs.format]
        seriesIcon.state = prefs.burstFrames
        showSideButtons()
    }

    private fun timeText(): String {
        val s = video?.seconds ?: 0
        return "● %02d:%02d".format(s / 60, s % 60)
    }

    private val clock = object : Runnable {
        override fun run() {
            if (video?.recording != true) return
            timerLabel.text = timeText()
            timerLabel.postDelayed(this, 500)
        }
    }

    private fun showSideButtons() {
        evIcon.visibility = if (wheelOpen) View.INVISIBLE else View.VISIBLE
        wandIcon.visibility = if (wheelOpen || mode == VIDEO) View.INVISIBLE else View.VISIBLE
        seriesIcon.visibility = if (!wheelOpen && openPanel == 0 && prefs.burst && (mode == 1 || mode == 2)) View.VISIBLE else View.GONE
    }

    private fun setMode(next: Int) {
        if (next == mode) return
        if (video?.recording == true || counting) { modes.show(mode); return }
        val camerasChange = next == VIDEO || mode == VIDEO
        mode = next
        prefs.mode = next
        if (menuOpen) toggleMenu()
        openPanel = 0
        finder.alpha = 0.15f
        finder.animate().alpha(1f).setDuration(if (camerasChange) 550 else 260).start()
        if (camerasChange) {
            manualExposure = false
            ev = 0
            evBefore = null
            wheel.set(1f)
            restart()
        }
        showPanel()
        showToggles()
        showProgress()
        warmUp()
    }

    private fun startVideo() {
        if (!askedAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            askedAudio = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 3)
        }
        try {
            val v = VideoMode(this, finder.video, front,
                onReady = { ratio -> screen.ratio = ratio },
                onStatus = { status.text = it },
                onSaved = { Processor.saved(it) },
                onStopped = { showToggles() })
            video = v
            v.start()
            wheel.minZoom = v.minZoom
            v.setZoom(wheel.zoom)
            v.setExposure(ev)
            v.setTorch(prefs.flash == 3)
            status.text = "${v.format.sizeName} · ${v.format.fps} fps" + if (prefs.slop > 0) " · нейрослоп" else ""
        } catch (e: Exception) {
            status.text = "Видео: ${e.message}"
        }
    }

    private fun onVideoShutter() {
        val v = video ?: return
        if (v.recording) {
            v.stop()
            Feel.heavy()
            showToggles()
            showProgress()
            return
        }
        if (prefs.slop > 0 && Processor.pending > 0) { status.text = "Дождитесь окончания обработки"; return }
        if (menuOpen) toggleMenu()
        countdown {
            if (video?.record(rotation) != true) return@countdown
            Feel.heavy()
            showToggles()
            timerLabel.post(clock)
        }
    }

    private fun countdown(action: () -> Unit) {
        var left = prefs.timer
        if (left == 0) { action(); return }
        counting = true
        val tick = object : Runnable {
            override fun run() {
                if (!counting) return
                overlay.countdown = left
                if (left > 0) Feel.tick()
                if (left-- == 0) { counting = false; action() } else overlay.postDelayed(this, 1000)
            }
        }
        tick.run()
    }

    private fun showProgress() {
        val error = Processor.error
        status.text = when {
            error != null -> error
            Processor.pending > 0 -> (Processor.busyText ?: "Обработка ${Processor.percent}%") +
                if (Processor.pending > 1) " · в очереди ${Processor.pending}" else ""
            else -> Processor.info ?: if (mode == 0) sensorLabel else status.text.takeIf { mode == VIDEO } ?: ""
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
        val type = contentResolver.getType(uri) ?: "image/jpeg"
        for (action in listOf("com.android.camera.action.REVIEW", Intent.ACTION_VIEW)) {
            try {
                startActivity(Intent(action).setDataAndType(uri, type)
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
        if (mode == VIDEO) { startVideo(); return }
        val surface = texture.surfaceTexture ?: return
        try {
            camera = Camera(this, front, surface,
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
                    val useAi = shotMode == 2
                    val skip = useAi && prefs.aiFrom > 0 && shotZoom <= prefs.aiFrom + 0.05f
                    // реальных пикселей сенсора в кадре (у 1:1 длинная сторона короче): остальное дорисовано
                    val side = (camera?.nativeSide ?: 0) * (if (shotAspect == 1f) 0.75f else 1f)
                    val real = (side / maxOf(shotZoom, 1f)).toInt()
                    when {
                        shotMode == HDR && frames.size == 3 ->
                            Processor.addHdr(this, frames, crop, prefs.keepOriginal, shotAspect)
                        frames.size > 1 -> Processor.addBurst(this, frames, crop, useAi && !skip, prefs.keepOriginal, real, shotAspect)
                        !useAi || skip -> {
                            Processor.savePlain(this, frames[0], crop, shotAspect)
                            if (skip) Processor.skipped(prefs.aiFrom)
                        }
                        else -> Processor.add(this, frames[0], crop, prefs.keepOriginal, real, shotAspect)
                    }
                },
                onError = { status.text = it })
        } catch (e: Exception) {
            status.text = "Камера: ${e.message}"
        }
    }

    private fun stop() {
        overlay.hideFocus()
        restoreBrightness()
        camera?.close()
        camera = null
        counting = false
        overlay.countdown = 0
        video?.release()
        video = null
    }

    private fun onShutter() {
        if (counting) return
        if (mode == VIDEO) { onVideoShutter(); return }
        val heavy = mode == HDR || (prefs.burst && mode != 0)
        if (Processor.pending >= (if (heavy) 2 else 5)) { status.text = "Подождите, очередь обработки заполнена"; return }
        countdown { shoot() }
    }

    private fun shoot() {
        val zoom = wheel.zoom
        // Ultra HD: полный сенсор, поэтому без серии и без AI
        val frames = if (prefs.burst && (mode == 1 || mode == 2)) prefs.burstFrames else 1
        val full = mode == 0 || (mode == 2 && prefs.fullRes)
        val aspect = listOf(0f, 16f / 9f, 1f)[prefs.format]
        if (camera?.shoot(zoom, rotation, frames, full, mode == HDR) != true) return
        Feel.heavy()
        shotMode = mode
        shotAspect = aspect
        if (frames > 1) status.text = "Серия $frames кадров, держите ровно…"
        if (mode == HDR) status.text = "Super HDR, держите ровно…"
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

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (menuOpen) toggleMenu() else super.onBackPressed()
    }

    /** Закрытие приложения во время долгой загрузки модели это не падение. */
    private fun reallyCrashed(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return true
        val last = getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(packageName, 0, 1).firstOrNull() ?: return true
        return last.reason == ApplicationExitInfo.REASON_CRASH || last.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
    }

    private fun warmUp() {
        if (mode == 2) Processor.prepare(this)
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
        warmUp()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        } else if (texture.isAvailable) restart()
    }

    override fun onPause() {
        splash?.dismiss()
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
        if (code == 3) {
            if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) status.text = "Без микрофона видео будет без звука"
            return
        }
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
