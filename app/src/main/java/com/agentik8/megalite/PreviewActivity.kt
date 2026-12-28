package com.agentik8.megalite

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.VideoView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Предпросмотр файла: скачивается во временный приватный файл, расшифровывается, проверяется и удаляется при закрытии. */
class PreviewActivity : BaseActivity() {
    private lateinit var root: FrameLayout
    private lateinit var statusText: TextView
    private lateinit var bar: ProgressBar
    private lateinit var statusBox: LinearLayout
    private var file: File? = null
    private lateinit var api: MegaApi
    private var name = "file"
    private var pdf: PdfRenderer? = null
    private var pdfFd: ParcelFileDescriptor? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        root = FrameLayout(this)
        statusText = TextView(this).apply {
            text = "Загрузка…"
            gravity = Gravity.CENTER
        }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = true
        }
        statusBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(32), 0, dp(32), 0)
            addView(statusText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        root.addView(statusBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setContentView(root)
        scope.launch { load() }
    }

    private suspend fun load() {
        try {
            // Открытие своего файла по handle допускается только изнутри приложения (внешним программам токен неизвестен)
            val handle = intent.getStringExtra("handle")?.takeIf { intent.getStringExtra("token") == Repo.intentToken }
            if (handle == null && intent.dataString == null) throw IOException("Недопустимый запрос")
            val src: DlSource = withContext(Dispatchers.IO) {
                if (handle != null) {
                    if (!Repo.restore(this@PreviewActivity)) throw IOException("Нужно войти в аккаунт")
                    // файл открывается только в том аккаунте, из которого экран был запущен
                    val a = Repo.active?.takeIf { it.id == intent.getStringExtra("acc") } ?: throw IOException("Файл не найден")
                    api = a.api
                    val n = Repo.node(handle) ?: throw IOException("Файл не найден")
                    Diag.log("просмотр: запрос ссылки, тип .${extOf(n.name).take(8)}, размер ${n.size}, ключ ${n.rawKey.size} байт, тип узла ${n.type}")
                    a.api.sourceForNode(n)
                } else {
                    // публичные ссылки открываются отдельным клиентом без сессии: аккаунт к ним не привязывается
                    val link = MegaApi.parseLink(intent.dataString ?: "") ?: throw IOException("Некорректная ссылка MEGA")
                    api = MegaApi()
                    api.sourceForLink(link.first, link.second)
                }
            }
            name = src.name
            title = name
            val external = handle == null
            if ((external || src.size > BIG_PREVIEW) && !confirmOpen(src.name, src.size, external)) {
                finish()
                return
            }
            Diag.log("просмотр: ссылка получена, размер ${src.size}, скачиваем")
            val dir = File(cacheDir, "preview").also { it.mkdirs() }
            val f = File(dir, "p_${System.nanoTime()}")
            file = f
            withContext(Dispatchers.IO) {
                api.downloadToFile(src, f, { d, t ->
                    runOnUiThread {
                        if (t > 0) {
                            bar.isIndeterminate = false
                            bar.progress = (d * 1000 / t).toInt()
                            statusText.text = "${formatSize(d)} из ${formatSize(t)}"
                        }
                    }
                }, { ensureActive() })
            }
            Diag.log("просмотр: скачано и проверено, показываем")
            invalidateOptionsMenu()
            root.removeView(statusBox)
            display(f)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            Diag.log("просмотр: проверка целостности не пройдена")
            fail(e.message ?: "Ошибка проверки файла")
        } catch (e: MegaException) {
            Diag.log("просмотр: ошибка MEGA ${e.code}")
            fail((e.message ?: "Ошибка MEGA") + "\n\nПодробности: меню «⋮» → «Журнал» в списке файлов.")
        } catch (e: Exception) {
            Diag.log("просмотр: ${e.javaClass.simpleName}: ${e.message}")
            fail("Не удалось открыть файл: ${e.message ?: "ошибка сети"}")
        }
    }

    /** Внешняя ссылка или крупный файл: перед скачиванием и показом системными декодерами спрашиваем. */
    private suspend fun confirmOpen(n: String, size: Long, external: Boolean): Boolean =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val msg = buildString {
                append("«").append(n).append("», ").append(formatSize(size)).append(".\n\n")
                if (external) append("Ссылка пришла извне. Файл будет скачан и показан средствами системы; открывайте только то, чему доверяете.")
                else append("Файл большой: скачивание займёт время и трафик.")
            }
            val d = android.app.AlertDialog.Builder(this).setTitle("Открыть файл?").setMessage(msg).setCancelable(false)
                .setPositiveButton("Открыть") { _, _ -> if (cont.isActive) cont.resume(true) { } }
                .setNegativeButton("Отмена") { _, _ -> if (cont.isActive) cont.resume(false) { } }
                .showSecure()
            cont.invokeOnCancellation { runCatching { d.dismiss() } }
        }

    private fun fail(msg: String) {
        root.removeAllViews()
        root.addView(
            TextView(this).apply {
                text = msg
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(24), dp(24), dp(24))
            },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
    }

    private fun display(f: File) {
        try {
            when (kindOf(name)) {
                Kind.IMAGE -> showImage(f)
                Kind.VIDEO, Kind.AUDIO -> showMedia(f)
                Kind.PDF -> showPdf(f)
                Kind.TEXT -> showText(f)
                Kind.OTHER -> showOther()
            }
        } catch (e: OutOfMemoryError) {
            fail("Файл слишком большой для просмотра. Скачайте его на устройство.")
        } catch (e: Exception) {
            fail("Не удалось показать файл: ${e.message ?: "неподдерживаемый формат"}")
        }
    }

    // ---------- Изображения ----------

    private fun showImage(f: File) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2600) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: throw IOException("формат не поддерживается")
        val rotation = try {
            when (ExifInterface(f.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        if (rotation != 0f) {
            val m = Matrix().apply { postRotate(rotation) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val iv = ZoomImageView(this)
        iv.setBackgroundColor(Color.BLACK)
        root.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        iv.setBitmap(bmp)
    }

    // ---------- Видео и аудио ----------

    private fun showMedia(f: File) {
        val vv = VideoView(this)
        val mc = MediaController(this)
        vv.setMediaController(mc)
        vv.setOnPreparedListener {
            mc.setAnchorView(vv)
            vv.start()
        }
        vv.setOnErrorListener { _, _, _ ->
            fail("Не удалось воспроизвести файл")
            true
        }
        root.setBackgroundColor(Color.BLACK)
        root.addView(vv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        vv.setVideoPath(f.absolutePath)
    }

    // ---------- PDF ----------

    private fun showPdf(f: File) {
        val fd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
        pdfFd = fd
        val r = PdfRenderer(fd)
        pdf = r
        val width = resources.displayMetrics.widthPixels
        val lv = ListView(this)
        lv.divider = null
        lv.setBackgroundColor(Color.parseColor("#808080"))
        lv.adapter = object : BaseAdapter() {
            override fun getCount() = r.pageCount
            override fun getItem(position: Int): Any = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val iv = convertView as? ImageView ?: ImageView(this@PreviewActivity).apply {
                    adjustViewBounds = true
                    setPadding(0, dp(4), 0, dp(4))
                }
                synchronized(r) {
                    val page = r.openPage(position)
                    val h = (width.toLong() * page.height / page.width).toInt()
                    val b = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
                    b.eraseColor(Color.WHITE)
                    page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    page.close()
                    iv.setImageBitmap(b)
                }
                return iv
            }
        }
        root.addView(lv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- Текст ----------

    private fun showText(f: File) {
        val limit = 1_000_000
        val buf = ByteArray(limit)
        var n = 0
        FileInputStream(f).use { ins ->
            while (n < limit) {
                val r = ins.read(buf, n, limit - n)
                if (r < 0) break
                n += r
            }
        }
        val tv = TextView(this).apply {
            text = String(buf, 0, n, Charsets.UTF_8) + if (f.length() > limit) "\n\n… (показано первые 1 МБ)" else ""
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        root.addView(ScrollView(this).apply { addView(tv) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    // ---------- Остальные форматы ----------

    private fun showOther() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            addView(TextView(this@PreviewActivity).apply {
                text = "Предпросмотр для этого формата недоступен.\nФайл скачан и проверен — его можно сохранить."
                gravity = Gravity.CENTER
            })
            addView(Button(this@PreviewActivity).apply {
                text = "Сохранить на устройство"
                setOnClickListener { pickSave() }
            })
        }
        root.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    // ---------- Сохранение ----------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Сохранить").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        menu.findItem(1)?.isEnabled = file?.exists() == true && statusBox.parent == null
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) {
            pickSave()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun pickSave() {
        val f = file
        if (f == null || !f.exists()) {
            toast("Файл ещё не загружен")
            return
        }
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_TITLE, name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SAVE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (AppLock.handleResult(this, requestCode, resultCode)) return
        val uri: Uri? = data?.data
        val f = file
        if (requestCode == REQ_SAVE && resultCode == RESULT_OK && uri != null && f != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val out = contentResolver.openOutputStream(uri) ?: throw IOException("Не удалось записать файл")
                        out.use { o -> FileInputStream(f).use { it.copyTo(o) } }
                    }
                    toast("Файл сохранён")
                } catch (e: Exception) {
                    toast("Не удалось сохранить: ${e.message ?: "ошибка"}")
                }
            }
        }
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onDestroy() {
        try {
            pdf?.close()
            pdfFd?.close()
        } catch (e: Exception) {
            // уже закрыто
        }
        file?.delete()
        super.onDestroy()
    }

    companion object {
        const val REQ_SAVE = 21
        const val BIG_PREVIEW = 50L * 1024 * 1024
    }
}

/** Изображение с масштабированием щипком и перетаскиванием. */
class ZoomImageView(ctx: Context) : ImageView(ctx) {
    private val m = Matrix()
    private val vals = FloatArray(9)
    private var bmp: Bitmap? = null
    private var base = 1f
    private var lastX = 0f
    private var lastY = 0f
    private var activeId = -1

    private val detector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            m.getValues(vals)
            val cur = vals[Matrix.MSCALE_X]
            val target = (cur * d.scaleFactor).coerceIn(base, base * 8f)
            val f = target / cur
            m.postScale(f, f, d.focusX, d.focusY)
            clamp()
            imageMatrix = m
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun setBitmap(b: Bitmap) {
        bmp = b
        setImageBitmap(b)
        fit()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        fit()
    }

    private fun fit() {
        val b = bmp ?: return
        if (width == 0 || height == 0) return
        base = minOf(width.toFloat() / b.width, height.toFloat() / b.height)
        m.reset()
        m.postScale(base, base)
        clamp()
        imageMatrix = m
    }

    private fun clamp() {
        val b = bmp ?: return
        val r = RectF(0f, 0f, b.width.toFloat(), b.height.toFloat())
        m.mapRect(r)
        var dx = 0f
        var dy = 0f
        if (r.width() <= width) dx = (width - r.width()) / 2 - r.left
        else if (r.left > 0) dx = -r.left
        else if (r.right < width) dx = width - r.right
        if (r.height() <= height) dy = (height - r.height()) / 2 - r.top
        else if (r.top > 0) dy = -r.top
        else if (r.bottom < height) dy = height - r.bottom
        m.postTranslate(dx, dy)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        detector.onTouchEvent(e)
        if (!detector.isInProgress) {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = e.x
                    lastY = e.y
                    activeId = e.getPointerId(0)
                }
                MotionEvent.ACTION_MOVE -> {
                    val idx = e.findPointerIndex(activeId)
                    if (idx >= 0 && e.pointerCount == 1) {
                        m.postTranslate(e.getX(idx) - lastX, e.getY(idx) - lastY)
                        lastX = e.getX(idx)
                        lastY = e.getY(idx)
                        clamp()
                        imageMatrix = m
                    }
                }
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeId = -1
                    if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) {
                        val i = if (e.actionIndex == 0) 1 else 0
                        lastX = e.getX(i)
                        lastY = e.getY(i)
                        activeId = e.getPointerId(i)
                    }
                }
            }
        }
        return true
    }
}
