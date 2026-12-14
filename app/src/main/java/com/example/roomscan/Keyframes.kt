package com.example.roomscan

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import com.example.roomscan.core.Volume
import com.google.ar.core.Camera
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Снимки с камеры по ходу скана, из них потом собираются текстуры. */
class Keyframes(private val dir: File, private val settings: ScanSettings) {
    class Key(
        val file: File,
        val pose: FloatArray,
        val fx: Float,
        val fy: Float,
        val cx: Float,
        val cy: Float,
        val width: Int,
        val height: Int,
        val sharpness: Float,
    )

    private val keys = ArrayList<Key>()
    private val writer = Executors.newSingleThreadExecutor()
    private var lastCheck = 0L
    private var number = 0

    @Volatile var count = 0
        private set

    init {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    /** Вызывать из потока отрисовки. Берём кадр с нового ракурса или заметно более резкий. */
    @Synchronized
    fun consider(frame: Frame, camera: Camera, pose: Pose, box: FloatArray?) {
        if (frame.timestamp - lastCheck < 250_000_000L) return
        lastCheck = frame.timestamp
        val matrix = FloatArray(16)
        pose.toMatrix(matrix, 0)
        val spacing = if (box != null) box[3] * 0.35f else 0.3f
        val similar = keys.indices.firstOrNull { i ->
            val other = keys[i].pose
            val distance = Volume.length(matrix[12] - other[12], matrix[13] - other[13], matrix[14] - other[14])
            val facing = matrix[8] * other[8] + matrix[9] * other[9] + matrix[10] * other[10]
            distance < spacing && facing > 0.95f
        }
        if (similar == null && keys.size >= settings.maxKeyframes) return
        try {
            frame.acquireCameraImage().use { image ->
                val sharpness = sharpness(image)
                if (similar != null && sharpness < keys[similar].sharpness * 1.25f) return
                val width = image.width
                val height = image.height
                val bytes = nv21(image)
                val intrinsics = camera.imageIntrinsics
                val size = intrinsics.imageDimensions
                val sx = width.toFloat() / size[0]
                val sy = height.toFloat() / size[1]
                val file = File(dir, "${number++}.jpg")
                val key = Key(
                    file, matrix,
                    intrinsics.focalLength[0] * sx, intrinsics.focalLength[1] * sy,
                    intrinsics.principalPoint[0] * sx, intrinsics.principalPoint[1] * sy,
                    width, height, sharpness,
                )
                writer.execute {
                    file.outputStream().use {
                        YuvImage(bytes, ImageFormat.NV21, width, height, null)
                            .compressToJpeg(Rect(0, 0, width, height), 93, it)
                    }
                }
                if (similar == null) keys.add(key) else {
                    val old = keys[similar].file
                    writer.execute { old.delete() }
                    keys[similar] = key
                }
                count = keys.size
            }
        } catch (_: NotYetAvailableException) {
        }
    }

    /** Насколько резкий кадр: средний перепад яркости между соседями. */
    private fun sharpness(image: Image): Float {
        val plane = image.planes[0]
        val buffer = plane.buffer
        var sum = 0L
        var n = 0
        for (y in 8 until image.height - 8 step 9) for (x in 8 until image.width - 8 step 9) {
            val at = y * plane.rowStride + x * plane.pixelStride
            val here = buffer.get(at).toInt() and 255
            sum += abs(here - (buffer.get(at + plane.pixelStride).toInt() and 255)) +
                abs(here - (buffer.get(at + plane.rowStride).toInt() and 255))
            n++
        }
        return sum.toFloat() / maxOf(n, 1)
    }

    private fun nv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val out = ByteArray(width * height * 3 / 2)
        val (y, u, v) = image.planes
        val luma = y.buffer.duplicate()
        for (row in 0 until height) {
            luma.position(row * y.rowStride)
            luma.get(out, row * width, width)
        }
        var at = width * height
        val cb = u.buffer
        val cr = v.buffer
        for (row in 0 until height / 2) for (column in 0 until width / 2) {
            out[at++] = cr.get(row * v.rowStride + column * v.pixelStride)
            out[at++] = cb.get(row * u.rowStride + column * u.pixelStride)
        }
        return out
    }

    /** Ждёт запись файлов и отдаёт снимки. Вызывать, когда скан уже остановлен. */
    fun finish(): List<Key> {
        writer.submit {}.get(30, TimeUnit.SECONDS)
        return synchronized(this) { keys.filter { it.file.length() > 0 } }
    }

    fun close() = writer.shutdown()
}
