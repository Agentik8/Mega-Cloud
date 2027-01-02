package com.agentik8.megalite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Одна передача (загрузка или скачивание). run выполняется в фоне и должен сам вызывать progress и check.
 * Возвращает замечание для итогового сообщения или null. cleanup стирает временные файлы и вызывается всегда.
 */
class XferTask(
    val accId: String,
    val title: String,
    val upload: Boolean,
    val cleanup: () -> Unit,
    val run: (progress: (Long, Long) -> Unit, check: () -> Unit) -> String?
)

/** Очередь передач в памяти процесса. Токены сессии и ключи при этом не покидают процесс и не попадают в Intent. */
object TransferQueue {
    private val lock = Any()
    private val queue = ArrayDeque<XferTask>()
    private var running = false
    private var preparing = 0

    /** Растёт после каждой завершённой серии передач: экран по нему понимает, что список мог устареть. */
    @Volatile
    var finishedCount = 0
    @Volatile
    var progDone = 0L
    @Volatile
    var progTotal = 0L
    @Volatile
    var current: XferTask? = null
    @Volatile
    var currentJob: Job? = null

    /** Слушатели итога: вызываются в главном потоке, получают текст для показа. */
    val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun beginPrepare() = synchronized(lock) { preparing++ }
    fun endPrepare() = synchronized(lock) { if (preparing > 0) preparing-- }
    fun pending(): Int = synchronized(lock) { queue.size }
    fun isBusy(): Boolean = synchronized(lock) { running || queue.isNotEmpty() || preparing > 0 || current != null }
    fun hasWork(): Boolean = synchronized(lock) { running || queue.isNotEmpty() }

    fun enqueue(ctx: Context, t: XferTask) {
        synchronized(lock) { queue.addLast(t) }
        val app = ctx.applicationContext
        try {
            app.startForegroundService(Intent(app, TransferService::class.java))
        } catch (e: Exception) {
            synchronized(lock) { queue.remove(t) }
            runCatching { t.cleanup() }
            throw java.io.IOException("Не удалось запустить фоновую передачу: ${e.message}")
        }
    }

    fun tryStartWorker(): Boolean = synchronized(lock) {
        if (running || queue.isEmpty()) false else {
            running = true
            true
        }
    }

    fun nextOrStop(): XferTask? = synchronized(lock) {
        val t = queue.removeFirstOrNull()
        if (t == null) {
            running = false
            current = null
        } else current = t
        t
    }

    fun cancelAll() {
        val drained = synchronized(lock) { queue.toList().also { queue.clear() } }
        drained.forEach { runCatching { it.cleanup() } }
        currentJob?.cancel()
    }

    /** Останавливает передачи удаляемого аккаунта, чтобы они не работали с уже стёртой сессией. */
    fun cancelAccount(id: String) {
        val drained = synchronized(lock) { queue.filter { it.accId == id }.also { queue.removeAll(it.toSet()) } }
        drained.forEach { runCatching { it.cleanup() } }
        if (current?.accId == id) currentJob?.cancel()
    }

    /** Остатки временных файлов после сбоя стираем, только когда ничего не передаётся. */
    fun cleanupIfIdle(ctx: Context) {
        if (isBusy()) return
        xferDir(ctx).listFiles()?.forEach { it.deleteRecursively() }
    }
}

/** Каталог временных файлов передач. Это не кэш: его не очищает переключение аккаунтов, пока передача идёт. */
fun xferDir(ctx: Context): File = File(ctx.noBackupFilesDir, "xfer").also { it.mkdirs() }

