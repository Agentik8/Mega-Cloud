package com.agentik8.megalite

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.View
import org.json.JSONObject
import java.security.KeyStore
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Сессии хранятся только в зашифрованном виде. У каждого аккаунта своя запись и свой ключ AES-256-GCM
 * в аппаратном Android Keystore (ключ не покидает устройство). Идентификатор записи случаен и не связан с email.
 * Он же подмешивается в шифрование как связанные данные, поэтому записи нельзя подменить друг другом.
 * При удалении аккаунта удаляется и его ключ: зашифрованные данные становятся нечитаемыми.
 */
object SecureStore {
    private const val PREFS = "secure"
    private const val LEGACY_ALIAS = "megalite_session_key"

    private fun alias(id: String) = "megalite_acc_$id"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun keystore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }

    private fun key(alias: String, create: Boolean): SecretKey? {
        val ks = keystore()
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        if (!create) return null
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun newId(): String = Crypto.random(8).joinToString("") { "%02x".format(it) }

    fun ids(ctx: Context): List<String> =
        (prefs(ctx).getString("ids", "") ?: "").split(",").filter { it.isNotBlank() }

    fun active(ctx: Context): String? = prefs(ctx).getString("active", null)?.takeIf { it in ids(ctx) }

    fun setActive(ctx: Context, id: String) {
        prefs(ctx).edit().putString("active", id).commit()
    }

    fun put(ctx: Context, id: String, data: ByteArray) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(alias(id), true))
        c.updateAAD(id.toByteArray())
        val blob = c.iv + c.doFinal(data)
        val ids = (ids(ctx) + id).distinct()
        prefs(ctx).edit().putString("a_$id", Crypto.b64(blob)).putString("ids", ids.joinToString(",")).commit()
    }

    fun get(ctx: Context, id: String): ByteArray? {
        val s = prefs(ctx).getString("a_$id", null) ?: return null
        return try {
            val blob = Crypto.unb64(s)
            val k = key(alias(id), false) ?: return null
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            c.updateAAD(id.toByteArray())
            c.doFinal(blob.copyOfRange(12, blob.size))
        } catch (e: Exception) {
            null
        }
    }

    fun remove(ctx: Context, id: String) {
        val p = prefs(ctx)
        val e = p.edit().remove("a_$id").putString("ids", ids(ctx).filter { it != id }.joinToString(","))
        if (p.getString("active", null) == id) e.remove("active")
        e.commit()
        runCatching { keystore().deleteEntry(alias(id)) }
    }

    /** Переносит одиночную сессию из старого формата (до поддержки нескольких аккаунтов). */
    fun migrateLegacy(ctx: Context): ByteArray? {
        val p = prefs(ctx)
        val s = p.getString("s", null) ?: return null
        p.edit().remove("s").commit()
        val data = try {
            val k = key(LEGACY_ALIAS, false) ?: return null
            val blob = Crypto.unb64(s)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            c.doFinal(blob.copyOfRange(12, blob.size))
        } catch (e: Exception) {
            null
        }
        runCatching { keystore().deleteEntry(LEGACY_ALIAS) }
        return data
    }
}

class AccountInfo(val id: String, val email: String)

/** Активный аккаунт: сессия и её собственный клиент API. Каждый аккаунт получает отдельный клиент, они не делят состояние. */
class Active(val id: String, val api: MegaApi, val session: Session)

/** Состояние приложения в памяти: активный аккаунт и его дерево файлов. */
object Repo {
    const val MAX_ACCOUNTS = 5

    /** Случайный токен процесса: подтверждает, что экран предпросмотра открыт самим приложением. */
    val intentToken: String = Crypto.b64(Crypto.random(16))

    @Volatile
    var active: Active? = null
        private set
    val session: Session? get() = active?.session

    @Volatile
    private var all: Map<String, Node> = emptyMap()
    @Volatile
    private var kids: Map<String, List<Node>> = emptyMap()
    private var loginApiInst: MegaApi? = null

    val root: Node? get() = all.values.firstOrNull { it.type == 2 }
    val trash: Node? get() = all.values.firstOrNull { it.type == 4 }

    fun node(handle: String): Node? = all[handle]

    // ---------- Вход нового аккаунта ----------

    /** Отдельный клиент для входа: вход не должен трогать сессию уже подключённого аккаунта. */
    @Synchronized
    fun loginApi(): MegaApi = loginApiInst ?: MegaApi().also { loginApiInst = it }

    @Synchronized
    fun resetLogin() {
        loginApiInst?.clearPending()
        loginApiInst = null
    }

    // ---------- Аккаунты ----------

