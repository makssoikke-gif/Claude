package com.example.roomscan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import com.example.roomscan.core.Mesh
import com.example.roomscan.core.Texturing
import com.example.roomscan.core.View
import java.io.File

/** Накладывает снимки на модель: пишет страницы текстур и переписывает файл модели. */
object TextureBaker {
    private const val PAGES = 3

    fun bake(mesh: Mesh, keys: List<Keyframes.Key>, file: File, settings: ScanSettings, progress: (String) -> Unit) {
        progress("Подбираю ракурсы для текстур…")
        val options = BitmapFactory.Options().apply { inSampleSize = 8 }
        val views = keys.map { key ->
            val small = BitmapFactory.decodeFile(key.file.path, options)
            val pixels = IntArray(small.width * small.height)
            small.getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
            val view = View(key.pose, key.fx, key.fy, key.cx, key.cy, key.width, key.height, pixels, small.width, small.height)
            small.recycle()
            view
        }
        val atlas = Texturing.build(mesh, views, settings.pageSize, PAGES)
        for (page in 0 until atlas.mesh.pageCount) {
            progress("Собираю текстуру ${page + 1} из ${atlas.mesh.pageCount}…")
            val bitmap = Bitmap.createBitmap(settings.pageSize, settings.pageSize, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xFF808080.toInt())
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            for ((view, blits) in atlas.blits.filter { it.page == page }.groupBy { it.view }) {
                val source = BitmapFactory.decodeFile(keys[view].file.path)
                val gain = blits.first().gain
                paint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setScale(gain[0], gain[1], gain[2], 1f) })
                for (b in blits) {
                    canvas.drawBitmap(
                        source,
                        Rect(b.srcX, b.srcY, b.srcX + b.srcW, b.srcY + b.srcH),
                        Rect(b.dstX, b.dstY, b.dstX + b.dstW, b.dstY + b.dstH),
                        paint,
                    )
                }
                source.recycle()
            }
            Names.texture(file, page).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            bitmap.recycle()
        }
        file.outputStream().buffered().use { atlas.mesh.save(it) }
    }
}