class TransferService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var lastNotify = 0L
    private var lastNotification: Notification? = null
    @Volatile
    private var lastStartId = 0
    private var batchDone = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Diag.init(applicationContext)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Передача файлов", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Итоги передачи", NotificationManager.IMPORTANCE_LOW).apply {
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_CANCEL -> {
                TransferQueue.cancelAll()
                return START_NOT_STICKY
            }
            ACTION_REPOST -> {
                // уведомление смахнули (Android 14 это разрешает): показываем снова, пока идёт передача
                lastNotification?.let { if (TransferQueue.hasWork()) startFg(it) }
                return START_NOT_STICKY
            }
        }
        startFg(buildProgress("Передача файлов", "Подготовка…", 0, true, null))
        if (TransferQueue.tryStartWorker()) startWorker() else if (!TransferQueue.hasWork()) teardown()
        return START_NOT_STICKY
    }

    private fun startFg(n: Notification) {
        lastNotification = n
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID_PROGRESS, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ID_PROGRESS, n)
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(this, code, Intent(this, TransferService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun openApp(): PendingIntent? {
        val i = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        return PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Имена файлов на заблокированном экране не показываем: там только общая надпись. */
    private fun publicVersion(): Notification =
        Notification.Builder(this, CH_PROGRESS).setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("MEGA Lite").setContentText("Передача файлов").build()

    private fun buildProgress(title: String, text: String, permille: Int, indeterminate: Boolean, sub: String?): Notification {
        val b = Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(1000, permille, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion())
            .setDeleteIntent(pi(ACTION_REPOST, 2))
            .addAction(
                Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Отмена", pi(ACTION_CANCEL, 1)).build()
            )
        if (sub != null) b.setSubText(sub)
        openApp()?.let { b.setContentIntent(it) }
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build().also { it.flags = it.flags or Notification.FLAG_NO_CLEAR or Notification.FLAG_ONGOING_EVENT }
    }

    private fun onProgress(t: XferTask, done: Long, total: Long) {
        TransferQueue.progDone = done
        TransferQueue.progTotal = total
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotify < 500 && done < total) return
        lastNotify = now
        val pending = TransferQueue.pending()
        val sub = if (batchDone + pending > 0) "Файл ${batchDone + 1} из ${batchDone + 1 + pending}" else null
        val text = if (total > 0) "${formatSize(done)} из ${formatSize(total)}" else "…"
        val n = buildProgress(
            (if (t.upload) "Загрузка: " else "Скачивание: ") + t.title,
            text,
            if (total > 0) (done * 1000 / total).toInt().coerceIn(0, 1000) else 0,
            total <= 0,
            sub
        )
        lastNotification = n
        main.post { getSystemService(NotificationManager::class.java).notify(ID_PROGRESS, n) }
    }

    private fun startWorker() {
        val pm = getSystemService(PowerManager::class.java)
        // процессор не засыпает во время передачи; блокировка снимается по окончании (и сама через 6 часов)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "megalite:transfer").apply { acquire(6 * 3600_000L) }
        batchDone = 0
        scope.launch {
            var ok = 0
            var fail = 0
            var cancelled = 0
            var lastErr: String? = null
            val notes = ArrayList<String>()
            while (true) {
                val t = TransferQueue.nextOrStop() ?: break
                TransferQueue.progDone = 0
                TransferQueue.progTotal = 0
                val job = launch(Dispatchers.IO) {
                    val me = coroutineContext[Job]!!
                    try {
                        t.run({ d, tot -> onProgress(t, d, tot) }, { me.ensureActive() })?.let { notes.add(it) }
                        ok++
                    } catch (e: CancellationException) {
                        cancelled++
                    } catch (e: MegaException) {
                        fail++
                        lastErr = e.message
                        Diag.log("передача: ошибка MEGA ${e.code}")
                    } catch (e: SecurityException) {
                        fail++
                        lastErr = e.message
                        Diag.log("передача: проверка целостности не пройдена")
                    } catch (e: Exception) {
                        fail++
                        lastErr = e.message ?: "ошибка сети"
                        Diag.log("передача: ${e.javaClass.simpleName}")
                    } finally {
                        runCatching { t.cleanup() }
                    }
                }
                TransferQueue.currentJob = job
                job.join()
                TransferQueue.currentJob = null
                batchDone++
            }
            val summary = buildString {
                append("Готово: $ok")
                if (fail > 0) append(", ошибок: $fail")
                if (cancelled > 0) append(", отменено: $cancelled")
                lastErr?.let { append(". Последняя ошибка: $it") }
                if (notes.isNotEmpty()) append(". ").append(notes.joinToString("; "))
            }
            Diag.log("передача: готово $ok, ошибок $fail, отменено $cancelled")
            postDone(summary)
            TransferQueue.finishedCount++
            TransferQueue.listeners.forEach { it(summary) }
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            teardown()
        }
    }

    private fun postDone(summary: String) {
        val pub = Notification.Builder(this, CH_DONE).setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("MEGA Lite").setContentText("Передача завершена").build()
        val b = Notification.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("MEGA Lite")
            .setContentText(summary)
            .setStyle(Notification.BigTextStyle().bigText(summary))
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(pub)
        openApp()?.let { b.setContentIntent(it) }
        getSystemService(NotificationManager::class.java).notify(ID_DONE, b.build())
    }

    /** Останавливаем сервис, только если за время завершения не пришла новая работа. */
    private fun teardown() {
        if (TransferQueue.hasWork()) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        wake?.let { if (it.isHeld) it.release() }
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        const val CH_PROGRESS = "megalite_transfer"
        const val CH_DONE = "megalite_done"
        const val ID_PROGRESS = 101
        const val ID_DONE = 102
        const val ACTION_CANCEL = "com.agentik8.megalite.CANCEL"
        const val ACTION_REPOST = "com.agentik8.megalite.REPOST"
    }
}
