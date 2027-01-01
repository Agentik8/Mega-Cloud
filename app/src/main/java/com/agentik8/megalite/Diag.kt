package com.agentik8.megalite

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Короткий журнал диагностики. Пароли, коды и ключи в него не пишутся. */
object Diag {
    private const val PREFS = "diag"
    private var app: Context? = null
    private var crashInstalled = false
    @Volatile
    private var enabled = true

    fun isEnabled(): Boolean = enabled

    /** Выключенный журнал ничего не пишет вообще (в том числе сбои), а при выключении уже записанное стирается. */
    fun setEnabled(ctx: Context, v: Boolean) {
        app = ctx.applicationContext
        enabled = v
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("log_on", v).commit()
        if (!v) clear()
    }

    fun init(ctx: Context) {
        app = ctx.applicationContext
        enabled = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("log_on", true)
        if (!crashInstalled) {
            crashInstalled = true
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    log("СБОЙ ${e.javaClass.simpleName}: ${e.message} @ " + e.stackTrace.take(5).joinToString(" | ") { "${it.fileName}:${it.lineNumber}" })
                } catch (x: Throwable) {
                    // ничего
                }
                prev?.uncaughtException(t, e)
            }
        }
    }

    private val redactions = listOf(
        Regex("[A-Za-z][A-Za-z0-9+.-]*://\\S+") to "<адрес>",
        Regex("(/[\\w.@=-]+){2,}") to "<путь>",
        Regex("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+") to "<email>",
        Regex("[A-Za-z0-9_-]{16,}") to "<токен>"
    )

    /** Вырезает из текста адреса, email и длинные ключеподобные строки, чтобы в журнал не попало ничего личного. */
    fun redact(text: String): String {
        var t = text
        for ((rx, rep) in redactions) t = rx.replace(t, rep)
        return t
    }

    fun log(raw: String) {
        if (!enabled) return
        val msg = redact(raw)
        val c = app ?: return
        val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + " " + msg.take(400)
        val all = ((sp.getString("log", "") ?: "").lines().filter { it.isNotBlank() } + line).takeLast(30).joinToString("\n")
        sp.edit().putString("log", all).commit()
    }

    fun read(): String = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getString("log", "") ?: ""

    fun clear() {
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.clear()?.commit()
    }
}
