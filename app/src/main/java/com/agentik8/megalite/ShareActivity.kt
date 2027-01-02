package com.agentik8.megalite

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.app.AlertDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Приём файлов из других приложений («Поделиться»). Ничего не загружается без явного нажатия «Загрузить». */
class ShareActivity : BaseActivity() {
    private lateinit var acc: Active
    private var uris: List<Uri> = emptyList()
    private var target: Node? = null
    private lateinit var accountView: TextView
    private lateinit var folderView: TextView
    private lateinit var go: Button
    private lateinit var spinner: ProgressBar

    /** Принимаем только content://. Адреса file:// не допускаем: через них можно подсунуть файл из каталога самого приложения. */
    private fun incoming(i: Intent): List<Uri> {
        if (i.action != Intent.ACTION_SEND && i.action != Intent.ACTION_SEND_MULTIPLE) return emptyList()
        val out = LinkedHashSet<Uri>()
        @Suppress("DEPRECATION")
        if (i.action == Intent.ACTION_SEND) {
            i.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { out.add(it) }
        } else {
            i.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { out.addAll(it) }
        }
        i.clipData?.let { c ->
            for (k in 0 until c.itemCount) c.getItemAt(k).uri?.let { out.add(it) }
        }
        return out.filter { it.scheme == "content" }.take(50)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uris = incoming(intent)
        if (uris.isEmpty()) {
            toast("Нечего загружать")
            finish()
            return
        }
        if (!Repo.restore(this)) {
            toast("Сначала войдите в MEGA Lite")
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        acc = Repo.active ?: run {
            finish()
            return
        }
        val names = uris.take(6).joinToString("\n") { "• " + displayName(it) } +
            if (uris.size > 6) "\nи ещё ${uris.size - 6}" else ""
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        col.addView(TextView(this).apply {
            text = "Загрузить в MEGA: ${uris.size} " + if (uris.size == 1) "файл" else "файл(ов)"
            textSize = 20f
        })
        col.addView(TextView(this).apply {
            text = names
            textSize = 13f
            setPadding(0, dp(8), 0, dp(16))
        })
        accountView = TextView(this).apply {
            textSize = 16f
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { chooseAccount() }
        }
        folderView = TextView(this).apply {
            textSize = 16f
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { chooseFolder() }
        }
        spinner = ProgressBar(this)
        go = Button(this).apply {
            text = "Загрузить"
            isEnabled = false
            setOnClickListener { startUpload() }
        }
        col.addView(accountView)
        col.addView(folderView)
        col.addView(spinner, centerParams())
        col.addView(go)
        col.addView(Button(this).apply {
            text = "Отмена"
            setOnClickListener { finish() }
        })
        setContentView(ScrollView(this).apply { addView(col) })
        // разрешение на уведомления спрашиваем сразу: если спросить перед закрытием экрана, окно запроса пропадёт
        // и ход передачи с кнопкой «Отмена» в шторке не появится
        askNotificationPermission()
        renderLabels()
        loadTree()
    }

    private fun renderLabels() {
        accountView.text = "Аккаунт: ${acc.session.email}  \u203A"
        folderView.text = "Папка: " + (target?.let { if (it.type == 2) "Облачный диск" else it.name } ?: "…") + "  \u203A"
    }

    private fun loadTree() {
        go.isEnabled = false
        spinner.visibility = View.VISIBLE
        val a = acc
        scope.launch {
            try {
                withContext(Dispatchers.IO) { Repo.refresh(a) }
                target = Repo.root
                go.isEnabled = target != null
                renderLabels()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MegaException) {
                Diag.log("приём: ошибка MEGA ${e.code}")
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                Diag.log("приём: ${e.javaClass.simpleName}")
                toast("Не удалось загрузить список: ${e.message ?: "ошибка сети"}")
            } finally {
                spinner.visibility = View.GONE
            }
        }
    }

    private fun chooseAccount() {
        val list = Repo.accounts(this)
        if (list.size < 2) return
        val labels = list.map { (if (it.id == acc.id) "\u2713 " else "") + it.email }
        AlertDialog.Builder(this)
            .setTitle("В какой аккаунт загрузить?")
            .setItems(labels.toTypedArray()) { _, i ->
                if (list[i].id != acc.id && Repo.switchTo(this, list[i].id)) {
                    acc = Repo.active ?: return@setItems
                    target = null
                    renderLabels()
                    loadTree()
                }
            }
            .setNegativeButton("Закрыть", null)
            .showSecure()
    }

    private fun chooseFolder() {
        val start = target ?: return
        pickFolder("Куда загрузить", "Выбрать эту папку", start, null) {
            target = it
            renderLabels()
        }
    }

    private fun startUpload() {
        val t = target ?: return
        Diag.log("приём: файлов ${uris.size}")
        uploadFiles(acc, uris, t) { showProgress() }
    }

    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private var summaryListener: ((String) -> Unit)? = null

    /**
     * После постановки в очередь остаёмся на экране с ходом передачи и кнопкой «Отменить»:
     * не всем видна шторка, а без уведомлений (запрещённых в настройках) отмены не было бы вовсе.
     */
    private fun showProgress() {
        if (isFinishing || isDestroyed) return
        if (!TransferQueue.isBusy()) {
            finish()
            return
        }
        val title = TextView(this).apply { textSize = 20f }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        val info = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(8), 0, dp(16))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            addView(title)
            addView(bar)
            addView(info)
            addView(Button(this@ShareActivity).apply {
                text = "Отменить загрузку"
                setOnClickListener {
                    TransferQueue.cancelAll()
                    toast("Отмена…")
                }
            })
            addView(Button(this@ShareActivity).apply {
                text = "Закрыть (загрузка продолжится в фоне)"
                setOnClickListener { finish() }
            })
        }
        setContentView(ScrollView(this).apply { addView(col) })
        val l: (String) -> Unit = { msg ->
            toast(msg)
            finish()
        }
        summaryListener = l
        TransferQueue.listeners.add(l)
        val tick = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                val cur = TransferQueue.current
                title.text = if (cur != null) "Загрузка: " + cur.title else "Подготовка…"
                val total = TransferQueue.progTotal
                val done = TransferQueue.progDone
                bar.progress = if (total > 0) (done * 1000 / total).toInt().coerceIn(0, 1000) else 0
                bar.isIndeterminate = total <= 0
                val waiting = TransferQueue.pending()
                info.text = (if (total > 0) "${formatSize(done)} из ${formatSize(total)}" else "") +
                    (if (waiting > 0) "\nВ очереди: $waiting" else "")
                if (!TransferQueue.isBusy()) {
                    finish()
                    return
                }
                ticker.postDelayed(this, 400)
            }
        }
        ticker.post(tick)
    }

    override fun onDestroy() {
        summaryListener?.let { TransferQueue.listeners.remove(it) }
        ticker.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
