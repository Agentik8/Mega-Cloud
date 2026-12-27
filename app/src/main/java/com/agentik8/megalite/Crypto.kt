package com.agentik8.megalite

import org.json.JSONObject
import java.math.BigInteger
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Криптография протокола MEGA. Используются только стандартные примитивы платформы (AES, PBKDF2, RSA через BigInteger). */
object Crypto {
    val rng = SecureRandom()

    fun b64(b: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun unb64(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s.replace('+', '-').replace('/', '_').replace(",", "").trimEnd('='))

    fun random(n: Int): ByteArray = ByteArray(n).also { rng.nextBytes(it) }

    fun xor(a: ByteArray, b: ByteArray): ByteArray {
        val r = ByteArray(a.size)
        for (i in a.indices) r[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        return r
    }

    fun pad16(d: ByteArray): ByteArray {
        val rem = d.size % 16
        return if (rem == 0) d else d.copyOf(d.size + 16 - rem)
    }

    fun ecb(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(pad16(data))
    }

    fun cbcZeroIv(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray {
        val c = Cipher.getInstance("AES/CBC/NoPadding")
        c.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16))
        )
        return c.doFinal(pad16(data))
    }

    fun ctr(key: ByteArray, nonce: ByteArray, encrypt: Boolean): Cipher {
        val c = Cipher.getInstance("AES/CTR/NoPadding")
        c.init(
            if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"), IvParameterSpec(nonce + ByteArray(8))
        )
        return c
    }

    // ---------- Ключ из пароля ----------

