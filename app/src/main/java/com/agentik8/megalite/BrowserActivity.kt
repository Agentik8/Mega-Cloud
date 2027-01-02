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
import android.app.ActionBar
import android.text.TextUtils
import android.widget.ArrayAdapter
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
import android.widget.GridView
import android.widget.AbsListView
import android.widget.TextView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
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
    private lateinit var grid: GridView
    private lateinit var empty: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var storageLabel: TextView
    private lateinit var storageProgress: ProgressBar

    private var barTitle: TextView? = null
    private var barSub: TextView? = null
    private var sortMode = 0

    private val sortLabels = arrayOf(
        "По имени (А → Я)", "По имени (Я → А)", "Сначала новые", "Сначала старые",
        "Сначала большие", "Сначала маленькие", "По типу (расширению)"
    )

    private fun sorted(l: List<Node>): List<Node> {
        val name = compareBy<Node> { it.name.lowercase() }
        val cmp: Comparator<Node> = when (sortMode) {
            1 -> name.reversed()
            2 -> compareByDescending<Node> { it.ts }.then(name)
            3 -> compareBy<Node> { it.ts }.then(name)
            4 -> compareByDescending<Node> { it.size }.then(name)
            5 -> compareBy<Node> { it.size }.then(name)
            6 -> compareBy<Node> { extOf(it.name) }.then(name)
            else -> name
        }
        // папки всегда первыми, корзина всегда последней
        return l.filter { it.type != 4 }.sortedWith(compareBy<Node> { !it.isFolder }.then(cmp)) + l.filter { it.type == 4 }
    }

    private fun chooseSort() {
        AlertDialog.Builder(this)
            .setTitle("Сортировка")
            .setSingleChoiceItems(sortLabels, sortMode) { d, i ->
                sortMode = i
                getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putInt("sort", i).apply()
                d.dismiss()
                show()
            }
            .setNegativeButton("Отмена", null)
            .showSecure()
    }

    private fun badgeColor(ext: String): Int = Color.parseColor(
        when (ext) {
            "pdf" -> "#E53935"
            "doc", "docx", "odt", "rtf" -> "#1E88E5"
            "xls", "xlsx", "ods", "csv" -> "#2E7D32"
            "ppt", "pptx", "odp" -> "#EF6C00"
            "zip", "rar", "7z", "tar", "gz", "xz", "bz2" -> "#6D4C41"
            "mp3", "m4a", "aac", "ogg", "oga", "wav", "flac", "opus" -> "#8E24AA"
            "apk", "aab" -> "#00897B"
            "txt", "md", "log", "json", "xml" -> "#546E7A"
            else -> "#757575"
        }
    )

    private inner class RowHolder(ctx: Context) {
        val badge = TextView(ctx).apply {
            gravity = Gravity.CENTER
            setSingleLine()
        }
        val thumb = android.widget.ImageView(ctx).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(6).toFloat())
            }
        }
        val name = TextView(ctx).apply { textSize = 16f }
        val info = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.GRAY)
        }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(android.widget.FrameLayout(ctx).apply {
                addView(badge, android.widget.FrameLayout.LayoutParams(dp(48), dp(36)))
                addView(thumb, android.widget.FrameLayout.LayoutParams(dp(48), dp(36)))
            }, LinearLayout.LayoutParams(dp(48), dp(36)).apply { rightMargin = dp(12) })
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(name)
                addView(info)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            tag = this@RowHolder
        }

        fun bind(n: Node) {
            val hasThumb = applyThumb(n, thumb)
            badge.visibility = if (hasThumb) View.INVISIBLE else View.VISIBLE
            if (hasThumb) {
                name.text = n.name
                info.text = "${formatSize(n.size)} • ${formatDateTime(n.ts)}"
                return
            }
            val kind = if (n.isFolder) null else kindOf(n.name)
            if (n.isFolder || kind == Kind.IMAGE || kind == Kind.VIDEO) {
                // папки, фото и видео оформлены как раньше
                badge.background = null
                badge.textSize = 24f
                badge.text = if (n.isFolder) "\uD83D\uDCC1" else "\uD83D\uDCC4"
            } else {
                // у остальных файлов плитка с расширением: PDF, DOCX, ZIP…
                val ext = extOf(n.name)
                val label = if (ext.isEmpty()) "FILE" else ext.uppercase().take(5)
                badge.background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(badgeColor(ext))
                }
                badge.setTextColor(Color.WHITE)
                badge.typeface = android.graphics.Typeface.DEFAULT_BOLD
                badge.textSize = if (label.length <= 4) 12f else 10f
                badge.text = label
            }
            name.text = n.name
            info.text = "${formatSize(Repo.folderSize(n))} • ${formatDateTime(n.ts)}"
        }
    }

    private val thumbPending = HashSet<String>()
    private val thumbGate = kotlinx.coroutines.sync.Semaphore(3)

    /** Запрашивает миниатюру с сервера, если её нет в памяти; после загрузки перерисовывает список и плитки. */
    private fun requestThumb(n: Node) {
        val a = acc
        val key = ThumbCache.key(a.id, n.handle)
        if (ThumbCache.cache.get(key) != null || key in ThumbCache.failed || !thumbPending.add(key)) return
        scope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) {
                    thumbGate.withPermit {
                        val raw = a.api.fetchThumbnail(n) ?: return@withPermit null
                        // миниатюра приходит с сервера: слишком большие размеры отвергаем, чтобы не исчерпать память
                        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
                        if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) {
                            Diag.log("миниатюра: недопустимый размер изображения")
                            return@withPermit null
                        }
                        val b = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size)
                        if (b == null) Diag.log("миниатюра: не удалось декодировать ${raw.size} байт")
                        b
                    }
                }
                if (bmp == null) ThumbCache.failed.add(key)
                else {
                    ThumbCache.cache.put(key, bmp)
                    notifyViews()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                ThumbCache.failed.add(key)
            } catch (e: Exception) {
                ThumbCache.failed.add(key)
                Diag.log("миниатюра: ${e.javaClass.simpleName}")
            } finally {
                thumbPending.remove(key)
            }
        }
    }

    /** Показывает миниатюру в ImageView, если она есть; иначе запрашивает. Возвращает true, если показана. */
    private fun applyThumb(n: Node, iv: android.widget.ImageView): Boolean {
        iv.setImageDrawable(null)
        iv.visibility = View.GONE
        val kind = if (n.isFolder) null else kindOf(n.name)
        if (n.fa == null || (kind != Kind.IMAGE && kind != Kind.VIDEO)) return false
        val bmp = ThumbCache.cache.get(ThumbCache.key(acc.id, n.handle))
        if (bmp != null) {
            iv.setImageBitmap(bmp)
            iv.visibility = View.VISIBLE
            return true
        }
        requestThumb(n)
        return false
    }

    private fun notifyViews() {
        adapter.notifyDataSetChanged()
        gridAdapter.notifyDataSetChanged()
    }

    private var tiles = false

    private fun applyMode() {
        list.visibility = if (tiles) View.GONE else View.VISIBLE
        grid.visibility = if (tiles) View.VISIBLE else View.GONE
    }

    private fun gridColumns() = if (resources.displayMetrics.widthPixels / resources.displayMetrics.density > 600) 4 else 3

    /** После поворота экрана пересчитываем число колонок и размер плиток. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::grid.isInitialized) return
        grid.numColumns = gridColumns()
        grid.columnWidth = tileSide
        grid.adapter = gridAdapter // сбрасывает переиспользуемые плитки старого размера
    }

    private fun toggleTiles() {
        tiles = !tiles
        getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("tiles", tiles).apply()
        applyMode()
        invalidateOptionsMenu()
    }

    private val tileSide: Int
        get() {
            val w = resources.displayMetrics.widthPixels
            val cols = if (w / resources.displayMetrics.density > 600) 4 else 3
            return w / cols
        }

    private inner class TileHolder(ctx: Context, side: Int) {
        val bg = View(ctx).apply { setBackgroundColor(Color.argb(40, 128, 128, 128)) }
        val badge = TextView(ctx).apply {
            gravity = Gravity.CENTER
            setSingleLine()
        }
        val thumb = android.widget.ImageView(ctx).apply {
            scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            visibility = View.GONE
        }
        val captionName = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        }
        val captionDate = TextView(ctx).apply {
            textSize = 10f
            setTextColor(Color.argb(210, 255, 255, 255))
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val caption = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(dp(6), dp(3), dp(6), dp(3))
            addView(captionName)
            addView(captionDate)
        }
        val root = FrameLayout(ctx).apply {
            val pad = dp(1)
            addView(bg, FrameLayout.LayoutParams(side - 2 * pad, side - 2 * pad, Gravity.CENTER))
            addView(thumb, FrameLayout.LayoutParams(side - 2 * pad, side - 2 * pad, Gravity.CENTER))
            addView(badge, FrameLayout.LayoutParams(dp(64), dp(48), Gravity.CENTER))
            addView(caption, FrameLayout.LayoutParams(side - 2 * pad, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            layoutParams = AbsListView.LayoutParams(side, side)
            tag = this@TileHolder
        }

        fun bind(n: Node) {
            captionName.text = n.name
            captionDate.text = "${formatSize(Repo.folderSize(n))} • ${formatDateTime(n.ts)}"
            val kind = if (n.isFolder) null else kindOf(n.name)
            if (applyThumb(n, thumb)) {
                badge.visibility = View.GONE
                return
            }
            badge.visibility = View.VISIBLE
            if (n.isFolder || kind == Kind.IMAGE || kind == Kind.VIDEO) {
                badge.background = null
                badge.textSize = 36f
                badge.text = when {
                    n.isFolder -> "\uD83D\uDCC1"
                    kind == Kind.IMAGE -> "\uD83D\uDDBC"
                    else -> "\uD83C\uDFAC"
                }
            } else {
                val ext = extOf(n.name)
                val label = if (ext.isEmpty()) "FILE" else ext.uppercase().take(5)
                badge.background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(badgeColor(ext))
                }
                badge.setTextColor(Color.WHITE)
                badge.typeface = android.graphics.Typeface.DEFAULT_BOLD
                badge.textSize = if (label.length <= 4) 18f else 14f
                badge.text = label
            }
        }
    }

    private val gridAdapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val h = (convertView?.tag as? TileHolder) ?: TileHolder(this@BrowserActivity, tileSide)
            h.bind(items[position])
            return h.root
        }
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val h = (convertView?.tag as? RowHolder) ?: RowHolder(this@BrowserActivity)
            h.bind(items[position])
            return h.root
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
        grid = GridView(this).apply {
            numColumns = gridColumns()
            horizontalSpacing = 0
            verticalSpacing = 0
            columnWidth = tileSide
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            setPadding(0, 0, 0, dp(80))
            clipToPadding = false
            adapter = gridAdapter
            setOnItemClickListener { _, _, pos, _ -> onItem(items[pos]) }
            setOnItemLongClickListener { _, _, pos, _ ->
                actionsFor(items[pos])
                true
            }
        }
        tiles = getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("tiles", false)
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
        frame.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        applyMode()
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
            setOnChildScrollUpCallback { _, _ -> (if (tiles) grid else list).canScrollVertically(-1) }
            addView(content)
        }
        setContentView(swipeRefresh)
        sortMode = getSharedPreferences("settings", Context.MODE_PRIVATE).getInt("sort", 0).coerceIn(0, sortLabels.size - 1)
        setupBar()
        Repo.touchOthers(this)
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
        ThumbCache.failed.clear()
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
                val media = Repo.root?.let { r -> Repo.children(r).filter { !it.isFolder && kindOf(it.name).let { k -> k == Kind.IMAGE || k == Kind.VIDEO } } }.orEmpty()
                Diag.log("миниатюры: фото и видео в корне ${media.size}, с миниатюрой на сервере ${media.count { it.fa != null }}")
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
                Diag.log("список: ошибка ${e.javaClass.simpleName}")
                toast("Не удалось загрузить список: ${e.message ?: "ошибка сети"}")
            } finally {
                spinner.visibility = View.GONE
                swipeRefresh.isRefreshing = false
            }
        }
    }

    /** Заголовок с адресом почты активного аккаунта. Долгое нажатие открывает список аккаунтов. */
    private fun setupBar() {
        val bar = actionBar ?: return
        val tc = bar.themedContext
        barTitle = TextView(tc).apply {
            setTextAppearance(android.R.style.TextAppearance_Material_Widget_ActionBar_Title)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        barSub = TextView(tc).apply {
            setTextAppearance(android.R.style.TextAppearance_Material_Widget_ActionBar_Subtitle)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
            text = acc.session.email
        }
        val box = LinearLayout(tc).apply {
            orientation = LinearLayout.VERTICAL
            addView(barTitle)
            addView(barSub)
            isLongClickable = true
            setOnLongClickListener {
                showAccounts()
                true
            }
        }
        bar.setDisplayShowTitleEnabled(false)
        bar.setDisplayShowCustomEnabled(true)
        bar.setCustomView(box, ActionBar.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
    }

    private fun show() {
        val cur = current() ?: return
        folderItems = sorted(Repo.children(cur))
        title = cur.name
        barTitle?.text = cur.name
        applyFilter()
    }

    /** Фильтрует текущую папку локально: поиск не отправляет имена файлов в сеть. */
    private fun applyFilter() {
        val q = searchQuery.trim()
        items = if (q.isEmpty()) folderItems else folderItems.filter { it.name.contains(q, ignoreCase = true) }
        notifyViews()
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
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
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
        menu.add(0, 11, 3, "Сортировка").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 12, 3, if (tiles) "Вид: списком" else "Вид: плитками").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 10, 5, "Вести журнал").apply {
            isCheckable = true
            setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        }
        menu.add(0, 13, 5, "Обновлять активность других аккаунтов").apply {
            isCheckable = true
            setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        }
        menu.add(0, 6, 6, "Выйти из аккаунта").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(5)?.isChecked = AppLock.enabled(this)
        menu.findItem(10)?.isChecked = Diag.isEnabled()
        menu.findItem(13)?.isChecked = getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("touch_on", true)
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            7 -> return true
            2 -> newFolder()
            3 -> openLink()
            5 -> toggleLock()
            8 -> showLogDialog()
            10 -> {
                val on = !Diag.isEnabled()
                Diag.setEnabled(this, on)
                toast(if (on) "Журнал включён" else "Журнал выключен, записанное стёрто")
            }
            11 -> chooseSort()
            13 -> {
                val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
                val on = !p.getBoolean("touch_on", true)
                p.edit().putBoolean("touch_on", on).apply()
                toast(if (on) "При запуске будут обновляться и другие аккаунты" else "Другие аккаунты при запуске не трогаем (для MEGA они не будут считаться активными)")
            }
            12 -> toggleTiles()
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
            labels.add("Версии")
            acts.add { showVersions(n) }
        }
        val inTrash = Repo.isInTrash(n)
        if (inTrash) {
            labels.add("Восстановить")
            acts.add { restore(n) }
        }
        labels.add("Переместить…")
        acts.add { moveDialog(n) }
        labels.add("Переименовать")
        acts.add { rename(n) }
        labels.add(if (inTrash) "Удалить навсегда" else "В корзину")
        acts.add { delete(n) }
        AlertDialog.Builder(this)
            .setTitle(n.name)
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .showSecure()
    }

    /** Текущая и прежние версии файла с датой, временем и размером. Нажатие сохраняет выбранную версию на устройство. */
    private fun showVersions(n: Node) {
        val all = listOf(n) + Repo.versionsOf(n)
        val total = all.size
        val labels = all.mapIndexed { i, v ->
            val head = if (i == 0) "Версия $total (текущая)" else "Версия ${total - i}"
            "$head\n${formatDateTime(v.ts)} • ${formatSize(v.size)}"
        }
        AlertDialog.Builder(this)
            .setTitle(if (total == 1) "${n.name}: прежних версий нет" else n.name)
            .setItems(labels.toTypedArray()) { _, i -> pickSaveLocation(all[i]) }
            .setNegativeButton("Закрыть", null)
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
    private fun mutate(done: String? = null, block: suspend () -> Unit) {
        spinner.visibility = View.VISIBLE
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                if (done != null) toast(done)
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

    /** Возвращает файл в папку, откуда его убрали в корзину; если она неизвестна или удалена, то в корень. */
    private fun restore(n: Node) {
        val dest = n.restoreTo?.let { Repo.node(it) }
            ?.takeIf { (it.type == 1 || it.type == 2) && !Repo.isInTrash(it) }
            ?: Repo.root ?: return
        val where = if (dest.type == 2) "Облачный диск" else dest.name
        mutate("Восстановлено в: $where") { acc.api.move(n, dest) }
    }

    private fun moveDialog(n: Node) {
        val start = current()?.takeIf { it.type != 4 && !Repo.isInTrash(it) && it.handle != n.handle } ?: Repo.root ?: return
        pickFolder("Переместить", "Переместить сюда", start, n) { target ->
            if (target.handle == n.parent) toast("Файл уже в этой папке")
            else mutate("Перемещено") { acc.api.move(n, target) }
        }
    }

    private fun rename(n: Node) {
        ask("Переименовать", n.name) { name -> mutate { acc.api.rename(acc.session, n, name) } }
    }

    private fun delete(n: Node) {
        if (Repo.isInTrash(n)) {
            confirm("Удалить навсегда?", n.name) { mutate { acc.api.deleteForever(n) } }
        } else {
            val trash = Repo.trash ?: return
            confirm("Переместить в корзину?", n.name) { mutate { acc.api.moveToTrash(acc.session, n, trash) } }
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
                if (n != null && uri != null) downloadToDevice(acc, n, uri)
            }
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun uploadAll(uris: List<Uri>, target: Node) {
        uploadFiles(acc, uris, target) { }
    }

    /** Итог фоновой передачи: показываем сообщение и обновляем список. */
    private val xferListener: (String) -> Unit = { msg ->
        seenFinished = TransferQueue.finishedCount
        toast(msg)
        if (::acc.isInitialized) reload()
    }

    private var seenFinished = TransferQueue.finishedCount

    override fun onStart() {
        super.onStart()
        TransferQueue.listeners.add(xferListener)
        // передача закончилась, пока экран был в фоне: список мог устареть
        if (seenFinished != TransferQueue.finishedCount) {
            seenFinished = TransferQueue.finishedCount
            if (::acc.isInitialized) reload()
        }
    }

    override fun onStop() {
        TransferQueue.listeners.remove(xferListener)
        super.onStop()
    }

    companion object {
        const val REQ_UPLOAD = 11
        const val REQ_SAVE = 12
    }
}
