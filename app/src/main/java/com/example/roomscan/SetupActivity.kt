package com.example.roomscan

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Настройки перед сканом. Камера включается только после загрузки нейросети. */
class SetupActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var content: LinearLayout
    private lateinit var status: TextView
    private lateinit var start: Button
    private var mini = false
    private var waiting = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mini = intent.getBooleanExtra(ScanSettings.MINI, false)
        prefs = getSharedPreferences(if (mini) "setup-mini" else "setup-room", Context.MODE_PRIVATE)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }
        content.addView(text(if (mini) "Мини-скан" else "Скан комнаты", 26f))
        if (mini) {
            content.addView(text("Для предметов от 10 см. Лучше всего матовые, с рисунком, при ярком свете.", 14f))
            choice("Подробность", "detail", arrayOf("Обычная 8 мм", "Высокая 5 мм", "Макс. 3,5 мм"), 1)
            choice("Размер области", "box", arrayOf("20 см", "40 см", "80 см"), 1)
            choice("Убирать стол под предметом", "table", arrayOf("Нет", "Да"), 1)
        } else {
            choice("Подробность", "detail", arrayOf("Быстро 4 см", "Обычная 3 см", "Высокая 2 см"), 1)
        }
        choice("Качество текстур", "texture", arrayOf("Без фото", "Среднее", "Высокое"), 1)
        choice("Нейросеть (достраивает гладкие поверхности)", "neural", arrayOf("Выкл", "Вкл"), 1)
        status = text("", 14f)
        start = button("▶ Старт") { begin() }
        content.addView(status)
        content.addView(start)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF101820.toInt())
            addView(content)
        })
    }

    override fun onResume() {
        super.onResume()
        waiting = false
        start.isEnabled = true
        status.text = ""
    }

    override fun onDestroy() {
        super.onDestroy()
        NetHolder.detach()
    }

    private fun begin() {
        if (waiting) return
        if (value("neural", 1) == 0) return openCamera()
        waiting = true
        start.isEnabled = false
        status.text = "Загружаю нейросеть…"
        NetHolder.load(this, { status.text = "Нейросеть: $it" }) { error ->
            if (isDestroyed || isFinishing || !waiting) return@load
            waiting = false
            if (error == null) openCamera() else {
                start.isEnabled = true
                status.text = "Нейросеть не загрузилась: $error. Выключите её или попробуйте ещё раз."
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // пока грузилась сеть, приложение свернули: камеру сами не открываем
        waiting = false
    }

    private fun openCamera() {
        val detail = value("detail", 1)
        val settings = ScanSettings(
            mini,
            voxel = if (mini) floatArrayOf(0.008f, 0.005f, 0.0035f)[detail] else floatArrayOf(0.04f, 0.03f, 0.02f)[detail],
            texture = value("texture", 1),
            neural = value("neural", 1) == 1,
            boxSize = floatArrayOf(0.2f, 0.4f, 0.8f)[value("box", 1)],
            removeTable = value("table", 1) == 1,
        )
        startActivity(settings.put(Intent(this, ScanActivity::class.java)))
        finish()
    }

    private fun value(key: String, fallback: Int) = prefs.getInt(key, fallback)

    /** Ряд кнопок, из которых выбрана одна. */
    private fun choice(title: String, key: String, labels: Array<String>, fallback: Int) {
        content.addView(text(title, 16f))
        val buttons = ArrayList<Button>()
        fun paint() = buttons.forEachIndexed { i, b -> b.alpha = if (i == value(key, fallback)) 1f else 0.4f }
        labels.forEachIndexed { i, label ->
            buttons.add(button(label) {
                prefs.edit().putInt(key, i).apply()
                paint()
            }.apply { textSize = 13f })
        }
        paint()
        content.addView(buttonRow(*buttons.toTypedArray()))
    }

    private fun text(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(0, dp(12), 0, dp(4))
    }
}
