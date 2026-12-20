package com.agentik8.megalite

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LoginActivity : BaseActivity() {
    private lateinit var email: EditText
    private lateinit var password: EditText
    private lateinit var button: Button
    private lateinit var progress: ProgressBar
    private lateinit var error: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // чистим временные файлы, оставшиеся после прошлых запусков
        cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        if (Repo.restore(this)) {
            openBrowser()
            return
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        col.addView(TextView(this).apply {
            text = "MEGA Lite"
            textSize = 28f
            setTextColor(Color.parseColor("#D9272E"))
            gravity = Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = "Лёгкий клиент облака MEGA"
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(24))
        })
        email = EditText(this).apply {
            hint = "Email"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            setSingleLine()
        }
        password = EditText(this).apply {
            hint = "Пароль"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        button = Button(this).apply {
            text = "Войти"
            setOnClickListener { doLogin(null) }
        }
        progress = ProgressBar(this).apply { visibility = android.view.View.GONE }
        error = TextView(this).apply {
            setTextColor(Color.parseColor("#B00020"))
            gravity = Gravity.CENTER
        }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        col.addView(email, lp)
        col.addView(password, lp)
        col.addView(button, lp)
        col.addView(progress, centerParams())
        col.addView(error, lp)
        col.addView(TextView(this).apply {
            text = "Пароль не сохраняется. Данные сессии хранятся в зашифрованном виде в защищённом хранилище Android."
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, 0)
        }, lp)
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(col)
        })
    }

    private fun setBusy(b: Boolean) {
        button.isEnabled = !b
        email.isEnabled = !b
        password.isEnabled = !b
        progress.visibility = if (b) android.view.View.VISIBLE else android.view.View.GONE
        if (b) error.text = ""
    }

    private fun doLogin(mfa: String?) {
        val e = email.text.toString()
        val p = password.text.toString()
        if (e.isBlank() || p.isEmpty()) {
            error.text = "Введите email и пароль"
            return
        }
        setBusy(true)
        scope.launch {
            try {
                val s = withContext(Dispatchers.IO) { Repo.api.login(e, p, mfa) }
                Repo.setSession(this@LoginActivity, s)
                password.setText("")
                openBrowser()
            } catch (ex: MegaException) {
                setBusy(false)
                if (ex.code == -26) askMfa() else error.text = ex.message
            } catch (ex: Exception) {
                setBusy(false)
                error.text = "Не удалось войти: ${ex.message ?: "ошибка сети"}"
            }
        }
    }

    private fun askMfa() {
        val input = EditText(this).apply {
            hint = "6-значный код"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("Двухфакторная аутентификация")
            .setMessage("Введите код из приложения-аутентификатора")
            .setView(input)
            .setPositiveButton("Продолжить") { _, _ -> doLogin(input.text.toString()) }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun openBrowser() {
        startActivity(Intent(this, BrowserActivity::class.java))
        finish()
    }
}
