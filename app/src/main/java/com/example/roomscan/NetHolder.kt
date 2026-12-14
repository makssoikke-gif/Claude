package com.example.roomscan

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.concurrent.thread

/** Нейросеть загружается один раз и живёт, пока приложение в памяти. */
object NetHolder {
    @Volatile var net: DepthNet? = null
        private set
    private var loading = false
    private var onProgress: (String) -> Unit = {}
    private var onDone: (String?) -> Unit = {}
    private val main = Handler(Looper.getMainLooper())

    /** [done] получает null при успехе или текст ошибки. Вызывать из главного потока. */
    fun load(context: Context, progress: (String) -> Unit, done: (String?) -> Unit) {
        onProgress = progress
        onDone = done
        if (net != null) return done(null)
        if (loading) return
        loading = true
        val app = context.applicationContext
        thread {
            var error: String? = null
            try {
                net = DepthNet.open(app) { text -> main.post { onProgress(text) } }
            } catch (e: Throwable) {
                error = e.message?.take(120) ?: e.javaClass.simpleName
            }
            main.post {
                loading = false
                onDone(error)
            }
        }
    }

    /** Отключает ожидающий экран, если его закрыли. */
    fun detach() {
        onProgress = {}
        onDone = {}
    }

    /** Сеть сломалась во время работы: в следующий раз загрузим заново. */
    fun drop(broken: DepthNet) {
        if (net === broken) net = null
        broken.close()
    }
}
