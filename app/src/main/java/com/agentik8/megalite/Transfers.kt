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

/**
 * Загружает файлы в папку. Если имя занято, спрашивает: заменить (новая версия, старая остаётся), переименовать или пропустить.
 * Принимает только адреса content://: файлы из собственных каталогов приложения не читаются.
 */
fun BaseActivity.uploadFiles(acc: Active, uris: List<Uri>, target: Node, onFinished: () -> Unit) {
    val s = acc.session
    scope.launch {
        val job = coroutineContext[Job]
        var uploaded = 0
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
                    // заменить можно только существующий файл, а не папку и не файл, загруженный в этой же партии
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
                val dlg = TransferDialog(this@uploadFiles, name) { job?.cancel() }
                var accepted = true
                try {
                    withContext(Dispatchers.IO) {
                        val tmp = File(cacheDir, "up_${System.nanoTime()}")
                        try {
                            val ins = contentResolver.openInputStream(uri) ?: throw IOException("Не удалось открыть файл")
                            ins.use { input -> FileOutputStream(tmp).use { input.copyTo(it) } }
                            accepted = acc.api.upload(s, tmp, name, target, { d, t -> dlg.update(d, t) }, { ensureActive() }, replace)
                        } finally {
                            tmp.delete()
                        }
                    }
                } finally {
                    dlg.dismiss()
                }
                taken.add(name)
                uploaded++
                if (replace != null && !accepted) toast("Сервер не принял замену: «$name» загружен отдельной копией")
            }
            toast("Загружено: $uploaded" + if (skipped > 0) ", пропущено: $skipped" else "")
        } catch (e: CancellationException) {
            toast("Загрузка отменена (загружено: $uploaded)")
        } catch (e: MegaException) {
            Diag.log("загрузка: ошибка MEGA ${e.code}")
            toast(e.message ?: "Ошибка")
        } catch (e: Exception) {
            Diag.log("загрузка: ошибка ${e.javaClass.simpleName}: ${e.message}")
            toast("Ошибка загрузки: ${e.message ?: "сеть"}")
        } finally {
            onFinished()
        }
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
