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
    val rawKey: ByteArray, // расшифрованный ключ узла: 16 байт у папки, 32 у файла
    val fileAttributes: String = ""
) {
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
        -9 -> "Неверный email или пароль"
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

    fun login(email: String, password: String, mfa: String?): Session {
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
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val type = o.optInt("t")
            val handle = o.getString("h")
            val parent = o.optString("p")
            when (type) {
                2 -> out.add(Node(handle, parent, 2, "Облачный диск", 0, 0, ByteArray(0)))
                4 -> out.add(Node(handle, parent, 4, "Корзина", 0, 0, ByteArray(0)))
                3 -> {}
                else -> {
                    val keyField = o.optString("k")
                    var key: ByteArray? = null
                    for (part in keyField.split("/")) {
                        val idx = part.indexOf(':')
                        if (idx <= 0) continue
                        if (part.substring(0, idx) != s.userHandle) continue
                        try {
                            val enc = Crypto.unb64(part.substring(idx + 1))
                            if (enc.size == 16 || enc.size == 32) key = Crypto.ecb(s.masterKey, enc, false)
                        } catch (e: Exception) {
                            key = null
                        }
                    }
                    if (key == null) continue // чужие общие папки не поддерживаются
                    val tmp = Node(handle, parent, type, "", o.optLong("s"), o.optLong("ts"), key, o.optString("fa"))
                    val attrs = Crypto.decryptAttr(o.optString("a"), tmp.aesKey)
                    tmp.name = attrs?.optString("n")?.takeIf { it.isNotBlank() } ?: "(без имени)"
                    out.add(tmp)
                }
            }
        }
        return out
    }

    // ---------- Миниатюры MEGA (file attributes) ----------

    private data class FileAttribute(val type: Int, val handle: String)

    private fun thumbnailAttribute(n: Node): FileAttribute? {
        if (n.isFolder || n.fileAttributes.isBlank()) return null
        // Accept both node-qualified fa entries and legacy type-prefixed entries.
        // A node-qualified entry is preferred to avoid selecting another node attribute.
        val qualified = Regex(Regex.escape(n.handle) + ":(0|1)\\*([^/]+)")
            .findAll(n.fileAttributes).toList()
        val candidates = if (qualified.isNotEmpty()) qualified else {
            Regex("""(?:^|/)(0|1)\\*([^/]+)""").findAll(n.fileAttributes).toList()
        }
        val match = candidates.firstOrNull { it.groupValues[1] == "0" }
            ?: candidates.firstOrNull { it.groupValues[1] == "1" }
            ?: return null
        return FileAttribute(match.groupValues[1].toInt(), match.groupValues[2])
    }
    fun hasThumbnail(n: Node): Boolean = thumbnailAttribute(n) != null

    /** Fetches only MEGA file attributes; original media is never downloaded. */
    fun downloadThumbnail(n: Node, dest: File, check: () -> Unit = {}): Boolean {
        val attribute = thumbnailAttribute(n) ?: return false
        val attrHandle = attribute.handle
        check()
        val response = obj(JSONObject().put("a", "ufa").put("r", 1).put("fah", attrHandle).put("ssl", 2).put("v", 3))
        val url = response.getString("p").trimEnd('/') + "/" + attribute.type
        val payload = Crypto.unb64(attrHandle)
        if (payload.size != 8) throw IOException("Некорректный идентификатор file attribute MEGA")
        val conn = open(url)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(payload.size)
            conn.outputStream.use { it.write(payload) }
            if (conn.responseCode != 200) throw IOException("HTTP " + conn.responseCode)
            check()
            val data = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    check()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 2 * 1024 * 1024 + 12) throw IOException("Миниатюра MEGA превышает допустимый размер")
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            if (data.size < 12) throw IOException("Некорректный ответ миниатюры MEGA")
            val length = (data[8].toInt() and 0xff) or ((data[9].toInt() and 0xff) shl 8) or
                ((data[10].toInt() and 0xff) shl 16) or ((data[11].toInt() and 0xff) shl 24)
            if (length <= 0 || length > 2 * 1024 * 1024 || data.size != 12 + length || length % 16 != 0) {
                throw IOException("Некорректный размер миниатюры MEGA")
            }
            val encrypted = data.copyOfRange(12, 12 + length)
            val decrypted = Crypto.cbcZeroIv(n.aesKey, encrypted, false).copyOf(length)
            dest.parentFile?.mkdirs()
            dest.writeBytes(decrypted)
            return true
        } catch (t: Throwable) {
            dest.delete()
            throw t
        } finally {
            conn.disconnect()
        }
    }
    // ---------- Скачивание ----------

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
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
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

    fun upload(s: Session, file: File, name: String, parent: Node, progress: (Long, Long) -> Unit, check: () -> Unit) {
        val size = file.length()
        if (size <= 0) throw IOException("Пустые файлы загрузить нельзя")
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
        call(JSONObject().put("a", "p").put("t", parent.handle).put("n", JSONArray().put(node)))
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

    fun rename(s: Session, n: Node, newName: String) {
        call(
            JSONObject().put("a", "a").put("n", n.handle)
                .put("attr", Crypto.encryptAttr(newName, n.aesKey))
                .put("key", Crypto.b64(Crypto.ecb(s.masterKey, n.rawKey, true)))
        )
    }

    fun moveNode(n: Node, destination: Node) {
        if (n.handle == destination.handle) throw IllegalArgumentException("Папка не может быть собственным назначением")
        call(JSONObject().put("a", "m").put("n", n.handle).put("t", destination.handle))
    }

    /** Создаёт копию узла в том же аккаунте, сохраняя исходные зашифрованные атрибуты и ключ. */
    fun copyNode(s: Session, n: Node, destination: Node) {
        val copied = JSONObject()
            .put("h", n.handle)
            .put("t", n.type)
            .put("a", Crypto.encryptAttr(n.name, n.aesKey))
            .put("k", Crypto.b64(Crypto.ecb(s.masterKey, n.rawKey, true)))
        call(JSONObject().put("a", "p").put("t", destination.handle).put("n", JSONArray().put(copied)))
    }

    fun moveToTrash(n: Node, trash: Node) {
        call(JSONObject().put("a", "m").put("n", n.handle).put("t", trash.handle))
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
