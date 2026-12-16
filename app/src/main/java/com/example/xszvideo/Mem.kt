package com.example.xszvideo

import android.os.SharedMemory
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Большой буфер вне Java-кучи. Обычный allocateDirect на Android живёт в куче ART и упирается в её предел,
 * а кадр 8K в RGB весит около 100 МБ, поэтому берём разделяемую память.
 */
class NativeBuf(val size: Int) : AutoCloseable {
    private val memory = SharedMemory.create("xsz", size)
    val buffer: ByteBuffer = memory.mapReadWrite().order(ByteOrder.nativeOrder())

    /** Независимый курсор по тому же буферу: для потоков. */
    fun view(): ByteBuffer = buffer.duplicate().order(ByteOrder.nativeOrder())

    override fun close() {
        SharedMemory.unmap(buffer)
        memory.close()
    }
}

/** Кадр RGB, по 3 байта на пиксель, строки подряд. */
class RgbImage(val width: Int, val height: Int, val mem: NativeBuf) {
    val rowBytes get() = width * 3
}

/** Пул кадров одного размера: выделять по 100 МБ на каждый кадр слишком дорого. */
class FramePool(val width: Int, val height: Int) : AutoCloseable {
    private val free = ArrayDeque<NativeBuf>()
    private val all = ArrayList<NativeBuf>()

    @Synchronized
    fun get(): RgbImage {
        val mem = free.removeLastOrNull() ?: NativeBuf(width * height * 3).also { all.add(it) }
        return RgbImage(width, height, mem)
    }

    @Synchronized
    fun put(image: RgbImage?) {
        if (image != null) free.addLast(image.mem)
    }

    @Synchronized
    override fun close() {
        all.forEach { runCatching { it.close() } }
        all.clear()
        free.clear()
    }
}
