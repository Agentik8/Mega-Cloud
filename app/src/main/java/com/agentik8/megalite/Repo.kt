package com.agentik8.megalite

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.view.View
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Сессия хранится только в зашифрованном виде; ключ лежит в аппаратном Android Keystore и не покидает устройство. */
object SecureStore {
    private const val ALIAS = "megalite_session_key"
    private const val PREFS = "secure"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore")
        ks.load(null)
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun save(ctx: Context, data: ByteArray) {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val blob = c.iv + c.doFinal(data)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("s", Crypto.b64(blob)).apply()
    }

    fun load(ctx: Context): ByteArray? {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("s", null) ?: return null
        return try {
            val blob = Crypto.unb64(s)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, blob.copyOfRange(0, 12)))
            c.doFinal(blob.copyOfRange(12, blob.size))
        } catch (e: Exception) {
            null
        }
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/** Состояние приложения в памяти: сессия и дерево файлов. */
object Repo {
    val api = MegaApi()
    /** Случайный токен процесса: подтверждает, что экран предпросмотра открыт самим приложением. */
    val intentToken: String = Crypto.b64(Crypto.random(16))
    var session: Session? = null
        private set
    private var all: Map<String, Node> = emptyMap()
    private var kids: Map<String, List<Node>> = emptyMap()

    val root: Node? get() = all.values.firstOrNull { it.type == 2 }
    val trash: Node? get() = all.values.firstOrNull { it.type == 4 }

    fun node(handle: String): Node? = all[handle]

    fun setSession(ctx: Context, s: Session) {
        session = s
        api.resume(s)
        val j = JSONObject()
            .put("sid", s.sid).put("mk", Crypto.b64(s.masterKey))
            .put("uh", s.userHandle).put("email", s.email)
        SecureStore.save(ctx, j.toString().toByteArray())
    }

    fun restore(ctx: Context): Boolean {
        if (session != null) return true
        val data = SecureStore.load(ctx) ?: return false
        return try {
            val j = JSONObject(String(data))
            val s = Session(j.getString("sid"), Crypto.unb64(j.getString("mk")), j.getString("uh"), j.getString("email"))
            session = s
            api.resume(s)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun logout(ctx: Context) {
        session = null
        api.sid = null
        all = emptyMap()
        kids = emptyMap()
        SecureStore.clear(ctx)
        ctx.cacheDir.deleteRecursively()
    }

    fun refresh() {
        val s = session ?: throw IllegalStateException("Нет сессии")
        val list = api.fetchNodes(s)
        all = list.associateBy { it.handle }
        kids = list.groupBy { it.parent }
    }

    /** Содержимое папки; в корне дополнительно показывается корзина. */
    fun children(n: Node): List<Node> {
        val list = (kids[n.handle] ?: emptyList()).sortedWith(compareBy<Node>({ !it.isFolder }, { it.name.lowercase() }))
        return if (n.type == 2) list + listOfNotNull(trash) else list
    }

    fun isInTrash(n: Node): Boolean {
        var cur: Node? = n
        var guard = 0
        while (cur != null && guard++ < 1000) {
            if (cur.type == 4) return true
            cur = all[cur.parent]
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
