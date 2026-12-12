package com.example.upscale

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor

/** Задняя камера: превью и снимок в наибольшем разрешении, которое отдаёт система. */
@SuppressLint("MissingPermission")
class Camera(
    context: Context,
    private val texture: SurfaceTexture,
    private val onStatus: (String) -> Unit,
    private val onPhoto: (ByteArray) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private val id = manager.cameraIdList.first {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
            CameraCharacteristics.LENS_FACING_BACK
    }
    private val info = manager.getCameraCharacteristics(id)
    private val orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    private var maxMode = false
    private var closed = false
    private var busy = false

    private fun largestNormal(): Size {
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val sizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        return sizes.maxBy { it.width.toLong() * it.height }
    }

    /** Режим полного сенсора (Android 12+), если прошивка открывает его сторонним приложениям. */
    private fun largestMaxMode(): Size? {
        if (Build.VERSION.SDK_INT < 31) return null
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: return null
        val sizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        return sizes.maxByOrNull { it.width.toLong() * it.height }
    }

    fun open() {
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (closed) { d.close(); return }
                device = d
                start(largestMaxMode() != null)
            }
            override fun onDisconnected(d: CameraDevice) { d.close() }
            override fun onError(d: CameraDevice, error: Int) { d.close(); onStatus("Ошибка камеры $error") }
        }, handler)
    }

    private fun start(tryMax: Boolean) {
        val d = device ?: return
        try {
            maxMode = tryMax
            val size = if (tryMax) largestMaxMode()!! else largestNormal()
            reader?.close()
            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            reader = r
            r.setOnImageAvailableListener({ src ->
                src.acquireNextImage()?.use { img ->
                    val buf = img.planes[0].buffer
                    busy = false
                    onPhoto(ByteArray(buf.remaining()).also { buf.get(it) })
                }
            }, handler)
            texture.setDefaultBufferSize(1440, 1080)
            val p = preview ?: Surface(texture).also { preview = it }
            val outputs = listOf(OutputConfiguration(p), OutputConfiguration(r.surface))
            if (Build.VERSION.SDK_INT >= 31 && tryMax) {
                outputs[1].addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
            }
            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        req.addTarget(p)
                        req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        s.setRepeatingRequest(req.build(), null, handler)
                        onStatus("Снимок: ${size.width}×${size.height} (${size.width.toLong() * size.height / 1_000_000} Мп)")
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (tryMax) start(false) else onStatus("Не удалось запустить камеру")
                    }
                }))
        } catch (e: Exception) {
            if (tryMax) start(false) else onStatus("Камера: ${e.message}")
        }
    }

    fun shoot() {
        handler.post {
            val d = device ?: return@post
            val s = session ?: return@post
            val r = reader ?: return@post
            if (busy) return@post
            try {
                val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                req.addTarget(r.surface)
                req.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                req.set(CaptureRequest.JPEG_ORIENTATION, orientation)
                req.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
                if (Build.VERSION.SDK_INT >= 31 && maxMode) {
                    req.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
                busy = true
                s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) {
                        busy = false
                        if (maxMode) { onStatus("Полное разрешение не сработало, переключаюсь"); start(false) }
                        else onStatus("Снимок не получился")
                    }
                }, handler)
            } catch (e: Exception) {
                busy = false
                onStatus("Камера: ${e.message}")
            }
        }
    }

    fun close() {
        handler.post {
            closed = true
            device?.close()
            reader?.close()
            preview?.release()
            thread.quitSafely()
        }
    }
}
