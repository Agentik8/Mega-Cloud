package com.agentik8.megalite

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.drawable.GradientDrawable
import androidx.exifinterface.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.HorizontalScrollView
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import android.util.LruCache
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
    private val selected = LinkedHashSet<String>()
    private var sortMode = 0
    private var sortDescending = false
    private var typeFilter = 0
    private var gridMode = false
    private lateinit var list: ListView
    private lateinit var grid: GridView
    private lateinit var empty: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var breadcrumb: LinearLayout
    private lateinit var storageLabel: TextView
    private lateinit var storageProgress: ProgressBar
    private lateinit var selectionBar: LinearLayout
    private lateinit var uploadButton: TextView
    private val thumbnailCache = object : LruCache<String, android.graphics.Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.byteCount
    }
    private val thumbnailJobs = HashMap<String, Job>()

    private val adapter = object : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val ctx = this@BrowserActivity
            val v = convertView as? LinearLayout ?: LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                addView(ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(28, 28, 32))
                        cornerRadius = dp(8).toFloat()
                    }
                }, LinearLayout.LayoutParams(dp(64), dp(64)))
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(ctx).apply { textSize = 16f })
                    addView(TextView(ctx).apply {
                        textSize = 12f
                        setTextColor(Color.GRAY)
                    })
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                })
            }
            val n = items[position]
            val inGrid = parent is GridView
            val thumbView = v.getChildAt(0) as ImageView
            val textBox = v.getChildAt(1) as LinearLayout
            val titleView = textBox.getChildAt(0) as TextView
            val metaView = textBox.getChildAt(1) as TextView
            v.orientation = if (inGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            v.gravity = if (inGrid) Gravity.CENTER else Gravity.CENTER_VERTICAL
            thumbView.layoutParams = if (inGrid) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(82)).apply { bottomMargin = dp(8) }
            } else {
                LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginEnd = dp(12) }
            }
            textBox.layoutParams = if (inGrid) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            v.minimumHeight = dp(if (inGrid) 116 else 72)
            v.setPadding(dp(if (inGrid) 10 else 16), dp(if (inGrid) 14 else 12), dp(if (inGrid) 10 else 16), dp(if (inGrid) 14 else 12))
            v.background = GradientDrawable().apply {
                setColor(if (selected.contains(n.handle)) Color.rgb(75, 48, 52) else Color.rgb(38, 38, 42))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), if (selected.contains(n.handle)) Color.rgb(220, 65, 72) else Color.rgb(65, 65, 70))
            }
            (v.layoutParams as? android.widget.AbsListView.LayoutParams)?.let { }
            // Обрабатываем нажатия на самой карточке: так ListView/GridView
            // не теряют события из-за фокусируемых дочерних представлений.
            v.isFocusable = false
            v.isClickable = true
            titleView.isFocusable = false
            titleView.isClickable = false
            metaView.isFocusable = false
            metaView.isClickable = false
            v.setOnClickListener { handleItemTap(n) }
            v.setOnLongClickListener {
                toggleSelected(n)
                true
            }
            titleView.gravity = if (inGrid) Gravity.CENTER else Gravity.START
            titleView.textSize = if (inGrid) 14f else 16f
            titleView.maxLines = if (inGrid) 3 else 2
            titleView.text = (if (selected.contains(n.handle)) "☑ " else "") + (if (n.isFolder) "📁 " else fileGlyph(n.name) + " ") + n.name
            metaView.gravity = if (inGrid) Gravity.CENTER else Gravity.START
            metaView.text = if (n.isFolder) "Папка" else "${formatSize(n.size)} • ${formatDate(n.ts)}"
            bindThumbnail(n, thumbView)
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
        list = ListView(this)
        list.setPadding(dp(10), dp(6), dp(10), dp(88))
        list.clipToPadding = false
        list.divider = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        list.dividerHeight = dp(8)
        list.selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        list.adapter = adapter
        // Нажатия обрабатываются непосредственно карточками в адаптере.
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = dp(112)
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            setPadding(dp(8), dp(6), dp(8), dp(88))
            clipToPadding = false
            selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = this@BrowserActivity.adapter
            visibility = View.GONE
            // Нажатия обрабатываются непосредственно карточками в адаптере.
        }
        empty = TextView(this).apply {
            text = "Папка пуста\\nНажмите +, чтобы загрузить файлы"
            gravity = Gravity.CENTER
            textSize = 15f
            setTextColor(Color.LTGRAY)
            setPadding(dp(28), dp(24), dp(28), dp(24))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 34, 39))
                cornerRadius = dp(18).toFloat()
            }
            visibility = View.GONE
        }
        spinner = ProgressBar(this)
        storageLabel = TextView(this).apply {
            text = "Хранилище: загрузка…"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            setPadding(dp(14), dp(10), dp(14), dp(5))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 34, 39))
                cornerRadius = dp(12).toFloat()
            }
        }
        storageProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(220, 55, 62))
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Color.rgb(75, 75, 80))
            setPadding(dp(14), 0, dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 34, 39))
                cornerRadius = dp(12).toFloat()
            }
        }
        val frame = FrameLayout(this)
        frame.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        frame.addView(empty, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        frame.addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        uploadButton = TextView(this).apply {
            text = "+"
            textSize = 32f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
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

        selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(7), dp(8), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.rgb(48, 48, 54))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(90, 90, 98))
            }
            visibility = View.GONE
            elevation = dp(10).toFloat()
            addView(selectionAction("Переместить") { moveOrCopySelected(false) })
            addView(selectionAction("Копировать") { moveOrCopySelected(true) })
            addView(selectionAction("Переименовать") {
                selected.singleOrNull()?.let { handle -> Repo.node(handle)?.let { rename(it) } }
            })
            addView(selectionAction("В корзину") { deleteSelected() })
            addView(selectionAction("Ещё") {
                selected.singleOrNull()?.let { handle -> Repo.node(handle)?.let { actionsFor(it) } }
            })
            addView(selectionAction("Снять") {
                selected.clear()
                applyFilter()
                invalidateOptionsMenu()
            })
        }
        val selectionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            addView(selectionBar, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        frame.addView(selectionScroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            setMargins(dp(10), 0, dp(10), dp(16))
        })

        breadcrumb = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 30, 34))
                cornerRadius = dp(12).toFloat()
            }
        }
        val breadcrumbScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(breadcrumb, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(breadcrumbScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(storageLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(storageProgress, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(frame, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        swipeRefresh = SwipeRefreshLayout(this).apply {
            setColorSchemeColors(Color.rgb(220, 40, 48))
            setOnRefreshListener { reload() }
            addView(content)
        }
        setContentView(swipeRefresh)
        reload()
    }

    /** Загружает миниатюры только для небольших медиафайлов; загрузка и расшифровка идут в фоне. */
    private fun bindThumbnail(node: Node, view: ImageView) {
        val supported = !node.isFolder && (
            (kindOf(node.name) == Kind.IMAGE && node.size in 1..(20L * 1024 * 1024)) ||
            (kindOf(node.name) == Kind.VIDEO && node.size in 1..(12L * 1024 * 1024))
        )
        view.tag = node.handle
        view.setImageDrawable(null)
        view.visibility = if (supported) View.VISIBLE else View.INVISIBLE
        if (!supported) return
        thumbnailCache.get(node.handle)?.let {
            view.setImageBitmap(it)
            return
        }
        if (thumbnailJobs.containsKey(node.handle)) return
        thumbnailJobs[node.handle] = scope.launch {
            try {
                val bitmap = withContext(Dispatchers.IO) {
                    val source = Repo.api.sourceForNode(node)
                    val temp = File(cacheDir, "thumb_${node.handle}")
                    try {
                        Repo.api.downloadToFile(source, temp, { _, _ -> }, { ensureActive() })
                        createMediaThumbnail(temp, kindOf(node.name))
                    } finally {
                        temp.delete()
                    }
                }
                if (bitmap != null) {
                    thumbnailCache.put(node.handle, bitmap)
                    adapter.notifyDataSetChanged()
                }
            } catch (_: Exception) {
                // Недоступная миниатюра не должна мешать просмотру списка.
            } finally {
                thumbnailJobs.remove(node.handle)
            }
        }
    }

    private fun createMediaThumbnail(file: File, kind: Kind): android.graphics.Bitmap? {
        return if (kind == Kind.IMAGE) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 360) sample *= 2
            val bitmap = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val rotation = try {
                when (ExifInterface(file.absolutePath).getAttributeInt(
                    androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL
                )) {
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } catch (_: Exception) { 0f }
            if (rotation == 0f) bitmap else android.graphics.Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height,
                android.graphics.Matrix().apply { postRotate(rotation) }, true
            ).also { if (it !== bitmap) bitmap.recycle() }
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } finally {
                retriever.release()
            }
        }
    }

    private fun goToLogin() {
        startActivity(Intent(this, LoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun current(): Node? = stack.lastOrNull()?.let { Repo.node(it) }

    private fun reload() {
        spinner.visibility = View.VISIBLE
        scope.launch {
            try {
                Diag.log("список: запрос файлов")
                val quota = withContext(Dispatchers.IO) {
                    Repo.refresh()
                    runCatching { Repo.api.fetchStorage() }.getOrNull()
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
                    Repo.logout(this@BrowserActivity)
                    toast("Сервер отклонил сессию (-15). Журнал на экране входа.")
                    goToLogin()
                } else toast(e.message ?: "Ошибка")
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
        renderBreadcrumb()
        applyFilter()
    }

    /** Постоянная цепочка пути: переход к любому родителю одним нажатием. */
    private fun renderBreadcrumb() {
        breadcrumb.removeAllViews()
        val path = stack.mapIndexedNotNull { index, handle -> Repo.node(handle)?.let { index to it } }
        path.forEachIndexed { position, entry ->
            val (stackIndex, folder) = entry
            if (position > 0) {
                breadcrumb.addView(TextView(this).apply {
                    text = "›"
                    textSize = 18f
                    setTextColor(Color.GRAY)
                    setPadding(dp(5), 0, dp(5), 0)
                })
            }
            val label = when {
                position == 0 -> "Мой диск"
                stackIndex == path.lastIndex && folder.name.isBlank() -> "Папка"
                else -> folder.name
            }
            val crumb = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(if (stackIndex == stack.lastIndex) Color.WHITE else Color.LTGRAY)
                background = GradientDrawable().apply {
                    setColor(if (stackIndex == stack.lastIndex) Color.rgb(180, 35, 43) else Color.rgb(52, 52, 58))
                    cornerRadius = dp(9).toFloat()
                }
                setPadding(dp(10), dp(7), dp(10), dp(7))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    while (stack.size > stackIndex + 1) stack.removeAt(stack.lastIndex)
                    selected.clear()
                    searchQuery = ""
                    show()
                    invalidateOptionsMenu()
                }
            }
            breadcrumb.addView(crumb)
        }
    }

    /** Фильтрует текущую папку локально: поиск не отправляет имена файлов в сеть. */
    private fun applyFilter() {
        val q = searchQuery.trim()
        val searched = if (q.isEmpty()) folderItems else folderItems.filter { it.name.contains(q, ignoreCase = true) }
        val filtered = searched.filter { n ->
            when (typeFilter) {
                1 -> n.isFolder
                2 -> !n.isFolder && kindOf(n.name) == Kind.IMAGE
                3 -> !n.isFolder && kindOf(n.name) == Kind.VIDEO
                4 -> !n.isFolder && kindOf(n.name) == Kind.AUDIO
                5 -> !n.isFolder && (kindOf(n.name) == Kind.PDF || kindOf(n.name) == Kind.TEXT)
                else -> true
            }
        }
        val sorted = when (sortMode) {
            2 -> filtered.sortedWith(compareBy<Node>({ !it.isFolder }, { it.size }))
            3 -> filtered.sortedWith(compareBy<Node>({ !it.isFolder }, { it.ts }))
            4 -> filtered.sortedWith(compareBy<Node>({ !it.isFolder }, { extOf(it.name) }, { it.name.lowercase() }))
            else -> filtered.sortedWith(compareBy<Node>({ !it.isFolder }, { it.name.lowercase() }))
        }
        items = if (sortDescending) {
            sorted.filter { it.isFolder }.asReversed() + sorted.filterNot { it.isFolder }.asReversed()
        } else sorted
        adapter.notifyDataSetChanged()
        title = if (selected.isEmpty()) (current()?.name ?: "MEGA Lite") else "Выбрано: ${selected.size}"
        empty.text = if (folderItems.isEmpty()) "Папка пуста\nНажмите +, чтобы загрузить файлы" else "Ничего не найдено\nИзмените запрос поиска"
        empty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        updateSelectionActions()
    }

    private fun selectionAction(label: String, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(66, 66, 74))
                cornerRadius = dp(13).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        }

    private fun updateSelectionActions() {
        val active = selected.isNotEmpty()
        selectionBar.visibility = if (active) View.VISIBLE else View.GONE
        uploadButton.visibility = if (active) View.GONE else View.VISIBLE
        val single = selected.size == 1
        selectionBar.getChildAt(2)?.visibility = if (single) View.VISIBLE else View.GONE
        selectionBar.getChildAt(4)?.visibility = if (single) View.VISIBLE else View.GONE
        selectionBar.contentDescription = if (single) {
            "Действия для ${Repo.node(selected.first())?.name.orEmpty()}"
        } else {
            "Действия для ${selected.size} элементов"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selected.isNotEmpty()) {
            selected.clear()
            applyFilter()
            invalidateOptionsMenu()
        } else if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            applyFilter()
        } else if (stack.size > 1) {
            stack.removeAt(stack.size - 1)
            show()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    private fun toggleSelected(n: Node) {
        if (!selected.add(n.handle)) selected.remove(n.handle)
        applyFilter()
        invalidateOptionsMenu()
    }

    private fun handleItemTap(n: Node) {
        if (selected.isNotEmpty()) toggleSelected(n) else onItem(n)
    }

    private fun onItem(n: Node) {
        if (n.isFolder) {
            stack.add(n.handle)
            selected.clear()
            searchQuery = ""
            show()
            invalidateOptionsMenu()
        } else {
            startActivity(Intent(this, PreviewActivity::class.java).putExtra("handle", n.handle).putExtra("token", Repo.intentToken))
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
        menu.add(0, 8, 6, "Сортировка").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 9, 7, "Вид: список / сетка").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 10, 8, "История передач").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 11, 9, "Выбрать все").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 16, 13, "Фильтр по типу").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        menu.add(0, 6, 15, "Выйти").setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(5)?.isChecked = AppLock.enabled(this)
        val sortNames = arrayOf("Имя", "Размер", "Дата", "Тип")
        val sortLabel = sortNames.getOrElse(sortMode.coerceIn(0, 3)) { "Имя" }
        menu.findItem(8)?.title = "Сортировка: $sortLabel ${if (sortDescending) "↓" else "↑"}"
        menu.findItem(9)?.title = if (gridMode) "Вид: список" else "Вид: сетка"
        menu.findItem(16)?.title = when (typeFilter) {
            1 -> "Фильтр: папки"
            2 -> "Фильтр: изображения"
            3 -> "Фильтр: видео"
            4 -> "Фильтр: аудио"
            5 -> "Фильтр: документы"
            else -> "Фильтр по типу"
        }
        menu.findItem(11)?.isVisible = selected.isEmpty()
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            7 -> return true
            2 -> newFolder()
            3 -> openLink()
            5 -> toggleLock()
            8 -> chooseSort()
            9 -> { gridMode = !gridMode; list.visibility = if (gridMode) View.GONE else View.VISIBLE; grid.visibility = if (gridMode) View.VISIBLE else View.GONE }
            10 -> showTransfers()
            11 -> { selected.addAll(items.map { it.handle }); applyFilter(); invalidateOptionsMenu() }
            16 -> chooseTypeFilter()
            6 -> confirm("Выйти из аккаунта?", "Данные сессии будут удалены с устройства.") {
                Repo.logout(this)
                goToLogin()
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun chooseTypeFilter() {
        val labels = arrayOf("Все файлы", "Папки", "Изображения", "Видео", "Аудио", "Документы")
        AlertDialog.Builder(this).setTitle("Показать")
            .setSingleChoiceItems(labels, typeFilter) { dialog, which ->
                typeFilter = which
                dialog.dismiss()
                applyFilter()
            }.setNegativeButton("Сбросить") { dialog, _ ->
                typeFilter = 0
                dialog.dismiss()
                applyFilter()
                invalidateOptionsMenu()
            }.showSecure()
    }

    private fun chooseSort() {
        val labels = arrayOf("По имени", "По размеру", "По дате изменения", "По типу")
        AlertDialog.Builder(this).setTitle("Сортировка")
            .setSingleChoiceItems(labels, sortMode.coerceIn(0, 3)) { d, which ->
                sortMode = which
                d.dismiss()
                applyFilter()
                invalidateOptionsMenu()
            }
            .setNeutralButton(if (sortDescending) "По убыванию ↓" else "По возрастанию ↑") { _, _ ->
                sortDescending = !sortDescending
                applyFilter()
                invalidateOptionsMenu()
                chooseSort()
            }
            .setNegativeButton("Готово", null).showSecure()
    }

    private fun moveOrCopySelected(copy: Boolean) {
        val chosen = selected.mapNotNull { Repo.node(it) }.filter { it.type != 2 && it.type != 4 }
        if (chosen.isNotEmpty()) chooseDestination(chosen, copy, current())
    }

    private fun chooseDestination(nodes: List<Node>, copy: Boolean, start: Node?) {
        val folder = start ?: Repo.root ?: return
        val folders = Repo.children(folder).filter { it.isFolder && it.type != 4 && nodes.none { n -> n.handle == it.handle } }
        val labels = (listOf("Выбрать эту папку: ${folder.name}") + folders.map { it.name }).toTypedArray()
        AlertDialog.Builder(this).setTitle(if (copy) "Копировать в…" else "Переместить в…")
            .setItems(labels) { _, which ->
                if (which == 0) {
                    if (nodes.any { it.handle == folder.handle || (it.isFolder && isDescendant(folder, it)) }) {
                        toast("Нельзя поместить папку внутрь самой себя")
                        return@setItems
                    }
                    mutate {
                        val session = Repo.session ?: throw IllegalStateException("Нет сессии")
                        nodes.forEach { n -> if (copy) Repo.api.copyNode(session, n, folder) else Repo.api.moveNode(n, folder) }
                    }
                    selected.clear()
                    invalidateOptionsMenu()
                } else chooseDestination(nodes, copy, folders[which - 1])
            }.setNegativeButton("Отмена", null).showSecure()
    }

    private fun isDescendant(folder: Node, ancestor: Node): Boolean {
        var parent = folder.parent
        var guard = 0
        while (parent.isNotEmpty() && guard++ < 1000) {
            if (parent == ancestor.handle) return true
            parent = Repo.node(parent)?.parent.orEmpty()
        }
        return false
    }

    private fun deleteSelected() {
        val chosen = selected.mapNotNull { Repo.node(it) }.filter { it.type != 2 && it.type != 4 }
        if (chosen.isEmpty()) return
        confirm("Удалить выбранное?", "Элементов: ${chosen.size}. Переместить в корзину?") {
            mutate {
                val trash = Repo.trash ?: throw IllegalStateException("Корзина недоступна")
                chosen.forEach { Repo.api.moveToTrash(it, trash) }
            }
            selected.clear()
            invalidateOptionsMenu()
        }
    }

    private fun showTransfers() {
        val history = synchronized(transferHistory) { transferHistory.takeLast(30).toList() }
        AlertDialog.Builder(this).setTitle("История передач")
            .setMessage(if (history.isEmpty()) "Передач пока нет" else history.joinToString("\n"))
            .setPositiveButton("Закрыть", null)
            .setNeutralButton("Очистить") { _, _ -> synchronized(transferHistory) { transferHistory.clear() } }
            .showSecure()
    }

    private fun recordTransfer(message: String) {
        val stamp = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).format(java.util.Date())
        synchronized(transferHistory) {
            transferHistory.add("$stamp — $message")
            while (transferHistory.size > 100) transferHistory.removeAt(0)
        }
    }

    private fun fileGlyph(name: String): String = when (kindOf(name)) {
        Kind.IMAGE -> "🖼"
        Kind.VIDEO -> "🎬"
        Kind.AUDIO -> "♫"
        Kind.PDF -> "📕"
        Kind.TEXT -> "📄"
        Kind.OTHER -> "📦"
    }

    private fun fileKindLabel(name: String): String = when (kindOf(name)) {
        Kind.IMAGE -> "Изображение"
        Kind.VIDEO -> "Видео"
        Kind.AUDIO -> "Аудио"
        Kind.PDF -> "PDF-документ"
        Kind.TEXT -> "Текстовый документ"
        Kind.OTHER -> extOf(name).uppercase().ifBlank { "Файл" }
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
        labels.add("Сведения")
        acts.add { showDetails(n) }
        AlertDialog.Builder(this)
            .setTitle(n.name)
            .setItems(labels.toTypedArray()) { _, i -> acts[i]() }
            .showSecure()
    }

    private fun showDetails(n: Node) {
        val kind = if (n.isFolder) "Папка" else fileKindLabel(n.name)
        val parent = Repo.node(n.parent)?.name ?: "—"
        val details = buildString {
            append("Тип: ").append(kind)
            if (!n.isFolder) append("\nРазмер: ").append(formatSize(n.size))
            append("\nИзменено: ").append(formatDate(n.ts).ifBlank { "неизвестно" })
            append("\nРасположение: ").append(parent)
            append("\nИдентификатор: ").append(n.handle)
        }
        AlertDialog.Builder(this).setTitle(n.name).setMessage(details)
            .setPositiveButton("Закрыть", null).showSecure()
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
        ask("Новая папка", "") { name -> mutate { Repo.api.createFolder(Repo.session!!, name, parent) } }
    }

    private fun rename(n: Node) {
        ask("Переименовать", n.name) { name ->
            selected.clear()
            invalidateOptionsMenu()
            mutate { Repo.api.rename(Repo.session!!, n, name) }
        }
    }

    private fun delete(n: Node) {
        if (Repo.isInTrash(n)) {
            confirm("Удалить навсегда?", n.name) { mutate { Repo.api.deleteForever(n) } }
        } else {
            val trash = Repo.trash ?: return
            confirm("Переместить в корзину?", n.name) { mutate { Repo.api.moveToTrash(n, trash) } }
        }
    }

    private fun shareLink(n: Node) {
        scope.launch {
            try {
                val link = withContext(Dispatchers.IO) { Repo.api.exportLink(n) }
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
        val s = Repo.session ?: return
        var job: Job? = null
        val gate = TransferGate()
        val dlg = TransferDialog(this, "Загрузка", gate) { job?.cancel() }
        job = scope.launch {
            try {
                for (uri in uris) {
                    withContext(Dispatchers.IO) {
                        val name = displayName(uri)
                        val tmp = File(cacheDir, "up_${System.nanoTime()}")
                        try {
                            val ins = contentResolver.openInputStream(uri) ?: throw java.io.IOException("Не удалось открыть файл")
                            ins.use { input -> FileOutputStream(tmp).use { input.copyTo(it) } }
                            Repo.api.upload(s, tmp, name, target, { d, t -> dlg.update(d, t) }, { gate.check { ensureActive() } })
                        } finally {
                            tmp.delete()
                        }
                    }
                }
                recordTransfer("Загрузка: ${uris.size} файл(ов) — завершено")
                toast("Загрузка завершена")
            } catch (e: CancellationException) {
                recordTransfer("Загрузка — отменена")
                toast("Загрузка отменена")
            } catch (e: MegaException) {
                recordTransfer("Загрузка — ошибка: ${e.message ?: e.code}")
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                recordTransfer("Загрузка — ошибка: ${e.message ?: "сеть"}")
                toast("Ошибка загрузки: ${e.message ?: "сеть"}")
            } finally {
                dlg.dismiss()
                reload()
            }
        }
    }

    private fun saveTo(n: Node, uri: Uri) {
        var job: Job? = null
        val gate = TransferGate()
        val dlg = TransferDialog(this, n.name, gate) { job?.cancel() }
        job = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val src = Repo.api.sourceForNode(n)
                    val tmp = File(cacheDir, "dl_${System.nanoTime()}")
                    try {
                        Repo.api.downloadToFile(src, tmp, { d, t -> dlg.update(d, t) }, { gate.check { ensureActive() } })
                        val out = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("Не удалось записать файл")
                        out.use { o -> FileInputStream(tmp).use { it.copyTo(o) } }
                    } finally {
                        tmp.delete()
                    }
                }
                recordTransfer("Скачивание: ${n.name} — завершено")
                toast("Файл сохранён")
            } catch (e: CancellationException) {
                recordTransfer("Скачивание: ${n.name} — отменено")
                toast("Скачивание отменено")
            } catch (e: SecurityException) {
                toast(e.message ?: "Ошибка проверки файла")
            } catch (e: MegaException) {
                recordTransfer("Скачивание: ${n.name} — ошибка: ${e.message ?: e.code}")
                toast(e.message ?: "Ошибка")
            } catch (e: Exception) {
                recordTransfer("Скачивание: ${n.name} — ошибка: ${e.message ?: "сеть"}")
                toast("Ошибка скачивания: ${e.message ?: "сеть"}")
            } finally {
                dlg.dismiss()
            }
        }
    }

    companion object {
        const val REQ_UPLOAD = 11
        const val REQ_SAVE = 12
        private val transferHistory = ArrayList<String>()
    }
}
