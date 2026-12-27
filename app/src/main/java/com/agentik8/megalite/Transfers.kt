package com.agentik8.megalite

import android.app.AlertDialog
import android.net.Uri
import android.provider.OpenableColumns
import android.view.View
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.resume

/** Что делать, если файл с таким именем уже есть в папке. */
enum class Conflict { REPLACE, RENAME, SKIP }

/** Имя от стороннего приложения не доверяем: убираем разделители путей и управляющие символы. */
fun safeName(raw: String): String {
    val s = raw.map { if (it == '/' || it == '\\' || it.code < 32) '_' else it }.joinToString("").trim().take(200)
    return s.ifBlank { "file" }
}

fun BaseActivity.displayName(uri: Uri): String {
    try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val v = c.getString(0)
                if (!v.isNullOrBlank()) return safeName(v)
            }
        }
    } catch (e: Exception) {
        // имя не получили: ниже подставим стандартное
    }
    return "file"
}

/** «имя (1).расширение», пока имя не перестанет совпадать с занятыми. */
fun uniqueName(name: String, taken: Set<String>): String {
    if (name !in taken) return name
    val dot = name.lastIndexOf('.')
    val base = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var i = 1
    while (true) {
        val c = "$base ($i)$ext"
        if (c !in taken) return c
        i++
    }
}

private suspend fun BaseActivity.askConflict(name: String, existingIsFolder: Boolean, more: Boolean): Pair<Conflict, Boolean> =
    suspendCancellableCoroutine { cont ->
        val all = CheckBox(this).apply {
            text = "Для всех следующих файлов"
            visibility = if (more) View.VISIBLE else View.GONE
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(all)
        }
        val b = AlertDialog.Builder(this)
            .setTitle("Такое имя уже есть")
            .setMessage(
                if (existingIsFolder) "В этой папке уже есть папка «$name»."
                else "В этой папке уже есть файл «$name». «Заменить» добавит новую версию, прежняя останется в списке версий."
            )
            .setView(box)
            .setCancelable(false)
            .setNeutralButton("Переименовать") { _, _ -> if (cont.isActive) cont.resume(Conflict.RENAME to all.isChecked) }
            .setNegativeButton("Пропустить") { _, _ -> if (cont.isActive) cont.resume(Conflict.SKIP to all.isChecked) }
        if (!existingIsFolder) b.setPositiveButton("Заменить") { _, _ -> if (cont.isActive) cont.resume(Conflict.REPLACE to all.isChecked) }
        val d = b.showSecure()
        cont.invokeOnCancellation { runCatching { d.dismiss() } }
    }

private suspend fun BaseActivity.askText(title: String, initial: String): String? =
    suspendCancellableCoroutine { cont ->
        val input = EditText(this).apply {
            setText(initial)
            setSingleLine()
            noKeyboardLearning()
            setSelection(0, initial.length)
        }
        val d = AlertDialog.Builder(this).setTitle(title).setView(input).setCancelable(false)
            .setPositiveButton("OK") { _, _ -> if (cont.isActive) cont.resume(input.text.toString()) }
            .setNegativeButton("Отмена") { _, _ -> if (cont.isActive) cont.resume(null) }
            .showSecure()
        cont.invokeOnCancellation { runCatching { d.dismiss() } }
    }

private fun BaseActivity.sizeOf(uri: Uri): Long {
    try {
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
    } catch (e: Exception) {
        // размер неизвестен: прогресс копирования будет без процентов
    }
    return -1L
}

/**
 * Готовит файлы к загрузке и ставит их в очередь фоновой передачи. Если имя занято, спрашивает: заменить
 * (новая версия, старая остаётся), переименовать или пропустить. Принимает только адреса content://:
 * файлы из собственных каталогов приложения не читаются. Файл копируется сразу, пока у нас есть доступ к адресу
 * (после закрытия экрана приёма доступ к чужому файлу может пропасть), а дальше загрузку ведёт сервис.
 */
