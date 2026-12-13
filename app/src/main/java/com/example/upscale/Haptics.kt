package com.example.upscale

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Вибрация заставки. Берёт лучшее, что умеет мотор: фирменные «примитивы» (щелчок, удар, разгон),
 * иначе импульсы с регулировкой силы, иначе простые короткие.
 */
class Haptics(context: Context) {
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    private fun supports(primitive: Int) =
        Build.VERSION.SDK_INT >= 31 && vibrator.areAllPrimitivesSupported(primitive)

    val level: String = when {
        !vibrator.hasVibrator() -> "нет вибромотора"
        supports(VibrationEffect.Composition.PRIMITIVE_CLICK) -> "примитивы (щелчки, удары, разгон)"
        vibrator.hasAmplitudeControl() -> "импульсы с регулировкой силы"
        else -> "простые импульсы"
    }

    fun play(beat: Beat) {
        if (!vibrator.hasVibrator()) return
        val effect = if (supports(beat.primitive)) {
            VibrationEffect.startComposition().addPrimitive(beat.primitive, beat.scale).compose()
        } else {
            val ms = when (beat.primitive) {
                VibrationEffect.Composition.PRIMITIVE_THUD -> 60L
                VibrationEffect.Composition.PRIMITIVE_SLOW_RISE -> 220L
                VibrationEffect.Composition.PRIMITIVE_QUICK_RISE,
                VibrationEffect.Composition.PRIMITIVE_QUICK_FALL -> 90L
                VibrationEffect.Composition.PRIMITIVE_CLICK -> 18L
                else -> 10L
            }
            val strength = if (vibrator.hasAmplitudeControl()) (beat.scale * 255).toInt().coerceIn(1, 255)
                           else VibrationEffect.DEFAULT_AMPLITUDE
            VibrationEffect.createOneShot(ms, strength)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_MEDIA))
        } else {
            vibrator.vibrate(effect)
        }
    }

    fun stop() = vibrator.cancel()
}