    private fun pack(s: Session): ByteArray = JSONObject()
        .put("sid", s.sid).put("mk", Crypto.b64(s.masterKey))
        .put("uh", s.userHandle).put("email", s.email).toString().toByteArray()

    private fun unpack(d: ByteArray): Session {
        val j = JSONObject(String(d))
        return Session(j.getString("sid"), Crypto.unb64(j.getString("mk")), j.getString("uh"), j.getString("email"))
    }

    private fun wipeCache(ctx: Context) {
        ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun migrate(ctx: Context) {
        if (SecureStore.ids(ctx).isNotEmpty()) {
            SecureStore.migrateLegacy(ctx) // остаток старого формата при наличии новых записей просто удаляется
            return
        }
        val d = SecureStore.migrateLegacy(ctx) ?: return
        runCatching { unpack(d) }.getOrNull() ?: return
        val id = SecureStore.newId()
        SecureStore.put(ctx, id, d)
        SecureStore.setActive(ctx, id)
    }

    /** Список сохранённых аккаунтов. Записи, которые не удаётся расшифровать, удаляются. */
    @Synchronized
    fun accounts(ctx: Context): List<AccountInfo> {
        migrate(ctx)
        val out = ArrayList<AccountInfo>()
        for (id in SecureStore.ids(ctx)) {
            val s = SecureStore.get(ctx, id)?.let { runCatching { unpack(it) }.getOrNull() }
            if (s == null) SecureStore.remove(ctx, id) else out.add(AccountInfo(id, s.email))
        }
        return out
    }

    /** Подключает аккаунт: чистит дерево файлов и временные файлы предыдущего, создаёт свой клиент API. */
    private fun activate(ctx: Context, id: String, s: Session) {
        val api = MegaApi()
        api.resume(s)
        val a = Active(id, api, s)
        synchronized(this) {
            active = a
            all = emptyMap()
            kids = emptyMap()
            sizeMemo.clear()
        }
        wipeCache(ctx)
    }

    private fun deactivate(ctx: Context) {
        synchronized(this) {
            active = null
            all = emptyMap()
            kids = emptyMap()
            sizeMemo.clear()
        }
        wipeCache(ctx)
    }

    @Synchronized
    fun restore(ctx: Context): Boolean {
        if (active != null) return true
        val list = accounts(ctx)
        val id = SecureStore.active(ctx)?.takeIf { a -> list.any { it.id == a } } ?: list.firstOrNull()?.id ?: return false
        val s = SecureStore.get(ctx, id)?.let { runCatching { unpack(it) }.getOrNull() } ?: return false
        SecureStore.setActive(ctx, id)
        activate(ctx, id, s)
        return true
    }

    /** Сохраняет только что вошедший аккаунт и делает его активным. Повторный вход в тот же аккаунт обновляет запись. */
    @Synchronized
    fun addOrUpdate(ctx: Context, s: Session) {
        val existing = accounts(ctx).firstOrNull { info ->
            SecureStore.get(ctx, info.id)?.let { runCatching { unpack(it) }.getOrNull() }?.userHandle == s.userHandle
        }
        val id = existing?.id ?: SecureStore.newId()
        SecureStore.put(ctx, id, pack(s))
        SecureStore.setActive(ctx, id)
        activate(ctx, id, s)
    }

    @Synchronized
    fun switchTo(ctx: Context, id: String): Boolean {
        val s = SecureStore.get(ctx, id)?.let { runCatching { unpack(it) }.getOrNull() }
        if (s == null) {
            SecureStore.remove(ctx, id)
            return false
        }
        SecureStore.setActive(ctx, id)
        activate(ctx, id, s)
        return true
    }

    /** Удаляет аккаунт с устройства. Если он был активным, подключается следующий. Возвращает true, если остался хоть один. */
    @Synchronized
    fun remove(ctx: Context, id: String): Boolean {
        TransferQueue.cancelAccount(id)
        ThumbCache.purge(id)
        val wasActive = active?.id == id
        SecureStore.remove(ctx, id)
        if (wasActive) {
            deactivate(ctx)
            val next = accounts(ctx).firstOrNull() ?: return false
            return switchTo(ctx, next.id)
        }
        return SecureStore.ids(ctx).isNotEmpty()
    }

    // ---------- Активность остальных аккаунтов ----------

    @Volatile
    private var lastTouch = 0L

    /**
     * При открытии приложения делает лёгкий запрос (квота хранилища) от имени каждого сохранённого аккаунта,
     * кроме открытого: он и так загружает список. Запросы идут в фоне, по очереди, отдельными клиентами,
     * ничего не меняют и не удаляют. Не чаще раза в час.
     */
    fun touchOthers(ctx: Context) {
        if (!ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("touch_on", true)) return
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (now - lastTouch < 3_600_000L) return
            lastTouch = now
        }
        val app = ctx.applicationContext
        val skip = active?.id
        Thread {
            var ok = 0
            var expired = 0
            var failed = 0
            for (id in SecureStore.ids(app)) {
                if (id == skip) continue
                val s = SecureStore.get(app, id)?.let { runCatching { unpack(it) }.getOrNull() } ?: continue
                try {
                    val api = MegaApi()
                    api.resume(s)
                    api.fetchStorage()
                    ok++
                } catch (e: MegaException) {
                    if (e.code == -15) expired++ else failed++
                } catch (e: Exception) {
                    failed++
                }
            }
            if (ok + expired + failed > 0) Diag.log("активность: других аккаунтов обновлено $ok, сессия истекла $expired, ошибок $failed")
        }.also { it.isDaemon = true }.start()
    }

