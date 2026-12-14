package com.example.roomscan

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.Image
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.example.roomscan.core.DepthFrame
import com.example.roomscan.core.Fusion
import com.example.roomscan.core.Mesher
import com.example.roomscan.core.Volume
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingFailureReason
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.min

class ScanActivity : Activity(), GLSurfaceView.Renderer {
    private lateinit var surface: GLSurfaceView
    private lateinit var status: TextView
    private val renderer = ScanRenderer()
    private lateinit var settings: ScanSettings
    private lateinit var volume: Volume
    private var keyframes: Keyframes? = null
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private var useNet = true
    @Volatile private var netState = ""
    @Volatile private var aimed = true
    @Volatile private var view = VIEW_POINTS

    @Volatile private var session: Session? = null
    @Volatile private var scanning = false
    private var installRequested = false
    private var saving = false
    private var viewportWidth = 1
    private var viewportHeight = 1

    // только поток отрисовки
    private var anchor: Anchor? = null
    private var lastDepthTime = 0L
    private var speed = 0f
    private var turn = 0f
    private var previousPose: Pose? = null
    private var previousTime = 0L
    private var tooFast = false
    private var lastStatus = 0L
    private val poses = ArrayDeque<Pair<Long, Pose>>()
    private var depthFrames = 0
    private var trustedPercent = 0
    private var depthState = "ждём"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = ScanSettings.from(intent)
        useNet = settings.neural
        netState = NetHolder.net?.name ?: "не загружена"
        volume = settings.volume()
        keyframes = if (settings.texture == 0) null else Keyframes(File(cacheDir, "keys"), settings)
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(3)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(this@ScanActivity)
        }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(12), dp(10), dp(12), dp(10))
            text = "Запуск камеры…"
        }
        lateinit var start: android.widget.Button
        start = button("● Старт") {
            scanning = !scanning
            start.text = if (scanning) "❚❚ Пауза" else "● Старт"
        }
        lateinit var look: android.widget.Button
        look = button("Вид: точки") {
            view = (view + 1) % 3
            look.text = "Вид: " + arrayOf("точки", "меш", "чисто")[view]
            volume.meshWanted = view == VIEW_MESH
            if (view == VIEW_MESH && !saving) worker.execute { volume.refreshPreview() }
        }
        val done = button("✓ Готово") { finishScan() }
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(20))
            addView(buttonRow(start, look, done))
        }
        setContentView(FrameLayout(this).apply {
            addView(surface)
            addView(status, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            if (settings.mini) addView(TextView(this@ScanActivity).apply {
                text = "+"
                textSize = 36f
                setTextColor(0xCCFFFFFF.toInt())
            }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        })
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        try {
            if (session == null) {
                val install = ArCoreApk.getInstance().requestInstall(this, !installRequested)
                if (install == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return
                }
                val created = Session(this)
                if (!created.isDepthModeSupported(Config.DepthMode.RAW_DEPTH_ONLY)) {
                    created.close()
                    fail("Этот телефон не поддерживает ARCore Depth")
                    return
                }
                created.configure(Config(created).apply {
                    depthMode = Config.DepthMode.RAW_DEPTH_ONLY
                    focusMode = Config.FocusMode.AUTO
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    planeFindingMode = Config.PlaneFindingMode.DISABLED
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                })
                chooseCamera(created)
                session = created
            }
            session?.resume()
            surface.onResume()
        } catch (e: Exception) {
            fail("Не удалось запустить ARCore: ${e.javaClass.simpleName}")
        }
    }

    override fun onPause() {
        super.onPause()
        surface.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        keyframes?.close()
        worker.shutdown()
        session?.close()
        session = null
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) fail("Без доступа к камере сканировать нельзя")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (saving) return
        if (volume.points.isEmpty()) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setMessage("Выйти без сохранения?")
            .setPositiveButton("Выйти") { _, _ -> finish() }
            .setNegativeButton("Остаться", null)
            .show()
    }

    /** Для чётких текстур берём у камеры кадр побольше, чем стандартные 640x480. */
    private fun chooseCamera(session: Session) {
        val width = settings.imageWidth
        if (width == 0) return
        val configs = session.getSupportedCameraConfigs(CameraConfigFilter(session))
        val best = configs.filter { it.imageSize.width <= width }
            .maxWithOrNull(compareBy({ it.imageSize.width * it.imageSize.height }, { -it.fpsRange.upper }))
        if (best != null) session.cameraConfig = best
    }

    private fun fail(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    private fun finishScan() {
        if (saving) return
        if (volume.points.isEmpty()) {
            Toast.makeText(this, "Пока нечего сохранять", Toast.LENGTH_SHORT).show()
            return
        }
        saving = true
        scanning = false
        status.text = "Строю модель, подождите…"
        worker.execute {
            try {
                var mesh = Mesher.build(volume, minPieceTriangles = if (settings.mini) 300 else 150)
                if (settings.mini && settings.removeTable) mesh = mesh.withoutBelow(mesh.floorY + 0.008f)
                check(mesh.triangleCount > 0) { "слишком мало данных" }
                val file = File(filesDir, "scan_${System.currentTimeMillis()}.mesh")
                // сначала сохраняем без текстур: если на них не хватит памяти, скан не пропадёт
                file.outputStream().buffered().use { mesh.save(it) }
                val keys = keyframes?.finish().orEmpty()
                var warning: String? = null
                if (keys.isNotEmpty()) {
                    // объём больше не нужен, а память под текстуры нужна
                    volume.blocks.clear()
                    volume.points.clear()
                    volume.meshes.clear()
                    try {
                        TextureBaker.bake(mesh, keys, file, settings) { report(it, force = true) }
                    } catch (e: Throwable) {
                        warning = "Текстуры не получились (${e.javaClass.simpleName}), модель сохранена с цветом"
                        file.outputStream().buffered().use { mesh.save(it) }
                    }
                }
                runOnUiThread {
                    warning?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
                    if (isDestroyed) return@runOnUiThread
                    startActivity(Intent(this, ViewerActivity::class.java).putExtra(ViewerActivity.EXTRA_FILE, file.name))
                    finish()
                }
            } catch (e: Throwable) {
                runOnUiThread {
                    saving = false
                    status.text = "Не получилось сохранить: ${e.message}. Отсканируйте ещё и нажмите «Готово»."
                }
            }
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) = renderer.create()

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewportWidth = width
        viewportHeight = height
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val session = session ?: return
        try {
            @Suppress("DEPRECATION")
            val rotation = windowManager.defaultDisplay.rotation
            session.setDisplayGeometry(rotation, viewportWidth, viewportHeight)
            session.setCameraTextureName(renderer.cameraTexture)
            val frame = session.update()
            renderer.drawCamera(frame)
            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                previousPose = null
                report(trackingHint(camera), force = false)
                return
            }
            // начало координат скана - место старта; якорь компенсирует поправки ARCore
            val origin = anchor ?: session.createAnchor(Pose.makeTranslation(camera.pose.tx(), camera.pose.ty(), camera.pose.tz()))
                .also { anchor = it }
            if (origin.trackingState != TrackingState.TRACKING) return
            if (scanning) capture(frame, camera, origin.pose)
            // во время сохранения объём освобождается, рисовать его уже нечего
            if (!saving) {
                val matrix = FloatArray(16)
                val projection = FloatArray(16)
                val model = FloatArray(16)
                camera.getViewMatrix(matrix, 0)
                camera.getProjectionMatrix(projection, 0, 0.05f, 30f)
                origin.pose.toMatrix(model, 0)
                val mvp = renderer.matrix(matrix, projection, model)
                if (view == VIEW_POINTS) renderer.drawPoints(volume.points, mvp, viewportHeight)
                if (view == VIEW_MESH) renderer.drawMesh(volume.meshes, mvp)
                volume.box?.let { renderer.drawBox(it, mvp) }
                report(
                    when {
                        volume.isFull -> "Память скана заполнена - нажмите «Готово»"
                        !scanning && settings.mini -> "Наведите крестик на предмет и нажмите «Старт»"
                        !scanning -> "Наведите камеру на комнату и нажмите «Старт»"
                        tooFast -> "Медленнее!"
                        !aimed -> "Наведите крестик на предмет (30-60 см)"
                        settings.mini -> "Обойдите предмет со всех сторон и сверху"
                        else -> "Идёт скан. Красное - пройдите ещё, зелёное - готово"
                    } + if (!scanning) "" else
                        "\nГлубина: $depthState · кадров $depthFrames · надёжно $trustedPercent%" +
                            (keyframes?.let { " · фото ${it.count}" } ?: "") +
                            "\nНейросеть: " + if (useNet) netState else "выключена",
                    force = false,
                )
            }
        } catch (e: Exception) {
            report("Ошибка камеры: ${e.javaClass.simpleName}", force = false)
        }
    }

    private fun report(text: String, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastStatus < 300) return
        lastStatus = now
        runOnUiThread { status.text = text }
    }

    private fun trackingHint(camera: Camera) = when (camera.trackingFailureReason) {
        TrackingFailureReason.INSUFFICIENT_LIGHT -> "Слишком темно - включите свет"
        TrackingFailureReason.EXCESSIVE_MOTION -> "Слишком быстро - двигайтесь плавнее"
        TrackingFailureReason.INSUFFICIENT_FEATURES -> "Камере не за что зацепиться - наведите на предметы"
        else -> "Определяю положение… медленно поводите телефоном"
    }

    private fun capture(frame: Frame, camera: Camera, origin: Pose) {
        // карта глубины приходит с опозданием, поэтому помним, где камера была недавно
        val current = origin.inverse().compose(camera.pose)
        poses.addLast(frame.timestamp to current)
        while (poses.size > 90) poses.removeFirst()
        if (saving) return
        // снимки для текстур только когда телефон движется плавно, иначе они смазаны
        if (speed < 0.35f && turn < 0.6f && (!settings.mini || volume.box != null)) {
            keyframes?.consider(frame, camera, current, volume.box)
        }
        if (busy.get()) return
        try {
            frame.acquireRawDepthImage16Bits().use { depth ->
                if (depth.timestamp == lastDepthTime) return
                lastDepthTime = depth.timestamp
                val (time, pose) = poses.minByOrNull { abs(it.first - depth.timestamp) } ?: return
                if (abs(time - depth.timestamp) > 100_000_000L) {
                    depthState = "кадр устарел"
                    return
                }
                if (movedTooFast(pose, depth.timestamp)) return
                frame.acquireRawDepthConfidenceImage().use { confidence ->
                    frame.acquireCameraImage().use { image ->
                        var data = copy(frame, camera, pose, depth, confidence, image)
                        val network = if (useNet) NetHolder.net else null
                        val input = network?.let { DepthNet.prepare(image) }
                        val mapping = corners(frame)
                        depthFrames++
                        trustedPercent = data.confidence.count { (it.toInt() and 255) >= Volume.MIN_CONFIDENCE } *
                            100 / data.confidence.size
                        depthState = "есть"
                        busy.set(true)
                        worker.execute {
                            try {
                                if (network != null && input != null) {
                                    data = enhance(network, input, mapping, data)
                                }
                                if (settings.mini && volume.box == null) placeBox(data)
                                if (!settings.mini || volume.box != null) volume.integrate(data)
                            } finally {
                                busy.set(false)
                            }
                        }
                    }
                }
            }
        } catch (_: NotYetAvailableException) {
            // глубина появляется не сразу: нужно немного подвигать телефоном
            if (depthFrames == 0) depthState = "ещё нет, двигайте телефон вбок"
        }
    }

    private fun enhance(network: DepthNet, input: FloatArray, mapping: FloatArray, data: DepthFrame): DepthFrame =
        try {
            val started = System.currentTimeMillis()
            val output = network.run(input)
            val sampled = DepthNet.sample(output, mapping, data.width, data.height)
            val fused = Fusion.fuse(data, sampled)
            netState = "${network.name}, ${System.currentTimeMillis() - started} мс" +
                if (fused == null) " · мало опорных точек" else ""
            fused ?: data
        } catch (e: Throwable) {
            netState = "ошибка: ${e.message?.take(80)}"
            NetHolder.drop(network)
            data
        }

    /** Углы карты глубины на CPU-картинке (0..1): связь координат линейная, трёх точек достаточно. */
    private fun corners(frame: Frame): FloatArray {
        val corners = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val mapped = FloatArray(6)
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, corners, Coordinates2d.IMAGE_NORMALIZED, mapped)
        return mapped
    }

    /** Куб мини-скана ставится на то, что сейчас в центре кадра. */
    private fun placeBox(data: DepthFrame) {
        val values = ArrayList<Int>()
        for (v in data.height * 2 / 5 until data.height * 3 / 5) for (u in data.width * 2 / 5 until data.width * 3 / 5) {
            val i = v * data.width + u
            val mm = data.depthMm[i].toInt() and 0xffff
            if ((data.confidence[i].toInt() and 255) >= Volume.MIN_CONFIDENCE && mm in 200..1200) values.add(mm)
        }
        aimed = values.size >= 20
        if (!aimed) return
        values.sort()
        val half = settings.boxSize / 2
        val distance = values[values.size / 2] * 0.001f + half * 0.4f
        val m = data.pose
        volume.box = floatArrayOf(m[12] - m[8] * distance, m[13] - m[9] * distance, m[14] - m[10] * distance, half)
    }

    /** Смазанные кадры портят модель, поэтому при резких движениях пропускаем их. */
    private fun movedTooFast(pose: Pose, time: Long): Boolean {
        val last = previousPose
        val seconds = (time - previousTime) * 1e-9f
        previousPose = pose
        previousTime = time
        tooFast = false
        speed = 0f
        turn = 0f
        if (last == null || seconds <= 0f || seconds > 1f) return false
        val dx = pose.tx() - last.tx()
        val dy = pose.ty() - last.ty()
        val dz = pose.tz() - last.tz()
        speed = Volume.length(dx, dy, dz) / seconds
        val dot = abs(pose.qx() * last.qx() + pose.qy() * last.qy() + pose.qz() * last.qz() + pose.qw() * last.qw())
        turn = 2f * acos(min(1f, dot)) / seconds
        tooFast = speed > 0.9f || turn > 1.4f
        return tooFast
    }

    private fun copy(frame: Frame, camera: Camera, pose: Pose, depth: Image, confidence: Image, image: Image): DepthFrame {
        val w = depth.width
        val h = depth.height
        val depthPlane = depth.planes[0]
        val depthBuffer = depthPlane.buffer.order(ByteOrder.nativeOrder())
        val confidencePlane = confidence.planes[0]
        val confidenceBuffer = confidencePlane.buffer
        val millimeters = ShortArray(w * h)
        val trust = ByteArray(w * h)
        for (v in 0 until h) for (u in 0 until w) {
            millimeters[v * w + u] = depthBuffer.getShort(v * depthPlane.rowStride + u * depthPlane.pixelStride)
            trust[v * w + u] = confidenceBuffer.get(v * confidencePlane.rowStride + u * confidencePlane.pixelStride)
        }

        val intrinsics = camera.textureIntrinsics
        val size = intrinsics.imageDimensions
        val sx = w.toFloat() / size[0]
        val sy = h.toFloat() / size[1]

        // связь координат глубины и CPU-картинки линейная: достаточно трёх углов
        val corners = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f)
        val mapped = FloatArray(6)
        frame.transformCoordinates2d(Coordinates2d.TEXTURE_NORMALIZED, corners, Coordinates2d.IMAGE_PIXELS, mapped)
        val cw = w * 2
        val ch = h * 2
        val colors = IntArray(cw * ch)
        val (yPlane, uPlane, vPlane) = image.planes
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        for (j in 0 until ch) for (i in 0 until cw) {
            val a = (i + 0.5f) / cw
            val b = (j + 0.5f) / ch
            val x = (mapped[0] + a * (mapped[2] - mapped[0]) + b * (mapped[4] - mapped[0])).toInt().coerceIn(0, image.width - 1)
            val y = (mapped[1] + a * (mapped[3] - mapped[1]) + b * (mapped[5] - mapped[1])).toInt().coerceIn(0, image.height - 1)
            val luma = (yBuffer.get(y * yPlane.rowStride + x * yPlane.pixelStride).toInt() and 255).toFloat()
            val chroma = y / 2 * uPlane.rowStride + x / 2 * uPlane.pixelStride
            val chromaV = y / 2 * vPlane.rowStride + x / 2 * vPlane.pixelStride
            val cb = (uBuffer.get(chroma).toInt() and 255) - 128
            val cr = (vBuffer.get(chromaV).toInt() and 255) - 128
            val r = (luma + 1.402f * cr).toInt().coerceIn(0, 255)
            val g = (luma - 0.344f * cb - 0.714f * cr).toInt().coerceIn(0, 255)
            val bl = (luma + 1.772f * cb).toInt().coerceIn(0, 255)
            colors[j * cw + i] = (r shl 16) or (g shl 8) or bl
        }

        val matrix = FloatArray(16)
        pose.toMatrix(matrix, 0)
        val focal = intrinsics.focalLength
        val center = intrinsics.principalPoint
        // пиксель (0,0) - это центр первого пикселя, отсюда сдвиг на половину
        return DepthFrame(
            w, h, millimeters, trust,
            focal[0] * sx, focal[1] * sy, center[0] * sx - 0.5f, center[1] * sy - 0.5f,
            matrix, colors, cw, ch,
        )
    }

    private companion object {
        const val VIEW_POINTS = 0
        const val VIEW_MESH = 1
    }
}
