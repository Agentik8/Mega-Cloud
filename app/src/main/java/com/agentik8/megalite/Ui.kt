package com.agentik8.megalite

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.text.DateFormat
import java.util.Date

/** Базовая Activity: запрет скриншотов, блокировка приложения, корутины, привязанные к жизненному циклу. */
open class BaseActivity : Activity() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diag.init(applicationContext)
        TransferQueue.cleanupIfIdle(this)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onStart() {
        super.onStart()
        AppLock.onStart(this)
    }

    override fun onStop() {
        super.onStop()
        AppLock.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        @Volatile
        var askedNotifications = false
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (AppLock.handleResult(this, requestCode, resultCode)) return
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** Разрешение на уведомления (Android 13+) нужно, чтобы видеть ход передачи в шторке. Спрашиваем один раз за запуск. */
    fun askNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT < 33 || askedNotifications) return
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        askedNotifications = true
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7701)
    }

    fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    fun toast(msg: String) = android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()

    /** Диалог с журналом диагностики: можно выделить текст, скопировать или очистить. */
    fun showLogDialog() {
        val text = Diag.read().ifBlank { if (Diag.isEnabled()) "Журнал пуст" else "Журнал выключен" }
        val tv = TextView(this).apply {
            this.text = text
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val sv = android.widget.ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Журнал (без паролей и ключей)")
            .setView(sv)
            .setPositiveButton("Копировать") { _, _ ->
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("log", Diag.read()).also {
                    it.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                })
                toast("Журнал скопирован")
            }
            .setNeutralButton("Очистить") { _, _ -> Diag.clear(); toast("Журнал очищен") }
            .setNegativeButton("Закрыть", null)
            .showSecure()
    }
}

/** Диалог с прогрессом передачи файла и кнопкой отмены. */
class TransferDialog(private val a: Activity, title: String, onCancel: () -> Unit) {
    private val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal)
    private val label = TextView(a)
    private val dialog: Dialog
    private var lastUi = 0L

    init {
        val pad = (20 * a.resources.displayMetrics.density).toInt()
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(label)
            addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        bar.max = 1000
        bar.isIndeterminate = true
        dialog = AlertDialog.Builder(a)
            .setTitle(title)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton("Отмена") { _, _ -> onCancel() }
            .create()
        dialog.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    fun update(done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastUi < 120 && done < total) return
        lastUi = now
        a.runOnUiThread {
            if (total > 0) {
                bar.isIndeterminate = false
                bar.progress = (done * 1000 / total).toInt()
                label.text = "${formatSize(done)} из ${formatSize(total)}"
            }
        }
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }
}

fun formatSize(b: Long): String {
    if (b < 1024) return "$b Б"
    val units = arrayOf("КБ", "МБ", "ГБ", "ТБ")
    var v = b / 1024.0
    var i = 0
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024
        i++
    }
    return String.format("%.1f %s", v, units[i])
}

fun formatDate(ts: Long): String =
    if (ts <= 0) "" else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ts * 1000))

fun formatDateTime(ts: Long): String =
    if (ts <= 0) "" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ts * 1000))

fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

enum class Kind { IMAGE, VIDEO, AUDIO, PDF, TEXT, OTHER }

fun kindOf(name: String): Kind = when (extOf(name)) {
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif" -> Kind.IMAGE
    "mp4", "mkv", "webm", "3gp", "mov", "m4v" -> Kind.VIDEO
    "mp3", "m4a", "aac", "ogg", "oga", "wav", "flac", "opus" -> Kind.AUDIO
    "pdf" -> Kind.PDF
    "txt", "md", "json", "xml", "csv", "log", "ini", "yaml", "yml", "html", "htm", "css", "js", "kt", "java", "py", "c", "cpp", "h", "sh", "sql", "conf", "srt" -> Kind.TEXT
    else -> Kind.OTHER
}

fun Activity.hide(v: View) {
    v.visibility = View.GONE
}

fun centerParams(): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.CENTER }

/** Диалоги — отдельные окна, поэтому запрет скриншотов нужно включать и для них. */
fun AlertDialog.Builder.showSecure(): AlertDialog {
    val d = create()
    d.window?.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
    d.show()
    return d
}

/** Клавиатура не запоминает и не предлагает введённое (персонализированное обучение выключено). */
fun EditText.noKeyboardLearning(autofill: Boolean = false) {
    imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
    if (!autofill) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
}
