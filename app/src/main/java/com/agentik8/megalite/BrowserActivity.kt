package com.agentik8.megalite

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.SearchView
import android.widget.TextView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

class BrowserActivity : BaseActivity() {
    private val stack = ArrayList<String>()
    private var items: List<Node> = emptyList()
    private var folderItems: List<Node> = emptyList()
    private var searchQuery: String = ""
    private var pendingSave: Node? = null
    private lateinit var list: ListView
    private lateinit var empty: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var storageLabel: TextView
    private lateinit var storageProgress: ProgressBar

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val ctx = this@BrowserActivity
            val v = convertView as? LinearLayout ?: LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(TextView(ctx).apply { textSize = 16f })
                addView(TextView(ctx).apply {
                    textSize = 12f
                    setTextColor(Color.GRAY)
                })
            }
            val n = items[position]
            (v.getChildAt(0) as TextView).text = (if (n.isFolder) "\uD83D\uDCC1  " else "\uD83D\uDCC4  ") + n.name
            (v.getChildAt(1) as TextView).text = if (n.isFolder) "" else "${formatSize(n.size)} • ${formatDate(n.ts)}"
            return v
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Repo.restore(this)) {
            Diag.log("список: нет сохранённой сессии, возврат на вход")
            goToLogin()
            return
        }
        acc = Repo.active ?: run { goToLogin(); return }
        list = ListView(this)
        list.setPadding(0, 0, 0, dp(80))
        list.clipToPadding = false
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> onItem(items[pos]) }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            actionsFor(items[pos])
            true
        }
        empty = TextView(this).apply {
            text = "Здесь пусто"
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        spinner = ProgressBar(this)
        storageLabel = TextView(this).apply {
            text = "Хранилище: загрузка…"
            textSize = 13f
            setPadding(dp(16), dp(10), dp(16), dp(4))
        }
        storageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        frame.addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val uploadButton = TextView(this).apply {
            text = "+"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            contentDescription = "Загрузить файлы"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(220, 40, 48))
            }
            elevation = dp(6).toFloat()
            setOnClickListener { pickFiles() }
        }
        frame.addView(uploadButton, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(20), dp(20))
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(storageLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(storageProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        swipeRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(Color.rgb(220, 40, 48))
            setOnRefreshListener { reload() }
            // SwipeRefresh не видит прокрутку списка внутри контейнера: сообщаем ему сами
            setOnChildScrollUpCallback { _, _ -> list.canScrollVertically(-1) }
            addView(content)
        }
        setContentView(swipeRefresh)
        reload()
    }

    private fun goToLogin() {
        startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    /** Аккаунт, с которым открыт этот экран. Все запросы идут через него, а не через «текущий» аккаунт приложения. */
    private lateinit var acc: Active

    private fun current(): Node? = stack.lastOrNull()?.let { Repo.node(it) }

    private fun reload() {
        spinner.visibility = View.VISIBLE
        scope.launch {
            try {
                Diag.log("список: запрос файлов")
                val quota = withContext(Dispatchers.IO) {
                    Repo.refresh(acc)
                    runCatching { acc.api.fetchStorage() }.getOrNull()
                }
                if (quota != null && quota.second > 0L) {
                    val used = quota.first.coerceAtLeast(0L)
                    val total = quota.second
                    storageLabel.text = "Хранилище: ${formatSize(used)} из ${formatSize(total)} (${(used * 100.0 / total).toInt().coerceIn(0, 100)}%)"
                    storageProgress.progress = (used * 1000L / total).toInt().coerceIn(0, 1000)
                    storageLabel.visibility = View.VISIBLE
                    storageProgress.visibility = View.VISIBLE
                } else {
                    storageLabel.text = "Информация о хранилище недоступна"
                    storageProgress.progress = 0
                }
                Diag.log("список: в корне элементов ${Repo.root?.let { Repo.children(it).size } ?: -1}")
                stack.retainAll { Repo.node(it) != null }
                if (stack.isEmpty()) Repo.root?.let { stack.add(it.handle) }
                show()
            } catch (e: MegaException) {
                Diag.log("список: ошибка MEGA ${e.code}: ${e.message}")
                if (e.code == -15) {
                    toast("Сервер отклонил сессию (-15). Войдите в этот аккаунт заново.")
                    removeAccountAndContinue(acc.id)
                } else toast(e.message ?: "Ошибка")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.log("список: ошибка ${e.javaClass.simpleName}: ${e.message}")
                toast("Не удалось загрузить список: ${e.message ?: "ошибка сети"}")
            } finally {
                spinner.visibility = View.GONE
                swipeRefresh.isRefreshing = false
            }
        }
    }

    private fun show() {
        val cur = current() ?: return
        folderItems = Repo.children(cur)
        title = cur.name
        applyFilter()
    }

    /** Фильтрует текущую папку локально: поиск не отправляет имена файлов в сеть. */
    private fun applyFilter() {
        val q = searchQuery.trim()
        items = if (q.isEmpty()) folderItems else folderItems.filter { it.name.contains(q, ignoreCase = true) }
        adapter.notifyDataSetChanged()
        empty.text = if (folderItems.isEmpty()) "Здесь пусто" else "Ничего не найдено"
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            show()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun onItem(n: Node) {
        if (n.isFolder) {
            stack.add(n.handle)
            show()
        } else {
            startActivity(Intent(this, PreviewActivity::class.java).putExtra("handle", n.handle).putExtra("token", Repo.intentToken).putExtra("acc", acc.id))
        }
    }

    // ---------- Меню ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        val searchItem = menu.add(0, 7, 0, "Поиск")
        val searchView = SearchView(this).apply {
            queryHint = "Поиск в текущей папке"
            setIconifiedByDefault(true)
            setOnQueryTextListener(object : SearchView.OnQueryTextListener {
                override fun onQueryTextSubmit(query: String?): Boolean {
                    searchQuery = query.orEmpty()
                    applyFilter()
                    clearFocus()
                    return true
                }

                override fun onQueryTextChange(newText: String?): Boolean {
                    searchQuery = newText.orEmpty()
                    applyFilter()
                    return true
                }
            })
        }
        searchItem.actionView = searchView
        searchItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM or MenuItem.SHOW_AS_ACTION_COLLAPSE_ACTION_VIEW)
        menu.add(0, 2, 1, "+").apply {
            contentDescription = "Создать папку"
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
        menu.add(0, 3, 2, "Открыть ссылку MEGA").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 5, 4, "Блокировка приложения").apply {
            isCheckable = true
            setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        }
        menu.add(0, 8, 5, "Журнал").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 9, 5, "Аккаунты").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 6, 6, "Выйти из аккаунта").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(5)?.isChecked = AppLock.enabled(this)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            7 -> return true
            2 -> newFolder()
            3 -> openLink()
            5 -> toggleLock()
            8 -> showLogDialog()
            9 -> showAccounts()
            6 -> confirm("Выйти из аккаунта?", "Данные этого аккаунта будут удалены с устройства. Другие аккаунты останутся.") {
                removeAccountAndContinue(acc.id)
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // ---------- Аккаунты ----------

    private fun restartBrowser() {
        startActivity(Intent(this, BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun showAccounts() {
        val list = Repo.accounts(this)
        val activeId = acc.id
        val labels = list.map { (if (it.id == activeId) "✓ " else "") + it.email } + "＋ Добавить аккаунт"
        AlertDialog.Builder(this)
            .setTitle("Аккаунты")
            .setItems(labels.toTypedArray()) { _, i ->
                when {
                    i == list.size -> addAccount(list.size)
                    list[i].id != activeId -> switchAccount(list[i])
                }
            }
            .setNeutralButton("Удалить…") { _, _ -> pickAccountToRemove(list) }
            .setNegativeButton("Закрыть", null)
            .showSecure()
    }

    private fun addAccount(count: Int) {
        if (count >= Repo.MAX_ACCOUNTS) {
            toast("Можно добавить не больше ${Repo.MAX_ACCOUNTS} аккаунтов")
            return
        }
        startActivity(Intent(this, LoginActivity::class.java).putExtra("add", true))
    }

    private fun switchAccount(a: AccountInfo) {
        scope.coroutineContext[Job]?.cancelChildren() // останавливаем текущие запросы и передачи
        if (!Repo.switchTo(this, a.id)) {
            toast("Не удалось открыть этот аккаунт. Войдите в него заново.")
            return
        }
        Diag.log("аккаунты: переключение")
        restartBrowser()
    }

    private fun pickAccountToRemove(list: List<AccountInfo>) {
        AlertDialog.Builder(this)
            .setTitle("Какой аккаунт удалить с устройства?")
            .setItems(list.map { it.email }.toTypedArray()) { _, i ->
                confirm("Удалить ${list[i].email}?", "Сессия и ключи будут стёрты с этого устройства. Файлы в облаке не затрагиваются.") {
                    removeAccountAndContinue(list[i].id)
                }
            }
            .setNegativeButton("Отмена", null)
            .showSecure()
    }

    /** Удаляет аккаунт с устройства. Если он был открыт, переходит к следующему или к экрану входа. */
    private fun removeAccountAndContinue(id: String) {
        val wasActive = id == acc.id
        if (wasActive) scope.coroutineContext[Job]?.cancelChildren()
        val any = Repo.remove(this, id)
        Diag.log("аккаунты: удаление, остались другие: ${if (any) "да" else "нет"}")
        if (!wasActive) {
            toast("Аккаунт удалён с устройства")
            return
        }
        if (any) restartBrowser() else goToLogin()
    }

    private fun toggleLock() {
        if (AppLock.enabled(this)) {
            AppLock.setEnabled(this, false)
            toast("Блокировка выключена")
        } else if (!AppLock.deviceSecure(this)) {
            toast("Сначала установите PIN-код, пароль, графический ключ или отпечаток в настройках телефона")
        } else {
            AppLock.setEnabled(this, true)
            toast("Приложение будет запрашивать PIN-код/отпечаток при открытии")
        }
    }

    // ---------- Действия над файлами ----------

    private fun actionsFor(n: Node) {
        if (n.type == 2 || n.type == 4) return
        val labels = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        if (!n.isFolder) {
            labels.add("Открыть")
            acts.add { onItem(n) }
            labels.add("Сохранить на устройство")
            acts.add { pickSaveLocation(n) }
            labels.add("Получить ссылку")
            acts.add { shareLink(n) }
        }
        labels.add("Переименовать")
        acts.add { rename(n) }
        labels.add(if (Repo.isInTrash(n)) "Удалить навсегда" else "В корзину")
        acts.add { delete(n) }
        AlertDialog.Builder(this)
            .setTitle(n.name)
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .showSecure()
    }

    private fun confirm(title: String, msg: String, ok: () -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("Да") { _, _ -> ok() }
            .setNegativeButton("Отмена", null).showSecure()
    }

    private fun ask(title: String, initial: String, ok: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            noKeyboardLearning()
        }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) ok(t)
            }
            .setNegativeButton("Отмена", null).showSecure()
    }

    /** Выполняет короткую операцию над облаком и обновляет список. */
    private fun mutate(block: suspend () -> Unit) {
        spinner.visibility = View.VISIBLE
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: MegaException) {
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                toast("Ошибка: ${e.message ?: "сеть"}")
            }
            reload()
        }
    }

    private fun newFolder() {
        val parent = current() ?: return
        if (parent.type == 4) return
        ask("Новая папка", "") { name -> mutate { acc.api.createFolder(acc.session, name, parent) } }
    }

    private fun rename(n: Node) {
        ask("Переименовать", n.name) { name -> mutate { acc.api.rename(acc.session, n, name) } }
    }

    private fun delete(n: Node) {
        if (Repo.isInTrash(n)) {
            confirm("Удалить навсегда?", n.name) { mutate { acc.api.deleteForever(n) } }
        } else {
            val trash = Repo.trash ?: return
            confirm("Переместить в корзину?", n.name) { mutate { acc.api.moveToTrash(n, trash) } }
        }
    }

    private fun shareLink(n: Node) {
        scope.launch {
            try {
                val link = withContext(Dispatchers.IO) { acc.api.exportLink(n) }
                AlertDialog.Builder(this@BrowserActivity)
                    .setTitle("Ссылка на файл")
                    .setMessage("$link\n\nЛюбой, у кого есть эта ссылка, сможет скачать файл.")
                    .setPositiveButton("Копировать") { _, _ ->
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = ClipData.newPlainText("MEGA", link)
                        clip.description.extras = android.os.PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true) // не показывать в предпросмотре буфера
                        }
                        cm.setPrimaryClip(clip)
                        toast("Ссылка скопирована, буфер очистится через минуту")
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (android.os.Build.VERSION.SDK_INT >= 28 && cm.primaryClipDescription?.label == "MEGA") cm.clearPrimaryClip()
                        }, 60_000)
                    }
                    .setNegativeButton("Закрыть", null).showSecure()
            } catch (e: Exception) {
                toast("Не удалось создать ссылку: ${e.message ?: "ошибка"}")
            }
        }
    }

    private fun openLink() {
        ask("Ссылка на файл MEGA", "") { text ->
            if (MegaApi.parseLink(text) == null) {
                toast("Это не ссылка на файл MEGA")
            } else {
                startActivity(Intent(this, PreviewActivity::class.java).setData(Uri.parse(text.trim())))
            }
        }
    }

    // ---------- Загрузка и сохранение ----------

    private fun pickFiles() {
        val cur = current() ?: return
        if (cur.type == 4) {
            toast("В корзину загружать нельзя")
            return
        }
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_UPLOAD)
    }

    private fun pickSaveLocation(n: Node) {
        pendingSave = n
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, n.name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SAVE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (AppLock.handleResult(this, requestCode, resultCode)) return
        if (resultCode == RESULT_OK && data != null) {
            if (requestCode == REQ_UPLOAD) {
                val uris = ArrayList<Uri>()
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
                val target = current()
                Diag.log("загрузка: выбрано файлов ${uris.size}, папка назначения " + (target?.type?.toString() ?: "нет"))
                if (uris.isNotEmpty() && target != null) uploadAll(uris, target)
            } else if (requestCode == REQ_SAVE) {
                val n = pendingSave
                val uri = data.data
                if (n != null && uri != null) saveTo(n, uri)
            }
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val v = c.getString(0)
                if (!v.isNullOrBlank()) return v
            }
        }
        return "file"
    }

    private fun uploadAll(uris: List<Uri>, target: Node) {
        val s = acc.session
        var job: Job? = null
        val dlg = TransferDialog(this, "Загрузка") { job?.cancel() }
        job = scope.launch {
            try {
                for (uri in uris) {
                    withContext(Dispatchers.IO) {
                        val name = displayName(uri)
                        val tmp = File(cacheDir, "up_${System.nanoTime()}")
                        try {
                            val ins = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Не удалось открыть файл")
                            ins.use { input -> FileOutputStream(tmp).use { input.copyTo(it) } }
                            acc.api.upload(s, tmp, name, target, { d, t -> dlg.update(d, t) }, { ensureActive() })
                        } finally {
                            tmp.delete()
                        }
                    }
                }
                toast("Загрузка завершена")
            } catch (e: CancellationException) {
                toast("Загрузка отменена")
            } catch (e: MegaException) {
                Diag.log("загрузка: ошибка MEGA ${e.code}")
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                Diag.log("загрузка: ошибка ${e.javaClass.simpleName}: ${e.message}")
                toast("Ошибка загрузки: ${e.message ?: "сеть"}")
            } finally {
                dlg.dismiss()
                reload()
            }
        }
    }

    private fun saveTo(n: Node, uri: Uri) {
        var job: Job? = null
        val dlg = TransferDialog(this, n.name) { job?.cancel() }
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val src = acc.api.sourceForNode(n)
                    val tmp = File(cacheDir, "dl_${System.nanoTime()}")
                    try {
                        acc.api.downloadToFile(src, tmp, { d, t -> dlg.update(d, t) }, { ensureActive() })
                        val out = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("Не удалось записать файл")
                        out.use { o -> FileInputStream(tmp).use { it.copyTo(o) } }
                    } finally {
                        tmp.delete()
                    }
                }
                toast("Файл сохранён")
            } catch (e: CancellationException) {
                toast("Скачивание отменено")
            } catch (e: SecurityException) {
                toast(e.message ?: "Ошибка проверки файла")
            } catch (e: MegaException) {
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                toast("Ошибка скачивания: ${e.message ?: "сеть"}")
            } finally {
                dlg.dismiss()
            }
        }
    }

    companion object {
        const val REQ_UPLOAD = 11
        const val REQ_SAVE = 12
    }
}
