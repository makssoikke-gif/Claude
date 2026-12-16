package com.example.xszvideo

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.Process

/** Обработка идёт в фоне: на длинном видео это часы, и экран всё это время выключен. */
class ProcessingService : Service() {
    companion object {
        @Volatile var pending: Options? = null
        @Volatile var progress = Progress("", 0f)
        @Volatile var running = false
        @Volatile var cancel = false
        @Volatile var log = ""
        private const val CHANNEL = "xsz"
        private const val CANCEL = "cancel"

        fun start(context: Context, options: Options) {
            if (running) return
            pending = options
            cancel = false
            progress = Progress("Запускаю…", 0f)
            context.startForegroundService(Intent(context, ProcessingService::class.java))
        }
    }

    private var wake: PowerManager.WakeLock? = null

    private fun notification(text: String, fraction: Float): Notification {
        val cancelIntent = PendingIntent.getService(this, 0, Intent(this, ProcessingService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("XSZ Video")
            .setContentText(text.lineSequence().first())
            .setContentIntent(open)
            .setOngoing(true)
            .setProgress(1000, (fraction * 1000).toInt(), fraction <= 0f)
            .addAction(Notification.Action.Builder(null, "Остановить", cancelIntent).build())
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) { cancel = true; return START_NOT_STICKY }
        val options = pending
        if (options == null || running) { stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Обработка видео", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification("Запускаю…", 0f), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xsz:video").apply { acquire(12 * 3600_000L) }
        running = true
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 2)
            var last = 0L
            val report = { p: Progress ->
                progress = p
                val now = System.currentTimeMillis()
                if (now - last > 1500) {
                    last = now
                    manager.notify(1, notification(p.text, p.fraction))
                }
            }
            var result: Uri? = null
            var failure: String? = null
            val pipeline = Pipeline(applicationContext, options, { cancel }, report)
            try {
                result = pipeline.run()
            } catch (e: CancelledException) {
                failure = "Остановлено"
            } catch (e: Throwable) {
                failure = e.message ?: e.javaClass.simpleName
                android.util.Log.e("xsz", "ошибка обработки", e)
                if (e !is IllegalArgumentException && e !is IllegalStateException) failure += "\n" + e.stackTrace.take(4).joinToString("\n") { "  в ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            }
            log = pipeline.lastLog
            progress = if (result != null) Progress("Готово. Файл в Movies/XSZ Video\n\n$log", 1f, true, result)
            else Progress(failure ?: "Ошибка", 0f, true, null, failure)
            running = false
            manager.notify(2, Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("XSZ Video").setContentText(if (result != null) "Видео готово" else (failure ?: "Ошибка").lineSequence().first())
                .setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
                .setAutoCancel(true).build())
            wake?.let { if (it.isHeld) it.release() }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }.start()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