fun BaseActivity.uploadFiles(acc: Active, uris: List<Uri>, target: Node, onFinished: () -> Unit) {
    val s = acc.session
    askNotificationPermission()
    scope.launch {
        val job = coroutineContext[Job]
        var queued = 0
        var skipped = 0
        var applyAll: Conflict? = null
        val existingByName = Repo.children(target).filter { it.type != 4 }.associateBy { it.name }
        val taken = HashSet<String>(existingByName.keys)
        try {
            for ((index, uri) in uris.withIndex()) {
                if (uri.scheme != "content") {
                    skipped++
                    continue
                }
                var name = displayName(uri)
                var replace: Node? = null
                val existing = existingByName[name]
                if (name in taken) {
                    var choice = applyAll
                    if (choice == null) {
                        val (c, forAll) = askConflict(name, existing?.isFolder == true, index < uris.size - 1)
                        choice = c
                        if (forAll) applyAll = c
                    }
                    // заменить можно только существующий файл, а не папку и не файл, добавленный в этой же партии
                    if (choice == Conflict.REPLACE && (existing == null || existing.isFolder)) choice = Conflict.RENAME
                    if (choice == Conflict.SKIP) {
                        skipped++
                        continue
                    }
                    if (choice == Conflict.REPLACE) {
                        replace = existing
                    } else {
                        var candidate = uniqueName(name, taken)
                        if (applyAll == null) {
                            var cancelled = false
                            while (true) {
                                val typed = askText("Новое имя", candidate)?.let { safeName(it) }
                                if (typed == null) {
                                    cancelled = true
                                    break
                                }
                                if (typed in taken) {
                                    toast("Такое имя уже занято")
                                    candidate = uniqueName(typed, taken)
                                    continue
                                }
                                candidate = typed
                                break
                            }
                            if (cancelled) {
                                skipped++
                                continue
                            }
                        }
                        name = candidate
                    }
                }
                val tmp = File(xferDir(this@uploadFiles), "up_${System.nanoTime()}")
                val total = sizeOf(uri)
                val dlg = TransferDialog(this@uploadFiles, "Подготовка: $name") { job?.cancel() }
                TransferQueue.beginPrepare()
                try {
                    withContext(Dispatchers.IO) {
                        val ins = contentResolver.openInputStream(uri) ?: throw IOException("Не удалось открыть файл")
                        ins.use { input ->
                            FileOutputStream(tmp).use { out ->
                                val buf = ByteArray(65536)
                                var done = 0L
                                while (true) {
                                    ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    out.write(buf, 0, n)
                                    done += n
                                    if (total > 0) dlg.update(done, total)
                                }
                            }
                        }
                    }
                    val upName = name
                    val upReplace = replace
                    val api = acc.api
                    TransferQueue.enqueue(this@uploadFiles, XferTask(acc.id, upName, true, { tmp.delete() }) { progress, check ->
                        val accepted = api.upload(s, tmp, upName, target, progress, check, upReplace)
                        if (upReplace != null && !accepted) "«$upName» загружен отдельной копией: сервер не принял замену" else null
                    })
                } catch (e: Throwable) {
                    tmp.delete()
                    throw e
                } finally {
                    dlg.dismiss()
                    TransferQueue.endPrepare()
                }
                taken.add(name)
                queued++
            }
            if (queued > 0) toast("Передача идёт в фоне, ход виден в шторке" + if (skipped > 0) " (пропущено: $skipped)" else "")
            else if (skipped > 0) toast("Пропущено: $skipped")
        } catch (e: CancellationException) {
            toast("Подготовка отменена" + if (queued > 0) " (в очереди: $queued)" else "")
        } catch (e: Exception) {
            Diag.log("загрузка: подготовка: ${e.javaClass.simpleName}: ${e.message}")
            toast("Не удалось подготовить файл: ${e.message ?: "ошибка"}")
        } finally {
            onFinished()
        }
    }
}

/** Скачивание в выбранное место на устройстве выполняется в фоне. Доступ к адресу сохраняем, пока идёт передача. */
fun BaseActivity.downloadToDevice(acc: Active, n: Node, uri: Uri) {
    askNotificationPermission()
    val app = applicationContext
    try {
        contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    } catch (e: Exception) {
        // не у всех поставщиков есть постоянный доступ: тогда доступ сохраняется, пока жив процесс
    }
    val tmp = File(xferDir(this), "dl_${System.nanoTime()}")
    val api = acc.api
    try {
        TransferQueue.enqueue(this, XferTask(acc.id, n.name, false, {
            tmp.delete()
            try {
                app.contentResolver.releasePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (e: Exception) {
                // доступа могло и не быть
            }
        }) { progress, check ->
            val src = api.sourceForNode(n)
            api.downloadToFile(src, tmp, progress, check)
            val out = app.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Не удалось записать файл")
            out.use { o -> java.io.FileInputStream(tmp).use { it.copyTo(o) } }
            null
        })
        toast("Скачивание идёт в фоне, ход виден в шторке")
    } catch (e: Exception) {
        toast(e.message ?: "Не удалось начать скачивание")
    }
}

/** Окно выбора папки: заходите в папки по нажатию, кнопка подтверждает выбор. Узел exclude и его содержимое недоступны. */
fun BaseActivity.pickFolder(title: String, confirmLabel: String, start: Node, exclude: Node?, onPick: (Node) -> Unit) {
    var cur: Node = start
    val rows = ArrayList<Node?>() // null означает «наверх»
    val ad = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, ArrayList())
    val lv = ListView(this)
    lv.adapter = ad
    lateinit var dlg: AlertDialog
    fun rebuild() {
        rows.clear()
        ad.clear()
        if (cur.type != 2) {
            rows.add(null)
            ad.add("\u2B06  Наверх")
        }
        Repo.children(cur).filter { it.type == 1 && it.handle != exclude?.handle }
            .sortedBy { it.name.lowercase() }
            .forEach {
                rows.add(it)
                ad.add("\uD83D\uDCC1  " + it.name)
            }
        ad.notifyDataSetChanged()
        dlg.setTitle(if (cur.type == 2) "Облачный диск" else cur.name)
    }
    lv.setOnItemClickListener { _, _, pos, _ ->
        cur = rows[pos] ?: Repo.node(cur.parent) ?: Repo.root ?: return@setOnItemClickListener
        rebuild()
    }
    dlg = AlertDialog.Builder(this)
        .setTitle(title)
        .setView(lv)
        .setPositiveButton(confirmLabel) { _, _ -> onPick(cur) }
        .setNegativeButton("Отмена", null)
        .showSecure()
    rebuild()
}