    // ---------- Список файлов ----------

    /** Загружает дерево файлов. Результат принимается, только если аккаунт не успели сменить за время запроса. */
    fun refresh(acc: Active) {
        val list = acc.api.fetchNodes(acc.session)
        synchronized(this) {
            if (active !== acc) throw CancellationException("Аккаунт сменён")
            all = list.associateBy { it.handle }
            sizeMemo.clear()
            kids = list.groupBy { it.parent }
        }
    }

    /** Содержимое папки без сортировки; в корне дополнительно показывается корзина. Порядок задаёт экран. */
    private val sizeMemo = HashMap<String, Long>()

    /** Вес папки: сумма размеров файлов внутри (текущие версии, без прежних). */
    @Synchronized
    fun folderSize(n: Node): Long {
        if (!n.isFolder) return n.size
        sizeMemo[n.handle]?.let { return it }
        var sum = 0L
        val stack = ArrayDeque<Node>()
        stack.add(n)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 200_000) {
            val cur = stack.removeLast()
            for (c in kids[cur.handle] ?: emptyList()) {
                if (c.type == 0) sum += c.size else stack.add(c)
            }
        }
        sizeMemo[n.handle] = sum
        return sum
    }

    fun children(n: Node): List<Node> {
        val list = kids[n.handle] ?: emptyList()
        return if (n.type == 2) list + listOfNotNull(trash) else list
    }

    /** Прежние версии файла, от новых к старым. Версии лежат цепочкой: каждая старая версия подчинена более новой. */
    fun versionsOf(n: Node): List<Node> {
        val out = ArrayList<Node>()
        var cur = n
        var guard = 0
        while (guard++ < 500) {
            val next = (kids[cur.handle] ?: emptyList()).filter { it.type == 0 }.maxByOrNull { it.ts } ?: break
            out.add(next)
            cur = next
        }
        return out
    }

    fun isInTrash(n: Node): Boolean {
        val map = all
        var cur: Node? = n
        var guard = 0
        while (cur != null && guard++ < 1000) {
            if (cur.type == 4) return true
            cur = map[cur.parent]
        }
        return false
    }
}

/** Необязательная блокировка приложения PIN-кодом, графическим ключом или отпечатком (экран блокировки устройства). */
object AppLock {
    private const val REQ = 4242
    private var started = 0
    private var leftAt = 0L
    private var pending = false
    private var unlocked = false

    fun enabled(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("lock", false)

    fun setEnabled(ctx: Context, v: Boolean) {
        ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("lock", v).apply()
        if (v) unlocked = true
    }

    fun deviceSecure(ctx: Context): Boolean = ctx.getSystemService(KeyguardManager::class.java).isDeviceSecure

    fun onStart(a: Activity) {
        if (started == 0 && System.currentTimeMillis() - leftAt > 30_000) unlocked = false
        started++
        if (pending) return
        if (enabled(a) && !unlocked && deviceSecure(a)) {
            val km = a.getSystemService(KeyguardManager::class.java)
            @Suppress("DEPRECATION")
            val intent = km.createConfirmDeviceCredentialIntent("MEGA Lite", "Подтвердите, что это вы")
            if (intent != null) {
                pending = true
                a.window.decorView.visibility = View.INVISIBLE
                @Suppress("DEPRECATION")
                a.startActivityForResult(intent, REQ)
                return
            }
        }
        a.window.decorView.visibility = View.VISIBLE
    }

    fun onStop() {
        started--
        if (started <= 0) {
            started = 0
            leftAt = System.currentTimeMillis()
        }
    }

    fun handleResult(a: Activity, req: Int, res: Int): Boolean {
        if (req != REQ) return false
        pending = false
        if (res == Activity.RESULT_OK) {
            unlocked = true
            a.window.decorView.visibility = View.VISIBLE
        } else {
            a.finishAffinity()
        }
        return true
    }
}
