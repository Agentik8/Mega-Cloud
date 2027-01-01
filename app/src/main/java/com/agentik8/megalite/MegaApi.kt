package com.agentik8.megalite

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

class MegaException(val code: Int, message: String) : Exception(message)

class Session(val sid: String, val masterKey: ByteArray, val userHandle: String, val email: String)

class Node(
    val handle: String,
    val parent: String,
    val type: Int, // 0 файл, 1 папка, 2 облако, 3 входящие, 4 корзина
    var name: String,
    val size: Long,
    val ts: Long,
    val rawKey: ByteArray // расшифрованный ключ узла: 16 байт у папки, 32 у файла
) {
    /** Расшифрованные атрибуты узла целиком: при переименовании и пометке для восстановления прочие поля сохраняются. */
    var attrs: JSONObject? = null
    /** Поле fa: ссылки на миниатюру (тип 0) и крупный предпросмотр (тип 1), которые MEGA хранит отдельно от файла. */
    var fa: String? = null
    /** Папка, из которой узел убрали в корзину (атрибут rr, его же ставит веб-версия). */
    val restoreTo: String? get() = attrs?.optString("rr")?.takeIf { it.isNotBlank() }
    val isFolder get() = type != 0
    val aesKey: ByteArray
        get() = if (type == 0 && rawKey.size == 32) Crypto.xor(rawKey.copyOfRange(0, 16), rawKey.copyOfRange(16, 32)) else rawKey
}

/** Всё необходимое для скачивания и расшифровки файла. */
class DlSource(
    val url: String,
    val size: Long,
    val key: ByteArray,
    val nonce: ByteArray,
    val metaMac: ByteArray,
    val name: String
)

class MegaApi {
    @Volatile
    var sid: String? = null
    private val seq = AtomicLong(Crypto.rng.nextInt(1_000_000).toLong())

    private fun explain(code: Int): String = when (code) {
        -2 -> "Неверные параметры запроса"
        -3, -4 -> "Сервер перегружен, попробуйте позже"
        -6 -> "Слишком много попыток, подождите немного"
        -8 -> "Код двухфакторной аутентификации не принят: он неверный или успел устареть. Введите новый код"
        -9 -> "Не найдено на сервере MEGA (-9)"
        -11 -> "Нет доступа"
        -13 -> "Файл недоступен"
        -15 -> "Сессия истекла, войдите снова"
        -16 -> "Аккаунт заблокирован"
        -17 -> "Превышена квота"
        -26 -> "Нужен код двухфакторной аутентификации"
        else -> "Ошибка MEGA ($code)"
    }

    fun open(url: String): HttpURLConnection {
        val u = URL(url.replaceFirst("http://", "https://"))
        if (u.protocol != "https") throw IOException("Небезопасное соединение запрещено")
        val c = u.openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        return c
    }

