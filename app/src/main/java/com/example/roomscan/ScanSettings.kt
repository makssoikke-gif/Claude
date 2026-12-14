package com.example.roomscan

import android.content.Intent
import com.example.roomscan.core.Volume

/** Настройки одного скана, выбранные перед запуском камеры. */
class ScanSettings(
    val mini: Boolean,
    /** Размер вокселя в метрах: чем меньше, тем подробнее и тяжелее. */
    val voxel: Float,
    /** 0 - только цвет точек, 1 - фото-текстуры, 2 - высокие. */
    val texture: Int,
    val neural: Boolean,
    val boxSize: Float,
    val removeTable: Boolean,
) {
    val imageWidth get() = intArrayOf(0, 1280, 1920)[texture]
    val pageSize get() = if (texture == 2) 4096 else 2048
    val maxKeyframes get() = if (texture == 2) 150 else 90

    fun volume() = if (mini) {
        Volume(voxel, maxDepth = 1.5f, maxBlocks = 12000, truncationBase = voxel * 3, truncationSlope = 0.005f)
    } else {
        Volume(voxel, truncationBase = maxOf(0.06f, voxel * 2.5f))
    }

    fun put(intent: Intent) = intent
        .putExtra(MINI, mini)
        .putExtra("voxel", voxel)
        .putExtra("texture", texture)
        .putExtra("neural", neural)
        .putExtra("box", boxSize)
        .putExtra("table", removeTable)

    companion object {
        const val MINI = "mini"

        fun from(intent: Intent) = ScanSettings(
            intent.getBooleanExtra(MINI, false),
            intent.getFloatExtra("voxel", 0.03f),
            intent.getIntExtra("texture", 1).coerceIn(0, 2),
            intent.getBooleanExtra("neural", true),
            intent.getFloatExtra("box", 0.4f),
            intent.getBooleanExtra("table", true),
        )
    }
}
