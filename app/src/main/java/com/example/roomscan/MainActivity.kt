package com.example.roomscan

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        root.addView(button("Новое сканирование") { startActivity(Intent(this, ScanActivity::class.java)) })
        root.addView(text("Мои сканы", 18f))
        root.addView(ScrollView(this).apply { addView(list) })
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        list.removeAllViews()
        val scans = filesDir.listFiles { f -> f.name.endsWith(".mesh") }.orEmpty().sortedByDescending { it.lastModified() }
        if (scans.isEmpty()) list.addView(text("Пока пусто", 14f))
        for (file in scans) list.addView(item(file))
    }

    private fun item(file: File) = button(
        "Скан " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(file.lastModified())) +
            " · %.1f МБ".format(file.length() / 1048576f)
    ) {
        startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_FILE, file.name))
    }.apply {
        setOnLongClickListener {
            AlertDialog.Builder(this@MainActivity)
                .setMessage("Удалить этот скан?")
                .setPositiveButton("Удалить") { _, _ ->
                    file.delete()
                    onResume()
                }
                .setNegativeButton("Отмена", null)
                .show()
            true
        }
    }

    private fun text(value: String, size: Float) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        gravity = Gravity.START
        setPadding(0, dp(8), 0, dp(8))
    }
}