    /** Один запрос к API. Возвращает JSONObject, строку или число. */
    fun call(cmd: JSONObject): Any {
        var attempt = 0
        var challenges = 0
        var proof: String? = null
        var diag = ""
        val reqId = seq.incrementAndGet()
        while (true) {
            val s = sid
            val url = "https://g.api.mega.co.nz/cs?id=$reqId" + (if (s != null) "&sid=$s" else "")
            val conn = open(url)
            var text = ""
            var challenge: String? = null
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                if (proof != null) conn.setRequestProperty("X-Hashcash", proof)
                conn.outputStream.use { it.write(JSONArray().put(cmd).toString().toByteArray()) }
                val code = conn.responseCode
                if (code == 402) {
                    // MEGA просит доказательство работы (hashcash): решаем задачу и повторяем запрос
                    challenge = conn.getHeaderField("X-Hashcash") ?: throw IOException("Сервер MEGA отклонил запрос (402)")
                } else {
                    if (code != 200) throw IOException("HTTP $code")
                    text = conn.inputStream.use { String(it.readBytes()) }.trim()
                }
            } finally {
                conn.disconnect()
            }
            if (challenge != null) {
                if (++challenges > 5) throw IOException("Сервер MEGA не принял проверку (402). $diag")
                val parts = challenge.split(":")
                val easiness = parts.getOrNull(1)?.toIntOrNull()
                if (parts.size != 4 || parts[0] != "1" || easiness == null || easiness !in 0..255) {
                    throw IOException("Неизвестный формат проверки MEGA")
                }
                val t0 = System.currentTimeMillis()
                val nonce = Hashcash.solve(parts[3], easiness)
                diag += "[сложность $easiness, решено за ${(System.currentTimeMillis() - t0) / 1000.0} с] "
                proof = "1:${parts[3]}:$nonce"
                continue
            }
            val value: Any = if (text.startsWith("[")) JSONArray(text).get(0) else text.toIntOrNull() ?: throw IOException("Некорректный ответ сервера")
            if (value is Int && value < 0) {
                if ((value == -3 || value == -4) && attempt < 5) {
                    attempt++
                    Thread.sleep(300L * attempt)
                    continue
                }
                Diag.log("API: команда '${cmd.optString("a")}' вернула $value")
                throw MegaException(value, explain(value) + (if (diag.isNotEmpty()) " $diag" else ""))
            }
            return value
        }
    }

    private fun obj(cmd: JSONObject): JSONObject = call(cmd) as? JSONObject ?: throw IOException("Некорректный ответ сервера")

    // ---------- Вход ----------

    // Ключ, посчитанный при первой попытке: при вводе кода 2FA не тратим время заново,
    // иначе одноразовый код успевает устареть.
    private var pendingKey: ByteArray? = null
    private var pendingHash: String? = null
    private var pendingEmail: String? = null

    fun login(email: String, password: String, mfa: String?): Session = try {
        loginInternal(email, password, mfa)
    } catch (e: MegaException) {
        if (e.code == -9) throw MegaException(-9, "Неверный email или пароль") else throw e
    }

    private fun loginInternal(email: String, password: String, mfa: String?): Session {
        val e = email.trim().lowercase()
        sid = null
        val pwKey: ByteArray
        val uh: String
        val cachedKey = pendingKey
        val cachedHash = pendingHash
        if (!mfa.isNullOrBlank() && cachedKey != null && cachedHash != null && pendingEmail == e) {
            pwKey = cachedKey
            uh = cachedHash
        } else {
            val pre = obj(JSONObject().put("a", "us0").put("user", e))
            if (pre.optInt("v", 1) == 2) {
                val r = Crypto.deriveV2(password, pre.getString("s"))
                pwKey = r.first
                uh = r.second
            } else {
                pwKey = Crypto.prepareKeyV1(password.toByteArray(Charsets.UTF_8))
                uh = Crypto.stringHashV1(e, pwKey)
            }
            pendingKey = pwKey
            pendingHash = uh
            pendingEmail = e
        }
        val cmd = JSONObject().put("a", "us").put("user", e).put("uh", uh)
        if (!mfa.isNullOrBlank()) cmd.put("mfa", mfa.trim())
        val r = try {
            obj(cmd)
        } catch (ex: MegaException) {
            if (ex.code != -26 && ex.code != -8) clearPending()
            throw ex
        }
        clearPending()
        val master = Crypto.ecb(pwKey, Crypto.unb64(r.getString("k")), false).copyOf(16)
        val newSid: String
        if (r.has("csid")) {
            newSid = Crypto.decryptSessionId(r.getString("csid"), r.getString("privk"), master)
        } else if (r.has("tsid")) {
            val t = Crypto.unb64(r.getString("tsid"))
            val check = Crypto.ecb(master, t.copyOfRange(0, 16), true)
            if (!MessageDigest.isEqual(check, t.copyOfRange(t.size - 16, t.size))) throw MegaException(-9, explain(-9))
            newSid = r.getString("tsid")
        } else throw MegaException(-9, explain(-9))
        sid = newSid
        return Session(newSid, master, r.optString("u"), e)
    }

    fun clearPending() {
        pendingKey = null
        pendingHash = null
        pendingEmail = null
    }

    fun resume(s: Session) {
        sid = s.sid
    }

    // ---------- Квота облачного хранилища ----------

    /** Возвращает использованный объём и общий лимит аккаунта в байтах. */
    fun fetchStorage(): Pair<Long, Long> {
        val s = obj(JSONObject().put("a", "uq").put("strg", 1))
        return s.optLong("cstrg") to s.optLong("mstrg")
    }

    // ---------- Список файлов ----------

    fun fetchNodes(s: Session): List<Node> {
        val r = obj(JSONObject().put("a", "f").put("c", 1).put("r", 1))
        val arr = r.getJSONArray("f")
        val out = ArrayList<Node>()
        val byType = java.util.TreeMap<Int, Int>()
        var noKey = 0
        var badKeyLen = 0
        var noAttr = 0
        var foreignOnly = 0
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val type = o.optInt("t")
            byType[type] = (byType[type] ?: 0) + 1
            val handle = o.getString("h")
            val parent = o.optString("p")
            when (type) {
                2 -> out.add(Node(handle, parent, 2, "Облачный диск", 0, 0, ByteArray(0)))
                4 -> out.add(Node(handle, parent, 4, "Корзина", 0, 0, ByteArray(0)))
                3 -> {}
                else -> {
                    val keyField = o.optString("k")
                    var key: ByteArray? = null
                    var mine = false
                    for (part in keyField.split("/")) {
                        val idx = part.indexOf(':')
                        if (idx <= 0) continue
                        if (part.substring(0, idx) != s.userHandle) continue
                        mine = true
                        try {
                            val enc = Crypto.unb64(part.substring(idx + 1))
                            if (enc.size == 16 || enc.size == 32) key = Crypto.ecb(s.masterKey, enc, false)
                            else badKeyLen++
                        } catch (e: Exception) {
                            key = null
                        }
                    }
                    if (key == null) {
                        if (!mine) foreignOnly++
                        noKey++
                        continue // чужие общие папки не поддерживаются
                    }
                    val tmp = Node(handle, parent, type, "", o.optLong("s"), o.optLong("ts"), key)
                    val attrs = Crypto.decryptAttr(o.optString("a"), tmp.aesKey)
                    if (attrs == null) noAttr++
                    tmp.attrs = attrs
                    tmp.fa = o.optString("fa").takeIf { it.isNotBlank() }
                    tmp.name = attrs?.optString("n")?.takeIf { it.isNotBlank() } ?: "(без имени)"
                    out.add(tmp)
                }
            }
        }
        val fileHandles = out.filter { it.type == 0 }.map { it.handle }.toHashSet()
        val versions = out.count { it.type == 0 && it.parent in fileHandles }
        val handles = out.map { it.handle }.toHashSet()
        val orphans = out.count { it.type != 2 && it.type != 4 && it.parent !in handles }
        val root = out.firstOrNull { it.type == 2 }
        val rootKids = if (root == null) -1 else out.count { it.parent == root.handle }
        val trash = out.firstOrNull { it.type == 4 }
        val trashKids = if (trash == null) -1 else out.count { it.parent == trash.handle }
        Diag.log("узлы: получено ${arr.length()}, по типам $byType, без ключа $noKey (чужой префикс $foreignOnly, длина ключа $badKeyLen), без атрибутов $noAttr, без родителя $orphans, в корне $rootKids, в корзине $trashKids, версий $versions, длина uh ${s.userHandle.length}")
        return out
    }

    // ---------- Скачивание ----------

    /**
     * Миниатюра с сервера MEGA отдельным запросом (атрибут файла типа 0), сам файл не скачивается.
     * Возвращает расшифрованные байты JPEG или null, если у файла миниатюры нет.
     */
    fun fetchThumbnail(n: Node): ByteArray? {
        val fa = n.fa ?: return null
        val types = fa.split('/').mapNotNull { Regex("^\\d+:(\\d+)\\*").find(it.trim())?.groupValues?.get(1) }.joinToString(",")
        val h = fa.split('/').mapNotNull {
            val m = Regex("^\\d+:0\\*([A-Za-z0-9_-]{11})$").find(it.trim())
            m?.groupValues?.get(1)
        }.firstOrNull() ?: run {
            Diag.log("миниатюра: у файла нет типа 0, есть: $types")
            return null
        }
        val hb = Crypto.unb64(h)
        if (hb.size != 8) return null
        val r = obj(JSONObject().put("a", "ufa").put("fah", h).put("ssl", 2).put("r", 1))
        val base = r.optString("p").takeIf { it.isNotBlank() } ?: run {
            Diag.log("миниатюра: сервер не дал адрес")
            return null
        }
        val conn = open("$base/0")
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(hb.size)
            conn.outputStream.use { it.write(hb) }
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            val body = conn.inputStream.use { it.readNBytes(300_000) }
            if (body.size < 12) {
                Diag.log("миниатюра: короткий ответ ${body.size}")
                return null
            }
            val len = (body[8].toInt() and 255) or ((body[9].toInt() and 255) shl 8) or
                ((body[10].toInt() and 255) shl 16) or ((body[11].toInt() and 255) shl 24)
            if (len <= 0 || len > body.size - 12) {
                Diag.log("миниатюра: неверная длина $len из ${body.size}")
                return null
            }
            val enc = body.copyOfRange(12, 12 + len)
            val padded = if (enc.size % 16 == 0) enc else enc.copyOf((enc.size + 15) / 16 * 16)
            return Crypto.cbcZeroIv(n.aesKey, padded, false)
        } finally {
            conn.disconnect()
        }
    }

    fun sourceForNode(n: Node): DlSource {
        val r = obj(JSONObject().put("a", "g").put("g", 1).put("ssl", 2).put("n", n.handle))
        return DlSource(
            r.getString("g"), r.getLong("s"), n.aesKey,
            n.rawKey.copyOfRange(16, 24), n.rawKey.copyOfRange(24, 32), n.name
        )
    }

    fun sourceForLink(handle: String, key32: ByteArray): DlSource {
        val r = obj(JSONObject().put("a", "g").put("g", 1).put("ssl", 2).put("p", handle))
        val aes = Crypto.xor(key32.copyOfRange(0, 16), key32.copyOfRange(16, 32))
        val name = Crypto.decryptAttr(r.getString("at"), aes)?.optString("n")?.takeIf { it.isNotBlank() } ?: "file"
        return DlSource(r.getString("g"), r.getLong("s"), aes, key32.copyOfRange(16, 24), key32.copyOfRange(24, 32), name)
    }

    /** Скачивает и расшифровывает файл, затем проверяет целостность. При ошибке файл удаляется. */
    fun downloadToFile(src: DlSource, dest: File, progress: (Long, Long) -> Unit, check: () -> Unit) {
        val conn = open(src.url)
        try {
            if (conn.responseCode != 200) {
                val hint = if (conn.responseCode == 509) ": превышена квота трафика MEGA" else ""
                throw IOException("сервер файлов ответил HTTP ${conn.responseCode}$hint (${conn.url.host})")
            }
            val cipher = Crypto.ctr(src.key, src.nonce, false)
            val mac = MacCalc(src.key, src.nonce)
            val buf = ByteArray(65536)
            val out = ByteArray(65536)
            var done = 0L
            FileOutputStream(dest).use { fos ->
                conn.inputStream.use { ins ->
                    while (true) {
                        check()
                        val n = ins.read(buf)
                        if (n < 0) break
                        val m = cipher.update(buf, 0, n, out)
                        mac.update(out, 0, m)
                        fos.write(out, 0, m)
                        done += m
                        progress(done, src.size)
                    }
                }
            }
            if (done != src.size) throw IOException("Файл загружен не полностью")
            if (!MessageDigest.isEqual(mac.finish(), src.metaMac)) {
                throw SecurityException("Ошибка проверки целостности файла: данные повреждены или подменены")
            }
        } catch (t: Throwable) {
            dest.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }

    // ---------- Загрузка ----------

    private fun postChunk(url: String, data: ByteArray, len: Int): String {
        var last: Exception? = null
        repeat(3) { attempt ->
            val conn = open(url)
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(len)
                conn.outputStream.use { it.write(data, 0, len) }
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                return conn.inputStream.use { String(it.readBytes()) }.trim()
            } catch (e: Exception) {
                last = e
                Thread.sleep(500L * (attempt + 1))
            } finally {
                conn.disconnect()
            }
        }
        throw last ?: IOException("Ошибка загрузки")
    }

    /**
     * Загружает файл. Если передан replace, новый файл заменяет его как следующая версия (старая версия остаётся на сервере).
     * Возвращает false, если сервер не принял замену и файл создан отдельной копией.
     */
    fun upload(s: Session, file: File, name: String, parent: Node, progress: (Long, Long) -> Unit, check: () -> Unit, replace: Node? = null): Boolean {
        val size = file.length()
        if (size <= 0) throw IOException("Пустые файлы загрузить нельзя")
        Diag.log("загрузка: старт, размер $size, родитель тип ${parent.type}")
        val up = obj(JSONObject().put("a", "u").put("s", size).put("ssl", 2))
        val url = up.getString("p")
        val key = Crypto.random(16)
        val nonce = Crypto.random(8)
        val cipher = Crypto.ctr(key, nonce, true)
        val mac = MacCalc(key, nonce)
        var completion = ""
        var offset = 0L
        var idx = 0
        val buf = ByteArray(1048576)
        val enc = ByteArray(1048576)
        FileInputStream(file).use { ins ->
            while (offset < size) {
                check()
                val len = minOf(megaChunkSize(idx), size - offset).toInt()
                var read = 0
                while (read < len) {
                    val n = ins.read(buf, read, len - read)
                    if (n < 0) throw IOException("Файл изменился во время загрузки")
                    read += n
                }
                mac.update(buf, 0, len)
                val m = cipher.update(buf, 0, len, enc)
                val resp = postChunk("$url/$offset", enc, m)
                if (resp.isNotEmpty()) {
                    val code = resp.toIntOrNull()
                    if (code != null && code < 0) throw MegaException(code, explain(code))
                    completion = resp
                }
                offset += len
                idx++
                progress(offset, size)
            }
        }
        if (completion.isEmpty()) throw IOException("Сервер не подтвердил загрузку")
        val meta = mac.finish()
        val key32 = Crypto.xor(key.copyOfRange(0, 8), nonce) + Crypto.xor(key.copyOfRange(8, 16), meta) + nonce + meta
        val node = JSONObject()
            .put("h", completion).put("t", 0)
            .put("a", Crypto.encryptAttr(name, key))
            .put("k", Crypto.b64(Crypto.ecb(s.masterKey, key32, true)))
        Diag.log("загрузка: данные переданы, токен ${completion.length} симв., создаю узел")
        fun put(withOv: Boolean): Any {
            val nn = JSONObject(node.toString())
            if (withOv && replace != null) nn.put("ov", replace.handle)
            val cmd = JSONObject().put("a", "p").put("t", parent.handle).put("n", JSONArray().put(nn))
            // vb=1 (параметр из SDK MEGA) принудительно сохраняет старую версию, даже если в аккаунте версии отключены:
            // иначе сервер в таком случае отправляет прежний файл в корзину
            if (withOv && replace != null) cmd.put("vb", 1)
            return call(cmd)
        }
        var accepted = true
        val res = if (replace == null) put(false) else try {
            put(true)
        } catch (e: MegaException) {
            // данные уже загружены: лучше создать копию, чем потерять файл
            Diag.log("загрузка: замена отклонена (${e.code}), создаю отдельный файл")
            accepted = false
            put(false)
        }
        val created = (res as? JSONObject)?.optJSONArray("f")
        Diag.log("загрузка: ответ сервера ${res.javaClass.simpleName}, новых узлов ${created?.length() ?: -1}" +
            (created?.optJSONObject(0)?.let { ", тип ${it.optInt("t")}, родитель совпал ${it.optString("p") == parent.handle}" } ?: "") +
            if (replace != null) ", замена: " + (if (accepted) "принята" else "нет") else "")
        created?.optJSONObject(0)?.optString("h")?.takeIf { it.isNotBlank() }?.let { attachThumbnail(file, name, key, it) }
        if (replace != null && accepted) diagnoseReplace(s, replace, created?.optJSONObject(0))
        return accepted
    }

    /** Диагностика замены: где оказался старый узел и включены ли версии в аккаунте. Имён и ключей в журнал не пишем. */
    private fun diagnoseReplace(s: Session, old: Node, newNode: JSONObject?) {
        val newHandle = newNode?.optString("h")
        try {
            newNode?.let { Diag.log("замена: поля нового узла: " + it.keys().asSequence().toList().sorted().joinToString(",")) }
            val raw = obj(JSONObject().put("a", "f").put("c", 1).put("r", 1))
            val parts = raw.keys().asSequence().toList().sorted().joinToString(",") { k ->
                val v = raw.opt(k)
                if (v is JSONArray) "$k[${v.length()}]" else k
            }
            val arr = raw.optJSONArray("f") ?: JSONArray()
            var hasOld = false
            var underNew = 0
            var withOvKey = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("h") == old.handle) hasOld = true
                if (newHandle != null && o.optString("p") == newHandle) underNew++
                if (o.has("ov") || o.has("fv")) withOvKey++
            }
            Diag.log("замена: ответ списка: $parts; старый узел в ответе: $hasOld; узлов под новым: $underNew; с полем ov/fv: $withOvKey")
        } catch (e: Exception) {
            Diag.log("замена: сырой список не прочитан (${e.javaClass.simpleName})")
        }
        try {
            val all = fetchNodes(s)
            val byH = all.associateBy { it.handle }
            val o = byH[old.handle]
            val nw = newHandle?.let { byH[it] }
            val where = when {
                o == null -> "узла нет (удалён)"
                byH[o.parent]?.type == 4 -> "в корзине"
                byH[o.parent]?.type == 0 -> "версия (родитель — файл)"
                else -> "на месте, тип родителя ${byH[o.parent]?.type}"
            }
            Diag.log("замена: старый узел — $where; новый ${if (nw == null) "не найден" else "найден, родитель тип ${byH[nw.parent]?.type}"}")
        } catch (e: Exception) {
            Diag.log("замена: проверка не удалась (${e.javaClass.simpleName})")
        }
        try {
            val r = call(JSONObject().put("a", "uga").put("u", s.userHandle).put("ua", "^!dv").put("v", 1))
            Diag.log("замена: настройка версий в аккаунте: " + when (r) {
                is JSONObject -> "задана (" + r.optString("av").length + " симв.)"
                is Int -> "код $r"
                else -> r.javaClass.simpleName
            })
        } catch (e: MegaException) {
            Diag.log("замена: настройка версий: код ${e.code} (обычно -9 = не задана, версии включены)")
        } catch (e: Exception) {
            Diag.log("замена: настройка версий не прочитана (${e.javaClass.simpleName})")
        }
    }

    /**
     * Создаёт и отправляет миниатюру (атрибут файла типа 0), как это делает веб-версия.
     * Ошибка здесь не должна ломать загрузку: файл уже в облаке.
     */
    private fun attachThumbnail(file: File, name: String, key: ByteArray, nodeHandle: String) {
        try {
            val jpg = Thumbnailer.make(file, name) ?: return
            val padded = jpg.copyOf((jpg.size + 15) / 16 * 16)
            val enc = Crypto.cbcZeroIv(key, padded, true)
            val r = obj(JSONObject().put("a", "ufa").put("s", enc.size).put("ssl", 2))
            val base = r.optString("p").takeIf { it.isNotBlank() } ?: return
            val conn = open(base)
            val handle: ByteArray
            try {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(enc.size)
                conn.outputStream.use { it.write(enc) }
                if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
                handle = conn.inputStream.use { it.readNBytes(64) }
            } finally {
                conn.disconnect()
            }
            if (handle.size != 8) {
                Diag.log("миниатюра: загрузка отклонена, ответ ${handle.size} байт")
                return
            }
            call(JSONObject().put("a", "pfa").put("n", nodeHandle).put("fa", "0*" + Crypto.b64(handle)))
            Diag.log("миниатюра: создана и прикреплена, ${jpg.size} байт")
        } catch (e: Exception) {
            Diag.log("миниатюра: не удалось прикрепить (${e.javaClass.simpleName})")
        }
    }

    // ---------- Операции с узлами ----------

    fun createFolder(s: Session, name: String, parent: Node) {
        val key = Crypto.random(16)
        val node = JSONObject()
            .put("h", "xxxxxxxx").put("t", 1)
            .put("a", Crypto.encryptAttr(name, key))
            .put("k", Crypto.b64(Crypto.ecb(s.masterKey, key, true)))
        call(JSONObject().put("a", "p").put("t", parent.handle).put("n", JSONArray().put(node)))
    }

    private fun withAttrs(n: Node, change: (JSONObject) -> Unit): JSONObject {
        val j = JSONObject(n.attrs?.toString() ?: "{}")
        change(j)
        return j
    }

    private fun writeAttrs(s: Session, n: Node, attrs: JSONObject) {
        call(
            JSONObject().put("a", "a").put("n", n.handle)
                .put("attr", Crypto.encryptAttrJson(attrs, n.aesKey))
                .put("key", Crypto.b64(Crypto.ecb(s.masterKey, n.rawKey, true)))
        )
        n.attrs = attrs
    }

    fun rename(s: Session, n: Node, newName: String) {
        writeAttrs(s, n, withAttrs(n) { it.put("n", newName) })
        n.name = newName
    }

    /** Перемещает узел в другую папку (в том числе в корзину и обратно). */
    fun move(n: Node, target: Node) {
        call(JSONObject().put("a", "m").put("n", n.handle).put("t", target.handle))
    }

    /** Перед переносом в корзину запоминаем исходную папку, чтобы файл можно было вернуть на место. */
    fun moveToTrash(s: Session, n: Node, trash: Node) {
        // без расшифрованных атрибутов запись стёрла бы имя файла, поэтому тогда папку не запоминаем
        if (n.parent.isNotBlank() && n.attrs != null) {
            try {
                writeAttrs(s, n, withAttrs(n) { it.put("rr", n.parent) })
            } catch (e: MegaException) {
                Diag.log("корзина: не удалось запомнить папку (${e.code}), восстановление пойдёт в корень")
            }
        }
        move(n, trash)
    }

    fun deleteForever(n: Node) {
        call(JSONObject().put("a", "d").put("n", n.handle))
    }

    fun exportLink(n: Node): String {
        val r = call(JSONObject().put("a", "l").put("n", n.handle))
        return "https://mega.nz/file/$r#${Crypto.b64(n.rawKey)}"
    }

    companion object {
        /** Разбирает ссылку на файл MEGA. Возвращает (идентификатор, ключ 32 байта) или null. */
        fun parseLink(link: String): Pair<String, ByteArray>? {
            val m = Regex("""mega\.nz/(?:file/([A-Za-z0-9_-]{8})#([A-Za-z0-9_-]{43})|#!([A-Za-z0-9_-]{8})!([A-Za-z0-9_-]{43}))""")
                .find(link.trim()) ?: return null
            val h = m.groupValues[1].ifEmpty { m.groupValues[3] }
            val k = m.groupValues[2].ifEmpty { m.groupValues[4] }
            return try {
                val key = Crypto.unb64(k)
                if (key.size == 32) h to key else null
            } catch (e: Exception) {
                null
            }
        }
    }
}
