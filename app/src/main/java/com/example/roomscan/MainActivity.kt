package com.example.roomscan

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {
    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101820.toInt())
            setPadding(dp(16), dp(24), dp(16), dp(16))
        }
        root.addView(text("Room Scan", 28f))
        root.addView(text("Ходите медленно и смотрите на предметы с разных сторон. Нужен хороший свет.", 14f))
        root.addView(button("Скан комнаты") { setup(mini = false) })
        root.addView(button("Мини-скан (предмет)") { setup(mini = true) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(text("Мои сканы (долгое нажатие - переименовать)", 18f))
        root.addView(ScrollView(this).apply { addView(list) })
        setContentView(root)
    }

    private fun setup(mini: Boolean) {
        startActivity(Intent(this, SetupActivity::class.java).putExtra(ScanSettings.MINI, mini))
    }

    override fun onResume() {
        super.onResume()
        list.removeAllViews()
        val scans = filesDir.listFiles { f -> f.name.endsWith(".mesh") }.orEmpty().sortedByDescending { it.lastModified() }
        if (scans.isEmpty()) list.addView(text("Пока пусто", 14f))
        for (file in scans) list.addView(item(file))
    }

    private fun item(file: File) = button(
        Names.title(file) + " · %.1f МБ".format(Names.files(file).sumOf { it.length() } / 1048576f)
    ) {
        startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_FILE, file.name))
    }.apply {
        setOnLongClickListener {
            AlertDialog.Builder(this@MainActivity)
                .setTitle(Names.title(file))
                .setItems(arrayOf("Переименовать", "Удалить")) { _, which ->
                    if (which == 0) rename(file) else delete(file)
                }
                .show()
            true
        }
    }

    private fun rename(file: File) {
        val input = EditText(this).apply {
            setSingleLine()
            setText(Names.title(file))
            selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Название скана")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                Names.rename(file, input.text.toString())
                onResume()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun delete(file: File) {
        AlertDialog.Builder(this)
            .setMessage("Удалить «${Names.title(file)}»?")
            .setPositiveButton("Удалить") { _, _ ->
                Names.delete(file)
                onResume()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun text(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.START
        setPadding(0, dp(8), 0, dp(8))
    }
}