    /** Старые аккаунты (v1). */
    fun prepareKeyV1(password: ByteArray): ByteArray {
        var pkey = intArrayOf(0x93, 0xC4, 0x67, 0xE3, 0x7D, 0xB0, 0xC7, 0xA4, 0xD1, 0xBE, 0x3F, 0x81, 0x01, 0x52, 0xCB, 0x56)
            .map { it.toByte() }.toByteArray()
        val chunks = maxOf(1, (password.size + 15) / 16)
        val ciphers = (0 until chunks).map { i ->
            val k = ByteArray(16)
            val from = i * 16
            val to = minOf(password.size, from + 16)
            if (to > from) System.arraycopy(password, from, k, 0, to - from)
            Cipher.getInstance("AES/ECB/NoPadding").also { it.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES")) }
        }
        repeat(65536) {
            for (c in ciphers) pkey = c.doFinal(pkey)
        }
        return pkey
    }

    fun stringHashV1(email: String, aesKey: ByteArray): String {
        val s = email.lowercase().toByteArray(Charsets.UTF_8)
        val h = ByteArray(16)
        for (i in s.indices) h[i % 16] = (h[i % 16].toInt() xor s[i].toInt()).toByte()
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"))
        var cur = h
        repeat(16384) { cur = c.doFinal(cur) }
        return b64(cur.copyOfRange(0, 4) + cur.copyOfRange(8, 12))
    }

    /**
     * Новые аккаунты (v2): PBKDF2-HMAC-SHA512, 100 000 итераций, пароль в UTF-8.
     * Реализовано через HMAC напрямую, чтобы результат не зависел от провайдера Android
     * (важно для паролей с кириллицей и другими не-ASCII символами).
     * Возвращает (ключ пароля, хэш пользователя).
     */
    fun deriveV2(password: String, saltB64: String): Pair<ByteArray, String> {
        val pw = password.toByteArray(Charsets.UTF_8)
        require(pw.isNotEmpty()) { "Пустой пароль" }
        val dk = pbkdf2Sha512(pw, unb64(saltB64), 100_000, 32)
        return dk.copyOfRange(0, 16) to b64(dk.copyOfRange(16, 32))
    }

    private fun pbkdf2Sha512(password: ByteArray, salt: ByteArray, iterations: Int, dkLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val out = ByteArray(dkLen)
        var generated = 0
        var block = 1
        while (generated < dkLen) {
            mac.update(salt)
            mac.update(byteArrayOf((block ushr 24).toByte(), (block ushr 16).toByte(), (block ushr 8).toByte(), block.toByte()))
            var u = mac.doFinal()
            val t = u.copyOf()
            for (i in 1 until iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
            }
            val n = minOf(t.size, dkLen - generated)
            System.arraycopy(t, 0, out, generated, n)
            generated += n
            block++
        }
        return out
    }

    // ---------- RSA для идентификатора сессии ----------

    private fun readMpi(buf: ByteArray, pos: Int): Pair<BigInteger, Int> {
        val bits = ((buf[pos].toInt() and 0xff) shl 8) or (buf[pos + 1].toInt() and 0xff)
        val len = (bits + 7) / 8
        return BigInteger(1, buf.copyOfRange(pos + 2, pos + 2 + len)) to (pos + 2 + len)
    }

    /** Расшифровывает csid приватным ключом аккаунта и возвращает идентификатор сессии. */
    fun decryptSessionId(csidB64: String, privkB64: String, masterKey: ByteArray): String {
        val priv = ecb(masterKey, unb64(privkB64), false)
        val (p, o1) = readMpi(priv, 0)
        val (q, o2) = readMpi(priv, o1)
        val (d, _) = readMpi(priv, o2)
        val c = readMpi(unb64(csidB64), 0).first
        val m = c.modPow(d, p.multiply(q))
        var bytes = m.toByteArray()
        if (bytes.size > 1 && bytes[0].toInt() == 0) bytes = bytes.copyOfRange(1, bytes.size)
        return b64(bytes.copyOf(minOf(43, bytes.size)))
    }

    // ---------- Атрибуты узлов ----------

    fun decryptAttr(attrB64: String, key16: ByteArray): JSONObject? = try {
        val d = cbcZeroIv(key16, unb64(attrB64), false)
        val s = String(d, Charsets.UTF_8).trimEnd('\u0000')
        if (s.startsWith("MEGA{")) JSONObject(s.substring(4)) else null
    } catch (e: Exception) {
        null
    }

    fun encryptAttr(name: String, key16: ByteArray): String = encryptAttrJson(JSONObject().put("n", name), key16)

    fun encryptAttrJson(attrs: JSONObject, key16: ByteArray): String {
        // AES-CBC работает блоками по 16 байт: добавляем нулевое дополнение
        val raw = ("MEGA" + attrs.toString()).toByteArray(Charsets.UTF_8)
        val padded = raw.copyOf((raw.size + 15) / 16 * 16)
        return b64(cbcZeroIv(key16, padded, true))
    }
}

/** Размер i-го блока файла в схеме MEGA: 128К, 256К ... 1М, затем по 1М. */
fun megaChunkSize(i: Int): Long = if (i < 7) 131072L * (i + 1) else 1048576L

/** Потоковый расчёт MAC файла (проверка целостности при скачивании и подпись при загрузке). */
class MacCalc(key: ByteArray, nonce: ByteArray) {
    private val c = Cipher.getInstance("AES/ECB/NoPadding").also { it.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES")) }
    private val iv = nonce + nonce
    private var fileMac = ByteArray(16)
    private var chunkMac = iv.copyOf()
    private var chunkIdx = 0
    private var chunkLeft = megaChunkSize(0)
    private val blk = ByteArray(16)
    private var blkLen = 0

    private fun block() {
        for (i in 0 until 16) chunkMac[i] = (chunkMac[i].toInt() xor blk[i].toInt()).toByte()
        chunkMac = c.doFinal(chunkMac)
    }

    private fun endChunk() {
        if (blkLen > 0) {
            for (i in blkLen until 16) blk[i] = 0
            block()
            blkLen = 0
        }
        for (i in 0 until 16) fileMac[i] = (fileMac[i].toInt() xor chunkMac[i].toInt()).toByte()
        fileMac = c.doFinal(fileMac)
        chunkMac = iv.copyOf()
        chunkIdx++
        chunkLeft = megaChunkSize(chunkIdx)
    }

    fun update(d: ByteArray, off: Int, len: Int) {
        var p = off
        var rem = len
        while (rem > 0) {
            val take = minOf(rem.toLong(), chunkLeft).toInt()
            for (i in 0 until take) {
                blk[blkLen++] = d[p + i]
                if (blkLen == 16) {
                    block()
                    blkLen = 0
                }
            }
            p += take
            rem -= take
            chunkLeft -= take
            if (chunkLeft == 0L) endChunk()
        }
    }

    /** 8 байт «мета-MAC», который хранится в ключе файла. */
    fun finish(): ByteArray {
        if (chunkLeft < megaChunkSize(chunkIdx)) endChunk()
        val a = fileMac
        return Crypto.xor(a.copyOfRange(0, 4), a.copyOfRange(4, 8)) + Crypto.xor(a.copyOfRange(8, 12), a.copyOfRange(12, 16))
    }
}
