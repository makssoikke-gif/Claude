package com.example.xszvideo

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var uri: Uri? = null
    private var info: VideoInfo? = null
    private var infoError: String? = null

    private lateinit var pickButton: Button
    private lateinit var infoText: TextView
    private lateinit var scaleGroup: RadioGroup
    private lateinit var qualityGroup: RadioGroup
    private lateinit var engineGroup: RadioGroup
    private lateinit var fpsSwitch: Switch
    private lateinit var hdrSwitch: Switch
    private lateinit var animeBox: CheckBox
    private lateinit var previewBox: CheckBox
    private lateinit var startButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView
    private lateinit var resultButton: Button
    private var resultUri: Uri? = null

    private val scales = listOf(1f, 1.5f, 2f, 3f, 4f)
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val picked = data?.data
        if (requestCode == PICK && resultCode == RESULT_OK && picked != null) {
            runCatching { contentResolver.takePersistableUriPermission(picked, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            load(picked)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFY) begin()
    }

    private val PICK = 11
    private val NOTIFY = 12

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun label(text: String, size: Float = 14f, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun section(root: LinearLayout, title: String) {
        root.addView(label(title, 16f, true, Color.rgb(120, 200, 255)).apply { setPadding(0, dp(18), 0, dp(4)) })
    }

    private fun radio(text: String, id: Int) = RadioButton(this).apply {
        this.text = text
        this.id = id
        setTextColor(Color.WHITE)
        textSize = 15f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.statusBarColor = Color.rgb(16, 16, 20)
        window.navigationBarColor = Color.rgb(16, 16, 20)

        val crashed = prefs.probing
        var warning: String? = null
        if (crashed != CPU) {
            // прошлый запуск упал, пока пробовал этот процессор
            prefs.probing = CPU
            prefs.engine = CPU
            warning = "В прошлый раз приложение закрылось при запуске ${ENGINES[crashed]}. Выбран CPU, NPU можно включить снова ниже."
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(28))
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.rgb(16, 16, 20))
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })

        root.addView(label("XSZ Video", 26f, true))
        root.addView(label("Апскейл до 8K, генерация кадров и HDR нейросетями на NPU", 13f, color = Color.LTGRAY))
        if (warning != null) root.addView(label(warning, 13f, color = Color.rgb(255, 190, 90)))

        pickButton = Button(this).apply { text = "Выбрать видео"; setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION), PICK)
        } }
        root.addView(pickButton)
        infoText = label("Видео не выбрано (до 4K)", 14f, color = Color.LTGRAY)
        root.addView(infoText)

        section(root, "Увеличение")
        scaleGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        scales.forEachIndexed { i, s ->
            scaleGroup.addView(radio(if (s == 1f) "1×" else "${s.toString().removeSuffix(".0")}×", i),
                RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        scaleGroup.check(scales.indexOf(prefs.scale).coerceAtLeast(2))
        scaleGroup.setOnCheckedChangeListener { _, _ -> prefs.scale = scales[scaleGroup.checkedRadioButtonId]; refresh() }
        root.addView(scaleGroup)

        section(root, "Качество апскейла")
        qualityGroup = RadioGroup(this)
        qualityGroup.addView(radio("Быстро: без ИИ, алгоритм Lanczos", 0))
        qualityGroup.addView(radio("Нормально: небольшая нейросеть (Real-ESRGAN compact)", 1))
        qualityGroup.addView(radio("Медленно: большая нейросеть (RealPLKSR)", 2))
        qualityGroup.check(prefs.quality)
        qualityGroup.setOnCheckedChangeListener { _, _ -> prefs.quality = qualityGroup.checkedRadioButtonId; refresh() }
        root.addView(qualityGroup)
        animeBox = CheckBox(this).apply {
            text = "Аниме или мультфильм (для «Нормально»)"
            setTextColor(Color.WHITE)
            isChecked = prefs.anime
            setOnCheckedChangeListener { _, v -> prefs.anime = v }
        }
        root.addView(animeBox)

        section(root, "Дополнительно")
        val assets = assets.list("")!!.toSet()
        fpsSwitch = Switch(this).apply {
            text = "2× FPS: генерация кадров (RIFE)"
            setTextColor(Color.WHITE)
            isChecked = prefs.interpolate && "rife.onnx" in assets
            isEnabled = "rife.onnx" in assets
            setOnCheckedChangeListener { _, v -> prefs.interpolate = v; refresh() }
        }
        hdrSwitch = Switch(this).apply {
            text = "HDR: нейросеть восстанавливает света (ExpandNet)"
            setTextColor(Color.WHITE)
            isChecked = prefs.hdr && "hdrnet.onnx" in assets
            isEnabled = "hdrnet.onnx" in assets
            setOnCheckedChangeListener { _, v -> prefs.hdr = v; refresh() }
        }
        root.addView(fpsSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        root.addView(hdrSwitch, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
        if ("rife.onnx" !in assets) root.addView(label("Модели кадров нет в этой сборке: тумблер выключен.", 12f, color = Color.rgb(255, 190, 90)))
        if ("hdrnet.onnx" !in assets) root.addView(label("Модели HDR нет в этой сборке: тумблер выключен.", 12f, color = Color.rgb(255, 190, 90)))

        section(root, "Процессор для нейросетей")
        engineGroup = RadioGroup(this)
        engineGroup.addView(radio("NPU (Hexagon), при сбое сам переходит на GPU/CPU", NPU))
        engineGroup.addView(radio("GPU", GPU))
        engineGroup.addView(radio("CPU", CPU))
        engineGroup.check(prefs.engine)
        engineGroup.setOnCheckedChangeListener { _, _ -> prefs.engine = engineGroup.checkedRadioButtonId }
        root.addView(engineGroup)
        previewBox = CheckBox(this).apply {
            text = "Проба: обработать только первые 5 секунд"
            setTextColor(Color.WHITE)
        }
        root.addView(previewBox)

        startButton = Button(this).apply { text = "Запустить"; setOnClickListener { startPressed() } }
        root.addView(startButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply { topMargin = dp(18) })
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = View.GONE }
        root.addView(progressBar)
        statusText = label("", 13f, color = Color.LTGRAY)
        root.addView(statusText)
        resultButton = Button(this).apply {
            text = "Открыть результат"
            visibility = View.GONE
            setOnClickListener {
                resultUri?.let { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(it, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            }
        }
        root.addView(resultButton)
        root.addView(label("Сначала включи «Проба»: на длинном 4K обработка занимает часы.", 12f, color = Color.GRAY))
        refresh()
        tick.run()
    }

    private fun load(picked: Uri) {
        uri = picked
        info = null
        infoError = null
        infoText.text = "Читаю файл…"
        Thread {
            val name = contentResolver.query(picked, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            var read: VideoInfo? = null
            var error: String? = null
            try { read = Probe.read(this, picked) } catch (e: Throwable) { error = e.message ?: e.javaClass.simpleName }
            ui.post {
                info = read
                infoError = error
                infoText.text = if (read != null) {
                    "${name ?: "видео"}\n${read.width}×${read.height}, ${"%.1f".format(read.fps)} к/с, " +
                        Pipeline.duration(read.durationUs / 1_000_000) + (if (read.hasAudio) ", со звуком" else "")
                } else "Не удалось открыть: $error"
                refresh()
            }
        }.start()
    }

    /** Включает только то, что можно сделать с этим видео и этим телефоном. */
    private fun refresh() {
        val i = info
        var firstAllowed = -1
        for ((index, s) in scales.withIndex()) {
            val allowed = i == null || Sizes.allowed(i.width, i.height, s)
            scaleGroup.getChildAt(index).isEnabled = allowed
            if (allowed && firstAllowed < 0) firstAllowed = index
        }
        if (!(scaleGroup.getChildAt(scaleGroup.checkedRadioButtonId)?.isEnabled ?: false) && firstAllowed >= 0) {
            val best = scales.indices.lastOrNull { scaleGroup.getChildAt(it).isEnabled && scales[it] <= 2f } ?: firstAllowed
            scaleGroup.check(best)
        }
        val scale = scales[scaleGroup.checkedRadioButtonId.coerceIn(0, scales.lastIndex)]
        val idle = !ProcessingService.running
        val nothing = scale == 1f && prefs.quality == 0 && !fpsSwitch.isChecked && !hdrSwitch.isChecked
        val tooBig = i != null && maxOf(i.width, i.height) > Sizes.MAX_SOURCE
        val hdrSource = i?.hdrSource == true
        startButton.isEnabled = idle && i != null && !nothing && !tooBig && !hdrSource
        startButton.text = if (idle) "Запустить" else "Остановить"
        if (!idle) startButton.isEnabled = true
        pickButton.isEnabled = idle
        if (i != null && idle) {
            val (w, h) = Sizes.output(i.width, i.height, scale)
            val note = when {
                tooBig -> "\nИсходник больше 4K, он не поддерживается."
                hdrSource -> "\nИсходник уже HDR, эта версия берёт только SDR."
                nothing -> "\nВыбери хотя бы одно: увеличение, нейросеть, 2× FPS или HDR."
                else -> ""
            }
            statusText.text = "Результат: ${w}×$h, ${"%.1f".format(i.fps * if (fpsSwitch.isChecked) 2 else 1)} к/с" +
                (if (hdrSwitch.isChecked) ", HDR10" else "") + note
        }
    }

    private fun startPressed() {
        if (ProcessingService.running) { ProcessingService.cancel = true; return }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFY)
        } else begin()
    }

    private fun begin() {
        val u = uri ?: return
        val scale = scales[scaleGroup.checkedRadioButtonId.coerceIn(0, scales.lastIndex)]
        resultButton.visibility = View.GONE
        ProcessingService.start(this, Options(u, scale, prefs.quality, fpsSwitch.isChecked, hdrSwitch.isChecked,
            animeBox.isChecked, prefs.engine, if (previewBox.isChecked) 5 else 0))
        ui.postDelayed({ refresh() }, 300)
    }

    private val tick = object : Runnable {
        override fun run() {
            val p = ProcessingService.progress
            if (ProcessingService.running) {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = (p.fraction * 1000).toInt()
                progressBar.isIndeterminate = p.fraction <= 0f
                statusText.text = p.text
                startButton.text = "Остановить"
                startButton.isEnabled = true
                pickButton.isEnabled = false
            } else if (p.done) {
                progressBar.visibility = View.GONE
                if (statusText.text != p.text) {
                    statusText.text = p.text
                    resultUri = p.result
                    resultButton.visibility = if (p.result != null) View.VISIBLE else View.GONE
                    refreshAfterDone()
                }
            }
            ui.postDelayed(this, 700)
        }
    }

    private fun refreshAfterDone() {
        val text = statusText.text
        refresh()
        statusText.text = text
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
