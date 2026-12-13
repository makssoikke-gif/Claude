package com.example.upscale

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.*

/**
 * Свои стабилизаторы: горизонт по датчику гравитации и гасящий тряску по гироскопу.
 * fx, fy: фокусное расстояние в долях ширины и высоты вертикального кадра.
 */
class Stabilizer(context: Context, private val horizon: Boolean, private val gyro: Boolean,
    private val fx: Float, private val fy: Float, aspect: Float) : SensorEventListener {

    private val manager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("sensors").apply { start() }

    private val horizonScale = if (horizon) cos(LIMIT) + aspect * sin(LIMIT) else 1f
    private val gyroScale = if (gyro) 1.14f else 1f

    /** Постоянный кроп, чтобы картинка не «дышала». */
    val scale = horizonScale * gyroScale

    @Volatile var zoom = 1f
    @Volatile private var roll = 0f
    @Volatile private var dx = 0f
    @Volatile private var dy = 0f

    private var angleX = 0f
    private var angleY = 0f
    private var smoothX = 0f
    private var smoothY = 0f
    private var last = 0L

    init {
        val handler = Handler(thread.looper)
        if (horizon) (manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
            ?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, handler) }
        if (gyro) manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?.let { manager.registerListener(this, it, 5000 /* 200 Гц: выше нужно отдельное разрешение */, handler) }
    }

    fun warp() = GlPipe.Warp(roll, dx, dy, scale)

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val dt = if (last == 0L) 0f else ((e.timestamp - last) / 1e9f).coerceIn(0f, 0.05f)
            last = e.timestamp
            angleX += e.values[0] * dt
            angleY += e.values[1] * dt
            // плавный путь камеры: медленные повороты проходят, дрожь остаётся снаружи
            val k = dt / (0.35f + dt)
            smoothX += (angleX - smoothX) * k
            smoothY += (angleY - smoothY) * k
            val room = (1 - 1 / gyroScale) / 2 / horizonScale
            dx = (-tan(smoothY - angleY) * fx * zoom / scale).coerceIn(-room, room)
            dy = (tan(smoothX - angleX) * fy * zoom / scale).coerceIn(-room, room)
            // упёрлись в край: подтягиваем «плавный путь», иначе картинка залипнет
            smoothX = smoothX.coerceIn(angleX - MAX, angleX + MAX)
            smoothY = smoothY.coerceIn(angleY - MAX, angleY + MAX)
        } else {
            val x = e.values[0]
            val y = e.values[1]
            // телефон лежит плашмя: горизонта нет
            val target = if (hypot(x, y) < 3f) 0f else {
                val angle = atan2(x, y)
                val quarter = (PI / 2).toFloat()
                (angle - (angle / quarter).roundToInt() * quarter).coerceIn(-LIMIT, LIMIT)
            }
            roll += (target - roll) * 0.35f
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun release() {
        manager.unregisterListener(this)
        thread.quitSafely()
    }

    private companion object {
        /** горизонт держим при наклоне до 20° */
        const val LIMIT = 0.349f
        const val MAX = 0.1f
    }
}
