package com.example.upscale

import android.os.VibrationEffect

// создано tools/splash/render.py из того же таймлайна, что и видео
class Beat(val at: Long, val primitive: Int, val scale: Float)

object SplashBeats {
    val all = listOf(
        Beat(10L, VibrationEffect.Composition.PRIMITIVE_QUICK_RISE, 0.55f),
        Beat(240L, VibrationEffect.Composition.PRIMITIVE_THUD, 0.45f),
        Beat(473L, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.8f),
        Beat(705L, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.55f),
        Beat(938L, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.35f),
        Beat(940L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.31f),
        Beat(1022L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.33f),
        Beat(1082L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.34f),
        Beat(1132L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f),
        Beat(1176L, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.58f),
        Beat(1216L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.38f),
        Beat(1252L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.39f),
        Beat(1316L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.42f),
        Beat(1344L, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.67f),
        Beat(1398L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.46f),
        Beat(1448L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.49f),
        Beat(1470L, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.75f),
        Beat(1518L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.53f),
        Beat(1570L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.55f),
        Beat(1598L, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.83f),
        Beat(1658L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.59f),
        Beat(1726L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.62f),
        Beat(1766L, VibrationEffect.Composition.PRIMITIVE_CLICK, 0.92f),
        Beat(1810L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.65f),
        Beat(1860L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.66f),
        Beat(1920L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.67f),
        Beat(2002L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.69f),
        Beat(2220L, VibrationEffect.Composition.PRIMITIVE_CLICK, 1f),
        Beat(2360L, VibrationEffect.Composition.PRIMITIVE_SLOW_RISE, 0.9f),
        Beat(2740L, VibrationEffect.Composition.PRIMITIVE_THUD, 1f),
        Beat(2810L, VibrationEffect.Composition.PRIMITIVE_CLICK, 1f),
        Beat(2910L, VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, 0.6f),
        Beat(3080L, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.7f),
        Beat(3200L, VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.5f),
        Beat(3300L, VibrationEffect.Composition.PRIMITIVE_TICK, 0.35f)
    )
}
