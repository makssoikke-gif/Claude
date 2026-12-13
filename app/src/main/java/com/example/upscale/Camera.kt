package com.example.upscale

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.Executor

/** Одна открытая камера. Для переключения или паузы создаётся новый объект. */
@SuppressLint("MissingPermission")
class Camera(
    context: Context,
    front: Boolean,
    private val texture: SurfaceTexture,
    private val onReady: (String) -> Unit,
    private val onPhoto: (List<ByteArray>, Float) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(context.mainLooper)
    private val executor = Executor { handler.post(it) }

    private val id = manager.cameraIdList.firstOrNull {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
            if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.first()
    private val info = manager.getCameraCharacteristics(id)
    private val sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    private val isFront = front
    private val active: Rect = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
    private val hasFlash = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    private val zoomRange = if (Build.VERSION.SDK_INT >= 30) info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null

    /** Аппаратные границы зума; дальше до 30× режется программно. */
    val minZoom: Float = zoomRange?.lower ?: 1f
    val maxHardwareZoom: Float = zoomRange?.upper ?: 1f

    private val manualSupported = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    val isoRange: Range<Int>? = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE).takeIf { manualSupported }
    val timeRange: Range<Long>? = info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE).takeIf { manualSupported }
    val evRange: Range<Int> = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep: Float = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    private var manual = false
    private var ev = 0
    private var iso = 100
    private var time = 10_000_000L

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var normal: ImageReader? = null
    private var max: ImageReader? = null
    private var preview: Surface? = null
    private var request: CaptureRequest.Builder? = null
    private var zoom = 1f
    private var flash = 0
    private var busy = false
    private var closed = false
    /** последняя экспозиция, которую выбрала автоматика: от неё строится брекетинг */
    private var autoIso = 100
    private var autoTime = 10_000_000L
    private var bracket = false
    private var crop = 1f
    private var useFull = false
    /** Фокус и экспозиция заблокированы долгим нажатием. */
    private var locked = false
    private var lockId = 0
    private var expected = 1
    private var burstId = 0
    private val collected = mutableListOf<ByteArray>()
    /** Длинная сторона кадра сенсора для последнего снимка, в пикселях. */
    @Volatile var nativeSide = 0
        private set

    private fun largest(sizes: List<Size>) = sizes.maxByOrNull { it.width.toLong() * it.height }

    private fun normalSize(): Size {
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val all = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        // 4:3, как превью
        return largest(all.filter { it.width * 3 == it.height * 4 }) ?: largest(all)!!
    }

    private fun maxSize(): Size? {
        if (Build.VERSION.SDK_INT < 31) return null
        val map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION) ?: return null
        return largest(map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty() +
            map.getHighResolutionOutputSizes(ImageFormat.JPEG)?.toList().orEmpty())
    }

    private fun fail(message: String) { main.post { onError(message) } }

    init {
        handler.post {
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) {
                        if (closed) { d.close(); return }
                        device = d
                        start(maxSize())
                    }
                    override fun onDisconnected(d: CameraDevice) { d.close() }
                    override fun onError(d: CameraDevice, error: Int) { d.close(); fail("Ошибка камеры $error") }
                }, handler)
            } catch (e: Exception) {
                fail("Камера: ${e.message}")
            }
        }
    }

    /** Отдаёт всё, что пришло: один снимок или серию. */
    private fun deliver() {
        if (collected.isEmpty()) { busy = false; return }
        val frames = collected.toList()
        collected.clear()
        val factor = crop
        busy = false
        main.post { onPhoto(frames, factor) }
    }

    private fun reader(size: Size, images: Int) = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, images).apply {
        setOnImageAvailableListener({ src ->
            src.acquireNextImage()?.use { img ->
                val buf = img.planes[0].buffer
                collected.add(ByteArray(buf.remaining()).also { buf.get(it) })
                if (collected.size >= expected) deliver()
            }
        }, handler)
    }

    private fun start(maxSize: Size?) {
        val d = device ?: return
        try {
            normal?.close()
            max?.close()
            val size = normalSize()
            val n = reader(size, 9).also { normal = it }
            val m = maxSize?.let { reader(it, 1) }.also { max = it }
            texture.setDefaultBufferSize(1440, 1080)
            val p = preview ?: Surface(texture).also { preview = it }
            val outputs = mutableListOf(OutputConfiguration(p), OutputConfiguration(n.surface))
            if (Build.VERSION.SDK_INT >= 31 && m != null) {
                outputs.add(OutputConfiguration(m.surface).apply {
                    addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                })
            }
            d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed) return
                        session = s
                        try {
                            request = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                                addTarget(p)
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            }
                            repeat()
                            val best = maxSize ?: size
                            val label = "${best.width.toLong() * best.height / 1_000_000} Мп"
                            main.post { onReady(label) }
                        } catch (e: Exception) {
                            fail("Камера: ${e.message}")
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (maxSize != null) start(null) else fail("Не удалось запустить камеру")
                    }
                }))
        } catch (e: Exception) {
            if (maxSize != null) start(null) else fail("Камера: ${e.message}")
        }
    }

    private fun applySettings(r: CaptureRequest.Builder, ratio: Float, still: Boolean = false) {
        if (Build.VERSION.SDK_INT >= 30 && zoomRange != null) r.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        val ae = when {
            !hasFlash || flash == 0 || flash == 3 -> CaptureRequest.CONTROL_AE_MODE_ON
            flash == 1 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
            else -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        }
        r.set(CaptureRequest.CONTROL_AE_LOCK, locked)
        val isoLimits = isoRange
        val timeLimits = timeRange
        if (manual && isoLimits != null && timeLimits != null) {
            val exposure = time.coerceIn(timeLimits.lower, timeLimits.upper)
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            r.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoLimits.lower, isoLimits.upper))
            r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
            r.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, 33_333_333L))
            r.set(CaptureRequest.FLASH_MODE, when {
                hasFlash && flash == 3 -> CaptureRequest.FLASH_MODE_TORCH
                hasFlash && flash == 2 && still -> CaptureRequest.FLASH_MODE_SINGLE
                else -> CaptureRequest.FLASH_MODE_OFF
            })
        } else {
            r.set(CaptureRequest.CONTROL_AE_MODE, ae)
            r.set(CaptureRequest.FLASH_MODE,
                if (hasFlash && flash == 3) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev.coerceIn(evRange.lower, evRange.upper))
        }
    }

    private fun repeat(callback: CameraCaptureSession.CaptureCallback? = null) {
        val r = request ?: return
        applySettings(r, zoom.coerceIn(minZoom, maxHardwareZoom))
        session?.setRepeatingRequest(r.build(), callback ?: meter, handler)
    }

    private val meter = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
            if (q.get(CaptureRequest.CONTROL_AE_MODE) == CaptureRequest.CONTROL_AE_MODE_OFF) return
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { autoIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { autoTime = it }
        }
    }

    private fun safely(block: () -> Unit) {
        handler.post {
            if (closed) return@post
            try { block() } catch (e: Exception) { busy = false; fail("Камера: ${e.message}") }
        }
    }

    fun setZoom(value: Float) = safely { zoom = value; repeat() }
    fun setFlash(value: Int) = safely { flash = value; repeat() }
    fun setExposure(isManual: Boolean, evIndex: Int, isoValue: Int, nanos: Long) = safely {
        manual = isManual; ev = evIndex; iso = isoValue; time = nanos; repeat()
    }

    /** Фокус в точке, затем экспозиция и фокус замораживаются. */
    fun lock(x: Float, y: Float) {
        unlock()
        focus(x, y)
        safely {
            val id = ++lockId
            // автоэкспозиции нужно время подстроиться под новую точку
            handler.postDelayed({
                if (!closed && id == lockId) safely { locked = true; repeat() }
            }, 700)
        }
    }

    fun unlock() = safely { lockId++; if (locked) { locked = false; repeat() } }

    /** x, y: точка касания в долях кадра 4:3 (0..1). */
    fun focus(x: Float, y: Float) = safely {
        val r = request ?: return@safely
        val s = session ?: return@safely
        val sx: Float
        val sy: Float
        if (sensorOrientation == 270) { sx = 1 - y; sy = if (isFront) 1 - x else x }
        else { sx = y; sy = 1 - x }
        val half = active.width() / 20
        val cx = (active.width() * sx).toInt().coerceIn(half, active.width() - half)
        val cy = (active.height() * sy).toInt().coerceIn(half, active.height() - half)
        val area = arrayOf(MeteringRectangle(cx - half, cy - half, half * 2, half * 2, 999))
        if ((info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) r.set(CaptureRequest.CONTROL_AF_REGIONS, area)
        if ((info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) r.set(CaptureRequest.CONTROL_AE_REGIONS, area)
        r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        repeat()
        r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        s.capture(r.build(), null, handler)
        r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    /** rotation: поворот телефона в градусах (0, 90, 180, 270). false, если камера ещё занята. */
    fun shoot(total: Float, rotation: Int, frames: Int = 1, full: Boolean = false, hdr: Boolean = false): Boolean {
        if (busy || session == null) return false
        busy = true
        safely {
            bracket = hdr
            expected = if (hdr) 3 else frames
            useFull = full
            collected.clear()
            burstId++
            // серия снимается без вспышки: кадры должны быть с одной экспозицией
            if (expected > 1 || !hasFlash || flash == 0 || flash == 3 || manual) { capture(total, rotation); return@safely }
            // перед вспышкой даём автоэкспозиции сделать предвспышку
            val r = request!!
            var frames = 0
            var done = false
            val wait = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
                    if (done) return
                    frames++
                    val state = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (frames > 30 || (frames > 3 && state != CaptureResult.CONTROL_AE_STATE_PRECAPTURE)) {
                        done = true
                        safely { capture(total, rotation) }
                    }
                }
            }
            repeat(wait)
            r.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session!!.capture(r.build(), wait, handler)
            r.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
        }
        return true
    }

    private fun capture(total: Float, rotation: Int) {
        val d = device ?: return
        val s = session ?: return
        // полный сенсор не умеет 0.6×, там берём обычный режим
        val full = max?.takeIf { useFull && total >= 1f && expected == 1 }
        val target = full ?: normal ?: return
        nativeSide = maxOf(target.width, target.height)
        val ratio = if (full != null) 1f else total.coerceIn(minZoom, maxHardwareZoom)
        crop = (total / ratio).coerceAtLeast(1f)
        val r = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        r.addTarget(target.surface)
        // при блокировке камера не должна перефокусироваться перед снимком
        r.set(CaptureRequest.CONTROL_AF_MODE,
            if (locked) CaptureRequest.CONTROL_AF_MODE_AUTO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        if (locked) for (key in listOf(CaptureRequest.CONTROL_AF_REGIONS, CaptureRequest.CONTROL_AE_REGIONS))
            request?.get(key)?.let { r.set(key, it) }
        applySettings(r, ratio, true)
        val degrees = if (isFront) (sensorOrientation - rotation + 360) % 360 else (sensorOrientation + rotation) % 360
        r.set(CaptureRequest.JPEG_ORIENTATION, degrees)
        r.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
        if (Build.VERSION.SDK_INT >= 31 && full != null) {
            r.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
        }
        if (expected > 1 && !bracket) {
            r.set(CaptureRequest.CONTROL_AE_LOCK, true)
            r.set(CaptureRequest.CONTROL_AWB_LOCK, true)
        }
        val id = burstId
        val callback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureSequenceCompleted(s: CameraCaptureSession, sequenceId: Int, frameNumber: Long) {
                // если часть кадров потерялась, не ждём вечно
                handler.postDelayed({ if (busy && id == burstId) deliver() }, 3000)
            }
            override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
                safely { repeat() }
            }
            override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) {
                busy = false
                if (full != null) { fail("Полный сенсор не сработал, переключаюсь"); start(null) }
                else fail("Снимок не получился")
            }
        }
        if (bracket) {
            r.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            s.captureBurst(bracketRequests(r), callback, handler)
        } else if (expected > 1) s.captureBurst(List(expected) { r.build() }, callback, handler)
        else s.capture(r.build(), callback, handler)
    }

    /** Три экспозиции: тёмная для света, обычная, светлая для теней. */
    private fun bracketRequests(r: CaptureRequest.Builder): List<CaptureRequest> {
        val isoLimits = isoRange
        val timeLimits = timeRange
        val baseIso = if (manual) iso else autoIso
        val baseTime = if (manual) time else autoTime
        return listOf(0.25, 1.0, 4.0).mapIndexed { i, k ->
            if (isoLimits != null && timeLimits != null) {
                // сначала выдержка (не длиннее 1/15, чтобы не смазать), остальное чувствительностью
                val light = baseIso.toDouble() * baseTime * k
                val exposure = (baseTime * k).toLong().coerceIn(timeLimits.lower, maxOf(baseTime, 66_000_000L).coerceAtMost(timeLimits.upper))
                r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exposure)
                r.set(CaptureRequest.SENSOR_SENSITIVITY, (light / exposure).toInt().coerceIn(isoLimits.lower, isoLimits.upper))
                r.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exposure, 33_333_333L))
            } else if (evStep > 0f) {
                val steps = ((i - 1) * 2f / evStep).toInt()
                r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, (ev + steps).coerceIn(evRange.lower, evRange.upper))
            }
            r.build()
        }
    }

    fun close() {
        handler.post {
            closed = true
            device?.close()
            normal?.close()
            max?.close()
            preview?.release()
            thread.quitSafely()
        }
        // ждём освобождения, чтобы следующая камера получила свободный Surface
        thread.join(1500)
    }
}
