package com.example.upscale

import android.content.Context

class Prefs(context: Context) {
    companion object { const val FUSION_THREADS = 6 }

    private val p = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    var model: String get() = p.getString("modelId", "general")!!; set(v) = p.edit().putString("modelId", v).apply()
    var side: Int get() = p.getInt("side", 1024); set(v) = p.edit().putInt("side", v).apply()
    var denoise: Int get() = p.getInt("denoise", 50); set(v) = p.edit().putInt("denoise", v).apply()
    var keepOriginal: Boolean get() = p.getBoolean("original", true); set(v) = p.edit().putBoolean("original", v).apply()
    var fullRes: Boolean get() = p.getBoolean("fullres", true); set(v) = p.edit().putBoolean("fullres", v).apply()
    var grid: Boolean get() = p.getBoolean("grid", false); set(v) = p.edit().putBoolean("grid", v).apply()
    var sound: Boolean get() = p.getBoolean("sound", true); set(v) = p.edit().putBoolean("sound", v).apply()
    var flash: Int get() = p.getInt("flash", 0); set(v) = p.edit().putInt("flash", v).apply()
    var timer: Int get() = p.getInt("timer", 0); set(v) = p.edit().putInt("timer", v).apply()

    var engine: Int get() = p.getInt("engine", CPU); set(v) = p.edit().putInt("engine", v).apply()
    var threads: Int get() = p.getInt("threads", 4); set(v) = p.edit().putInt("threads", v).apply()
    /** Ставится на время пробы GPU/NPU: если приложение упало, при следующем запуске это видно. */
    var probing: Int get() = p.getInt("probing", CPU); set(v) { p.edit().putInt("probing", v).commit() }

    /** Номер варианта GPU/NPU, прошедшего сверку с CPU; -1 если ещё не сверяли. */
    fun verified(id: String) = p.getInt("ok/$id", -1)
    fun setVerified(id: String, variant: Int) = p.edit().putInt("ok/$id", variant).apply()

    /** AI работает только при зуме строго больше этого; 0 значит всегда. */
    var aiFrom: Int get() = p.getInt("aiFrom", 6); set(v) = p.edit().putInt("aiFrom", v).apply()

    /** 0 Ultra HD, 1 фото, 2 AI фото */
    var mode: Int get() = p.getInt("mode", 2); set(v) = p.edit().putInt("mode", v).apply()
    /** 0 = 4:3, 1 = 16:9, 2 = 1:1 */
    var format: Int get() = p.getInt("format", 0); set(v) = p.edit().putInt("format", v).apply()

    /** Шумодав цветного шума: 0 выкл, 1 по ISO, 2 всегда. */
    var splash: Boolean get() = p.getBoolean("splash", true); set(v) = p.edit().putBoolean("splash", v).apply()
    var watermark: Boolean get() = p.getBoolean("watermark", false); set(v) = p.edit().putBoolean("watermark", v).apply()
    /** видео: формат "ширина x высота x fps" */
    var videoFormat: String get() = p.getString("vformat", "1920x1080x30")!!; set(v) = p.edit().putString("vformat", v).apply()
    var ois: Boolean get() = p.getBoolean("ois", true); set(v) = p.edit().putBoolean("ois", v).apply()
    var eis: Boolean get() = p.getBoolean("eis", true); set(v) = p.edit().putBoolean("eis", v).apply()
    var gyro: Boolean get() = p.getBoolean("gyro", false); set(v) = p.edit().putBoolean("gyro", v).apply()
    var horizon: Boolean get() = p.getBoolean("horizon", false); set(v) = p.edit().putBoolean("horizon", v).apply()
    var antiblur: Boolean get() = p.getBoolean("antiblur", false); set(v) = p.edit().putBoolean("antiblur", v).apply()
    var slowmo: Boolean get() = p.getBoolean("slowmo", true); set(v) = p.edit().putBoolean("slowmo", v).apply()
    /** нейрослоп: 0 выкл, 1 = 240p→480p, 2 = 120p→240p */
    var slop: Int get() = p.getInt("slop", 0); set(v) = p.edit().putInt("slop", v).apply()
    var chroma: Int get() = p.getInt("chroma", 1); set(v) = p.edit().putInt("chroma", v).apply()

    var burst: Boolean get() = p.getBoolean("burst", false); set(v) = p.edit().putBoolean("burst", v).apply()
    var burstFrames: Int get() = p.getInt("burstFrames", 6); set(v) = p.edit().putInt("burstFrames", v).apply()

    /** 0 выкл, 1 авто, 2 вручную */
    var colorMode: Int get() = p.getInt("colorMode", 0); set(v) = p.edit().putInt("colorMode", v).apply()
    fun color(key: String) = p.getInt("color_$key", 0)
    fun setColor(key: String, v: Int) = p.edit().putInt("color_$key", v).apply()

    val modelFile: String get() = if (model == "general") "general-dn$denoise.onnx" else "$model.onnx"
}

/** Модели в порядке показа; в настройках видны те, что попали в APK. */
val MODELS = listOf(
    "general" to "General v3: быстрая, универсальная",
    "clearreality" to "ClearReality: фото, естественнее General, быстрая",
    "nomosweb" to "NomosWebPhoto: фотореализм, средняя по скорости",
    "animevideov3" to "AnimeVideo v3: самая быстрая, рисунки и видеокадры",
    "swinir_s" to "SwinIR-S: для чистых фото, без дорисовки, медленная",
    "anime6b" to "Anime 6B: аниме и иллюстрации",
    "x2plus" to "x2plus: фотореализм, увеличение в 2 раза, тяжёлая",
    "x4plus" to "x4plus: дорисовывает текстуры, очень тяжёлая",
    "x4net" to "RealESRNet x4: мягче и без выдуманных текстур, очень тяжёлая",
    "bsrgan" to "BSRGAN: для сильно испорченных фото, очень тяжёлая",
    "scunet" to "SCUNet: только шумодав без увеличения, очень тяжёлая",
)
