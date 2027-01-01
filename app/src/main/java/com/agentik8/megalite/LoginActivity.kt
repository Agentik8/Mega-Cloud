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
    private lateinit var logView: TextView
    private lateinit var logBox: LinearLayout

    private fun refreshLog() {
        val t = Diag.read()
        logBox.visibility = if (t.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        logView.text = t
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val adding = intent.getBooleanExtra("add", false)
        if (!adding) {
            // чистим временные файлы, оставшиеся после прошлых запусков
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
        if (!adding && Repo.restore(this)) {
            Diag.log("запуск: найдена сохранённая сессия")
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
            text = if (adding) "Добавить аккаунт" else "Лёгкий клиент облака MEGA"
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(24))
        })
        email = EditText(this).apply {
            hint = "Email"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine()
            noKeyboardLearning(autofill = true)
        }
        password = EditText(this).apply {
            hint = "Пароль"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
            noKeyboardLearning(autofill = true)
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
        col.addView(android.widget.CheckBox(this).apply {
            text = "Вести журнал диагностики"
            isChecked = Diag.isEnabled()
            setOnCheckedChangeListener { _, on ->
                Diag.setEnabled(this@LoginActivity, on)
                refreshLog()
            }
        }, lp)
        logView = TextView(this).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(8))
        }
        logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@LoginActivity).apply {
                text = "Журнал диагностики (без паролей и ключей)"
                textSize = 12f
                setPadding(0, dp(16), 0, 0)
            })
            addView(logView)
            addView(Button(this@LoginActivity).apply {
                text = "Копировать журнал"
                setOnClickListener {
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("log", Diag.read()).also {
                    it.description.extras = android.os.PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                })
                    toast("Журнал скопирован")
                }
            })
            addView(Button(this@LoginActivity).apply {
                text = "Очистить журнал"
                setOnClickListener {
                    Diag.clear()
                    refreshLog()
                }
            })
        }
        col.addView(logBox, lp)
        refreshLog()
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
        Diag.log(if (mfa == null) "вход: старт" else "вход: отправка кода 2FA")
        scope.launch {
            try {
                val s = withContext(Dispatchers.IO) { Repo.loginApi().login(e, p, mfa) }
                Diag.log("вход: сессия получена (sid ${s.sid.length} симв., ключ ${s.masterKey.size} байт)")
                Repo.addOrUpdate(this@LoginActivity, s)
                Repo.resetLogin()
                password.setText("")
                openBrowser()
            } catch (ex: MegaException) {
                setBusy(false)
                Diag.log("вход: ошибка MEGA ${ex.code}: ${ex.message}")
                if (ex.code == -26) askMfa() else error.text = ex.message
                refreshLog()
            } catch (ex: Exception) {
                setBusy(false)
                Diag.log("вход: ошибка ${ex.javaClass.simpleName}")
                error.text = "Не удалось войти: ${ex.message ?: "ошибка сети"}"
                refreshLog()
            }
        }
    }

    private fun askMfa() {
        val input = EditText(this).apply {
            hint = "6-значный код"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            noKeyboardLearning()
        }
        AlertDialog.Builder(this)
            .setTitle("Двухфакторная аутентификация")
            .setMessage("Введите код из приложения-аутентификатора")
            .setView(input)
            .setPositiveButton("Продолжить") { _, _ -> doLogin(input.text.toString()) }
            .setNegativeButton("Отмена", null)
            .showSecure()
    }

    private fun openBrowser() {
        startActivity(Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    override fun onDestroy() {
        // ключ, посчитанный из пароля для кода 2FA, не должен жить дольше экрана входа
        if (isFinishing) Repo.resetLogin()
        super.onDestroy()
    }
}
