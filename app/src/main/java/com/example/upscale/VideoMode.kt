package com.example.upscale

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Range
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.pow

/** Пустая запись в галерее, в которую пишется ролик. */
class VideoFile(private val activity: Activity, suffix: String) {
    val name = "VID_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + suffix
    private val resolver = activity.applicationContext.contentResolver
    val uri: Uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/Camera")
        put(MediaStore.Video.Media.IS_PENDING, 1)
    })!!
    val file: ParcelFileDescriptor = resolver.openFileDescriptor(uri, "rw")!!

    fun finish(ok: Boolean) {
        file.close()
        if (ok) resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        else resolver.delete(uri, null, null)
    }
}

/**
 * Режим видео. Обычные форматы идут через GlPipe (там свои стабилизаторы), высокоскоростные
 * пишутся камерой прямо в кодировщик. Все методы вызываются из главного потока.
 */
@SuppressLint("MissingPermission")
class VideoMode(
    private val activity: Activity,
    private val container: FrameLayout,
    private val front: Boolean,
    private val onReady: (ratio: Float) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onSaved: (Uri) -> Unit,
    private val onStopped: () -> Unit,
) {
    private val prefs = Prefs(activity)
    private val manager = activity.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("video").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(activity.mainLooper)
    private val executor = Executor { handler.post(it) }

    private val id = manager.cameraIdList.firstOrNull {
        manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
            if (front) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
    } ?: manager.cameraIdList.first()
    private val info = manager.getCameraCharacteristics(id)
    private val sensorOrientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    val formats = VideoFormat.list(info)
    val format: VideoFormat = run {
        val wanted = formats.firstOrNull { it.key == prefs.videoFormat }
        val usual = formats.firstOrNull { it.key == "1920x1080x30" } ?: formats.first()
        // нейрослопу всё равно нужен крошечный кадр: берём лёгкий исходник
        if (prefs.slop > 0) formats.firstOrNull { it.key == "1280x720x30" } ?: usual else wanted ?: usual
    }

    private val zoomRange = if (Build.VERSION.SDK_INT >= 30) info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
    val minZoom = zoomRange?.lower ?: 1f
    private val maxZoom = zoomRange?.upper ?: 1f
    val evRange: Range<Int> = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
    val evStep = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
    private val isoRange = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE).takeIf {
        info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            ?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
    }
    private val timeRange = info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val hasOis = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
        ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
    val hasEis = info.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
        ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true
    private val hasFlash = info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    /** свои стабилизаторы работают только там, где кадр идёт через GlPipe, и на основной камере */
    val ownStabilizers = !format.high && !front

    private var view: TextureView? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var preview: Surface? = null
    private var input: Surface? = null
    private var pipe: GlPipe? = null
    private var stabilizer: Stabilizer? = null
    private var recorder: MediaRecorder? = null
    private var file: VideoFile? = null
    private var slop: NeuroSlop? = null
    private var highRecording = false
    @Volatile private var closed = false
    private var closing = false

    private var zoom = 1f
    private var torch = false
    private var ev = 0

    // антисмаз: своя экспозиция с короткой выдержкой
    private var autoIso = 100
    private var autoTime = 10_000_000L
    private var antiIso = 0
    private var antiTime = 0L
    private var target = 0f
    private var samples = 0

    var recording = false
        private set
    private var startedAt = 0L
    val seconds get() = if (recording) ((System.currentTimeMillis() - startedAt) / 1000).toInt() else 0

    /** Высота к ширине вертикального кадра. */
    val ratio = format.width.toFloat() / format.height

    fun start() {
        val v = TextureView(activity)
        view = v
        v.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = open(s)
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = resize(s)
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        container.addView(v, FrameLayout.LayoutParams(-1, -1))
        onReady(ratio)
    }

    private fun previewSize(): Pair<Int, Int> {
        if (format.high) return format.width to format.height
        val k = minOf(1f, 1080f / format.height)
        return (format.height * k).toInt() to (format.width * k).toInt()
    }

    private fun resize(s: SurfaceTexture) {
        val (w, h) = previewSize()
        s.setDefaultBufferSize(w, h)
    }

    private fun open(texture: SurfaceTexture) {
        if (closed) return
        resize(texture)
        val surface = Surface(texture).also { preview = it }
        if (format.high) connect(surface) else {
            val (w, h) = previewSize()
            val p = GlPipe(surface, w, h, format.height, format.width) { st ->
                val s = Surface(st)
                main.post { if (!closed) { input = s; connect(s) } else s.release() }
            }
            pipe = p
            if (ownStabilizers && (prefs.horizon || prefs.gyro)) {
                val size = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)!!
                val focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4f
                // поток 16:9 берёт всю ширину матрицы 4:3 и часть высоты
                val wide = format.width.toFloat() / format.height
                val usedWidth = minOf(size.width, size.height * wide)
                val s = Stabilizer(activity, prefs.horizon, prefs.gyro, focal / (usedWidth / wide), focal / usedWidth, wide)
                s.zoom = zoom
                stabilizer = s
                p.warp = { s.warp().let { GlPipe.Warp(it.roll, it.dx, it.dy, it.scale * digital()) } }
            } else p.warp = { GlPipe.Warp(scale = digital()) }
            if (ownStabilizers && prefs.antiblur && isoRange != null) p.meter = { meter(it) }
        }
    }

    private fun digital() = (zoom / maxZoom).coerceAtLeast(1f)

    private fun connect(target: Surface) {
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (closed) { d.close(); return }
                device = d
                configure(listOf(target), false)
            }
            override fun onDisconnected(d: CameraDevice) { d.close() }
            override fun onError(d: CameraDevice, error: Int) { d.close(); main.post { onStatus("Ошибка камеры $error") } }
        }, handler)
    }

    private fun configure(targets: List<Surface>, high: Boolean, ready: (() -> Unit)? = null) {
        val d = device ?: return
        try {
            val type = if (high) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
            d.createCaptureSession(SessionConfiguration(type, targets.map { OutputConfiguration(it) }, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (closed) return
                        session = s
                        try {
                            request = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                targets.forEach { addTarget(it) }
                                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                            }
                            highRecording = high
                            repeat()
                            ready?.let { main.post(it) }
                        } catch (e: Exception) {
                            main.post { fail("Камера: ${e.message}") }
                        }
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        main.post { fail("Камера не открыла формат ${format.sizeName} ${format.fps} fps") }
                    }
                }))
        } catch (e: Exception) {
            main.post { fail("Камера: ${e.message}") }
        }
    }

    private fun apply(r: CaptureRequest.Builder) {
        val ranges = info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty()
        val fps = if (highRecording) Range(format.fps, format.fps) else {
            val wanted = if (format.high) 30 else format.fps
            ranges.filter { it.upper == wanted }.maxByOrNull { it.lower }
        }
        fps?.let { r.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        if (Build.VERSION.SDK_INT >= 30 && zoomRange != null) r.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom.coerceIn(minZoom, maxZoom))
        r.set(CaptureRequest.FLASH_MODE, if (hasFlash && torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
        if (hasOis) r.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
            if (prefs.ois) CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON else CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
        if (hasEis) r.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
            if (prefs.eis && !highRecording) CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            else CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
        if (antiTime > 0L) {
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            r.set(CaptureRequest.SENSOR_SENSITIVITY, antiIso)
            r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, antiTime)
            r.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / format.fps)
        } else {
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev.coerceIn(evRange.lower, evRange.upper))
        }
    }

    private val measure = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, result: TotalCaptureResult) {
            if (antiTime > 0L) return
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { autoIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { autoTime = it }
        }
    }

    private fun repeat() {
        val r = request ?: return
        val s = session ?: return
        try {
            apply(r)
            if (highRecording && s is CameraConstrainedHighSpeedCaptureSession) {
                s.setRepeatingBurst(s.createHighSpeedRequestList(r.build()), measure, handler)
            } else s.setRepeatingRequest(r.build(), measure, handler)
        } catch (e: Exception) {
            main.post { onStatus("Камера: ${e.message}") }
        }
    }

    private fun update(block: () -> Unit) { handler.post { if (!closed) { block(); repeat() } } }

    /** Яркость кадра из GlPipe: сначала запоминаем, как выставила автоматика, потом держим сами. */
    private fun meter(luma: Float) = update {
        val iso = isoRange ?: return@update
        val time = timeRange ?: return@update
        val short = minOf(4_000_000L, 1_000_000_000L / format.fps)
        if (antiTime == 0L) {
            target += luma
            if (++samples < 8) return@update
            target = (target / samples).coerceIn(0.18f, 0.55f)
            antiTime = short
            antiIso = (autoIso.toDouble() * autoTime / short).toInt().coerceIn(iso.lower, iso.upper)
            return@update
        }
        val wanted = target * 2f.pow(ev * evStep / 2.2f)
        val k = (wanted / maxOf(luma, 0.02f)).pow(0.6f).coerceIn(0.8f, 1.25f)
        val light = antiIso.toDouble() * antiTime * k
        var exposure = short
        var sensitivity = light / exposure
        // темно и чувствительность кончилась: приходится удлинять выдержку
        if (sensitivity > iso.upper) exposure = (light / iso.upper).toLong().coerceAtMost(1_000_000_000L / format.fps)
        if (sensitivity < iso.lower) exposure = (light / iso.lower).toLong().coerceAtLeast(time.lower)
        sensitivity = light / exposure
        antiTime = exposure
        antiIso = sensitivity.toInt().coerceIn(iso.lower, iso.upper)
    }

    fun setZoom(value: Float) { stabilizer?.zoom = value; update { zoom = value } }
    fun setTorch(on: Boolean) = update { torch = on }
    fun setExposure(index: Int) = update { ev = index }

    /** x, y в долях вертикального кадра. */
    fun focus(x: Float, y: Float) = update {
        val r = request ?: return@update
        val s = session ?: return@update
        if (highRecording || (info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) == 0) return@update
        val active = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@update
        val sx = if (sensorOrientation == 270) 1 - y else y
        val sy = if (sensorOrientation == 270) (if (front) 1 - x else x) else 1 - x
        val half = active.width() / 20
        val cx = (active.width() * sx).toInt().coerceIn(half, active.width() - half)
        val cy = (active.height() * sy).toInt().coerceIn(half, active.height() - half)
        r.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(cx - half, cy - half, half * 2, half * 2, 999)))
        r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
        apply(r)
        r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        s.capture(r.build(), null, handler)
        r.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
    }

    private fun newRecorder() =
        if (Build.VERSION.SDK_INT >= 31) MediaRecorder(activity) else @Suppress("DEPRECATION") MediaRecorder()

    private fun hasAudio() = activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** rotation: поворот телефона (0, 90, 180, 270). false, если ещё не готово. */
    fun record(rotation: Int): Boolean {
        if (recording || session == null) return false
        return if (prefs.slop > 0) recordSlop(rotation) else recordNormal(rotation)
    }

    private fun recordSlop(rotation: Int): Boolean {
        val p = pipe ?: return false
        try {
            val s = NeuroSlop(activity, prefs.slop, rotation, if (hasAudio()) newRecorder() else null)
            slop = s
            s.start()
            p.startGrab(s.width, s.height, NeuroSlop.FPS) { s.add(it) }
            began()
            // дольше считать пришлось бы слишком долго
            main.postDelayed(limit, s.limit * 1000L)
            return true
        } catch (e: Exception) {
            onStatus("Запись не началась: ${e.message}")
            return false
        }
    }

    private val limit = Runnable { if (recording) { stop(); onStopped() } }

    private fun recordNormal(rotation: Int): Boolean {
        try {
            val slow = format.fps >= 90 && prefs.slowmo
            val audio = hasAudio() && !slow
            val out = VideoFile(activity, if (slow) "_SLOW" else "").also { file = it }
            val hevc = format.width > 1920 || format.fps > 60
            val rate = (format.width.toLong() * format.height * format.fps * (if (hevc) 0.12 else 0.17))
                .toLong().coerceIn(6_000_000L, 90_000_000L).toInt()
            val r = newRecorder().also { recorder = it }
            if (audio) r.setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
            r.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setOutputFile(out.file.fileDescriptor)
            r.setVideoEncoder(if (hevc) MediaRecorder.VideoEncoder.HEVC else MediaRecorder.VideoEncoder.H264)
            r.setVideoSize(format.width, format.height)
            r.setVideoFrameRate(if (slow) 30 else format.fps)
            if (slow) r.setCaptureRate(format.fps.toDouble())
            // при слоу-мо кадры идут реже: битрейт на секунду ролика меньше
            r.setVideoEncodingBitRate(if (slow) maxOf(rate / (format.fps / 30), 12_000_000) else rate)
            if (audio) {
                r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                r.setAudioEncodingBitRate(192_000)
                r.setAudioSamplingRate(48_000)
                r.setAudioChannels(2)
            }
            val hint = if (!format.high) (90 + rotation) % 360
                else if (front) (sensorOrientation - rotation + 360) % 360 else (sensorOrientation + rotation) % 360
            r.setOrientationHint(hint)
            r.prepare()
            if (format.high) {
                val target = preview ?: return false
                session?.close()
                session = null
                configure(listOf(target, r.surface), true) {
                    try { r.start() } catch (e: Exception) { fail("Запись не началась: ${e.message}"); onStopped() }
                }
            } else {
                r.start()
                pipe?.startEncoder(r.surface, format.width, format.height)
            }
            began()
            return true
        } catch (e: Exception) {
            discard()
            onStatus("Запись не началась: ${e.message}")
            return false
        }
    }

    private fun began() {
        recording = true
        startedAt = System.currentTimeMillis()
    }

    private fun discard() {
        recorder?.release()
        recorder = null
        file?.finish(false)
        file = null
        recording = false
    }

    fun stop() {
        if (!recording) return
        recording = false
        main.removeCallbacks(limit)
        pipe?.stopOutputs()
        slop?.let {
            slop = null
            it.finish()
            return
        }
        if (format.high) try { session?.stopRepeating() } catch (_: Exception) {}
        val ok = try { recorder?.stop(); true } catch (e: RuntimeException) { false }
        recorder?.release()
        recorder = null
        file?.let {
            it.finish(ok)
            if (ok) onSaved(it.uri) else onStatus("Слишком короткий ролик")
        }
        file = null
        // высокоскоростной сеанс был только на время записи
        if (format.high && !closed && !closing) preview?.let { target ->
            session?.close()
            session = null
            configure(listOf(target), false)
        }
    }

    private fun fail(message: String) {
        if (recording) { recording = false; discard(); onStopped() }
        onStatus(message)
    }

    fun release() {
        closing = true
        stop()
        closed = true
        main.removeCallbacksAndMessages(null)
        stabilizer?.release()
        stabilizer = null
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post { device?.close(); done.countDown() }
        done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
        thread.quitSafely()
        pipe?.release()
        pipe = null
        input?.release()
        preview?.release()
        view?.let { container.removeView(it) }
        view = null
    }
}
