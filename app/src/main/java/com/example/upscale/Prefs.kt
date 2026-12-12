package com.example.upscale

import android.content.Context

class Prefs(context: Context) {
    private val p = context.getSharedPreferences("camera", Context.MODE_PRIVATE)

    var model: Int get() = p.getInt("model", 0); set(v) = p.edit().putInt("model", v).apply()
    var side: Int get() = p.getInt("side", 1024); set(v) = p.edit().putInt("side", v).apply()
    var denoise: Int get() = p.getInt("denoise", 50); set(v) = p.edit().putInt("denoise", v).apply()
    var keepOriginal: Boolean get() = p.getBoolean("original", true); set(v) = p.edit().putBoolean("original", v).apply()
    var fullRes: Boolean get() = p.getBoolean("fullres", true); set(v) = p.edit().putBoolean("fullres", v).apply()
    var grid: Boolean get() = p.getBoolean("grid", false); set(v) = p.edit().putBoolean("grid", v).apply()
    var sound: Boolean get() = p.getBoolean("sound", true); set(v) = p.edit().putBoolean("sound", v).apply()
    var flash: Int get() = p.getInt("flash", 0); set(v) = p.edit().putInt("flash", v).apply()
    var timer: Int get() = p.getInt("timer", 0); set(v) = p.edit().putInt("timer", v).apply()

    val modelFile: String
        get() = when (model) {
            1 -> "RealESRGAN_x4plus.onnx"
            2 -> "RealESRGAN_x4plus_anime_6B.onnx"
            else -> "general-dn$denoise.onnx"
        }
}
