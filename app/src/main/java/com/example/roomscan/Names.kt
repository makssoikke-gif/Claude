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

    /** Модель и всё, что лежит рядом с ней: название и страницы текстур. */
    fun files(file: File): List<File> =
        file.parentFile?.listFiles { f -> f.name == file.name || f.name.startsWith(file.name + ".") }.orEmpty().toList()

    fun texture(file: File, page: Int) = File("${file.path}.tex$page.jpg")

    fun delete(file: File) = files(file).forEach { it.delete() }

    /** Название, пригодное для имени файла при экспорте. */
    fun fileName(file: File) = title(file).replace(Regex("[^\\p{L}\\p{N} ._-]"), "-")
}
