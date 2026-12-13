package com.example.upscale

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.*

class SettingsActivity : Activity() {
    private lateinit var root: LinearLayout

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val p = Prefs(this)
        window.statusBarColor = Color.BLACK
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 48) }
        title("Настройки", 26f)

        title("Модель AI")
        val files = assets.list("")!!.toSet()
        val models = MODELS.filter { (id, _) -> (if (id == "general") "general-dn50" else id) + ".onnx" in files }
        // пометка: у модели есть сжатая версия для NPU
        choice(models.map { (id, name) -> if (files.any { it == "$id-npu.onnx" || (id == "general" && it == "general-dn50-npu.onnx") }) "$name · NPU" else name },
            models.indexOfFirst { it.first == p.model }.coerceAtLeast(0)) { p.model = models[it].first }
        title("Шумодав (только General v3)")
        choice(listOf("0", "0.25", "0.5", "0.75", "1"), p.denoise / 25) { p.denoise = it * 25 }
        title("Максимальный вход модели (меньше, если реальных пикселей меньше)")
        val sides = listOf(256, 512, 1024, 1536)
        choice(sides.map { "$it px" }, sides.indexOf(p.side).coerceAtLeast(0)) { p.side = sides[it] }

        title("Включать AI при зуме больше")
        val from = listOf(0, 2, 4, 6, 10, 15)
        choice(from.map { if (it == 0) "всегда" else "$it×" }, from.indexOf(p.aiFrom).coerceAtLeast(0)) { p.aiFrom = from[it] }
        toggle("Серия: склеивать несколько кадров", p.burst) { p.burst = it }
        title("Кадров в серии")
        val counts = listOf(3, 4, 6, 8)
        choice(counts.map { "$it" }, counts.indexOf(p.burstFrames).coerceAtLeast(0)) { p.burstFrames = counts[it] }
        title("Чем считать")
        choice(listOf("CPU (надёжно)", "GPU (экспериментально)", "NPU (экспериментально)"), p.engine) { p.engine = it }
        title("Потоки CPU")
        val threads = listOf(2, 4, 6, 7, 8)
        choice(threads.map { "$it" }, threads.indexOf(p.threads).coerceAtLeast(0)) { p.threads = threads[it] }
        val report = TextView(this).apply { setTextColor(Color.WHITE); setTextIsSelectable(true) }
        root.addView(Button(this).apply {
            text = "Замерить скорость CPU / GPU / NPU"
            setOnClickListener { button ->
                button.isEnabled = false
                report.text = "Идёт замер, для тяжёлых моделей это долго…\n"
                Processor.benchmark(this@SettingsActivity) { line ->
                    report.append(line + "\n")
                    if (line == "Замер окончен.") button.isEnabled = true
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Скопировать отчёт"
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("report", report.text))
            }
        })
        root.addView(report)

        title("Цветной шум")
        choice(listOf("не убирать", "авто (в темноте)", "всегда"), p.chroma) { p.chroma = it }
        toggle("Водяной знак «REDMI Note 13 Pro 5G»", p.watermark) { p.watermark = it }
        toggle("Заставка при запуске", p.splash) { p.splash = it }
        title("Вибромотор: ${Haptics(this).level}", 13f)
        toggle("Сохранять и оригинал", p.keepOriginal) { p.keepOriginal = it }
        toggle("Полный сенсор в режиме AI Фото (в Ultra HD всегда)", p.fullRes) { p.fullRes = it }
        toggle("Сетка", p.grid) { p.grid = it }
        toggle("Звук затвора", p.sound) { p.sound = it }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(root)
        })
    }

    private fun title(text: String, size: Float = 16f) {
        root.addView(TextView(this).apply { this.text = text; textSize = size; setTextColor(ACCENT); setPadding(0, 40, 0, 8) })
    }

    private fun choice(items: List<String>, selected: Int, save: (Int) -> Unit) {
        val group = RadioGroup(this)
        items.forEachIndexed { i, item ->
            group.addView(RadioButton(this).apply { id = View.generateViewId(); text = item; tag = i; isChecked = i == selected })
        }
        group.setOnCheckedChangeListener { g, id -> save(g.findViewById<View>(id).tag as Int) }
        root.addView(group)
    }

    private fun toggle(text: String, value: Boolean, save: (Boolean) -> Unit) {
        root.addView(Switch(this).apply {
            this.text = text
            isChecked = value
            setPadding(0, 32, 0, 0)
            setOnCheckedChangeListener { _, on -> save(on) }
        })
    }
}
