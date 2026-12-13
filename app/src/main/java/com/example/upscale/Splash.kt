package com.example.upscale

import android.app.Activity
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout

/** Заставка при запуске: готовое видео поверх камеры и вибрация по тому же таймлайну. Тап пропускает. */
class Splash(private val activity: Activity) {
    private val handler = Handler(Looper.getMainLooper())
    private val haptics = Haptics(activity)
    private val root = FrameLayout(activity)
    private val video = TextureView(activity)
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var started = false
    private var closed = false

    fun show() {
        root.setBackgroundColor(Color.BLACK)
        root.isClickable = true
        root.setOnClickListener { dismiss() }
        video.alpha = 0f
        video.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) = play(Surface(s))
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = crop()
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean { release(); return true }
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
        }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))
        (activity.window.decorView as ViewGroup).addView(root, ViewGroup.LayoutParams(-1, -1))
        if (Build.VERSION.SDK_INT >= 30) root.post { activity.window.insetsController?.hide(WindowInsets.Type.systemBars()) }
        // если видео почему-то не пошло, камера не должна остаться закрытой
        handler.postDelayed({ if (!started) dismiss() }, 2000)
        handler.postDelayed({ dismiss() }, 7000)
    }

    private fun play(target: Surface) {
        if (closed) { target.release(); return }
        surface = target
        try {
            player = MediaPlayer().apply {
                activity.resources.openRawResourceFd(R.raw.splash).use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                setSurface(target)
                setOnVideoSizeChangedListener { _, _, _ -> crop() }
                setOnPreparedListener { it.start() }
                setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START && !started && !closed) {
                        started = true
                        video.alpha = 1f
                        for (beat in SplashBeats.all) handler.postDelayed({ if (!closed) haptics.play(beat) }, beat.at)
                    }
                    false
                }
                setOnCompletionListener { dismiss() }
                setOnErrorListener { _, _, _ -> dismiss(); true }
                prepareAsync()
            }
        } catch (e: Exception) {
            dismiss()
        }
    }

    // заполняет экран без искажений: лишнее по краям обрезается
    private fun crop() {
        val p = player ?: return
        val w = video.width.toFloat()
        val h = video.height.toFloat()
        if (w == 0f || h == 0f || p.videoWidth == 0) return
        val scale = maxOf(w / p.videoWidth, h / p.videoHeight)
        video.setTransform(Matrix().apply { setScale(p.videoWidth * scale / w, p.videoHeight * scale / h, w / 2, h / 2) })
    }

    fun dismiss() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        haptics.stop()
        if (Build.VERSION.SDK_INT >= 30) activity.window.insetsController?.show(WindowInsets.Type.systemBars())
        root.isClickable = false
        root.animate().alpha(0f).setDuration(260).withEndAction {
            release()
            (root.parent as? ViewGroup)?.removeView(root)
            root.visibility = View.GONE
        }
    }

    private fun release() {
        player?.release()
        player = null
        surface?.release()
        surface = null
    }
}
