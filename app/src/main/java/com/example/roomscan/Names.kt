package com.example.roomscan

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Название скана хранится рядом с моделью, поэтому в нём можно писать что угодно. */
object Names {
    private fun sidecar(file: File) = File(file.path + ".name")

    fun title(file: File): String {
        val saved = sidecar(file).takeIf { it.exists() }?.readText()?.trim()
        if (!saved.isNullOrEmpty()) return saved
        return "Скан " + SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(file.lastModified()))
    }

    fun rename(file: File, title: String) {
        val clean = title.trim().take(60)
        if (clean.isEmpty()) sidecar(file).delete() else sidecar(file).writeText(clean)
    }

    fun delete(file: File) {
        sidecar(file).delete()
        file.delete()
    }

    /** Название, пригодное для имени файла при экспорте. */
    fun fileName(file: File) = title(file).replace(Regex("[^\\p{L}\\p{N} ._-]"), "-")
}
