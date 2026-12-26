package com.agentik8.megalite

import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Доказательство работы, которое MEGA требует при ответе 402.
 * Нужно подобрать 4-байтовое число n так, чтобы первые 4 байта SHA-256 от
 * [n][токен 48 байт × 262144] (как число, big-endian) не превышали порога.
 */
object Hashcash {
    private const val TOKEN_BYTES = 48
    private const val REPEAT = 262144
    private const val TIMEOUT_MS = 5 * 60 * 1000L

    fun threshold(easiness: Int): Long = (((easiness and 63) shl 1) + 1).toLong() shl ((easiness shr 6) * 7 + 3)

    fun solve(token: String, easiness: Int): String {
        val tok = Crypto.unb64(token)
        if (tok.size != TOKEN_BYTES) throw IOException("Некорректная проверка MEGA")
        val limit = threshold(easiness)
        val workers = minOf(8, maxOf(1, Runtime.getRuntime().availableProcessors()))
        val stop = AtomicBoolean(false)
        val found = AtomicReference<String?>(null)
        val deadline = System.currentTimeMillis() + TIMEOUT_MS

        // Один общий буфер только для чтения (12 МБ) на все потоки; у каждого потока свой первый блок с числом n.
        val area = ByteArray(4 + TOKEN_BYTES * REPEAT)
        for (i in 0 until REPEAT) System.arraycopy(tok, 0, area, 4 + i * TOKEN_BYTES, TOKEN_BYTES)

        val threads = (0 until workers).map { w ->
            thread(start = true) {
                try {
                    val head = area.copyOfRange(0, 64)
                    val md = MessageDigest.getInstance("SHA-256")
                    var n = w.toLong()
                    while (!stop.get() && n <= 0xFFFFFFFFL) {
                        head[0] = (n shr 24).toByte()
                        head[1] = (n shr 16).toByte()
                        head[2] = (n shr 8).toByte()
                        head[3] = n.toByte()
                        md.update(head)
                        md.update(area, 64, area.size - 64)
                        val h = md.digest()
                        val first = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
                            ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
                        if (first <= limit) {
                            found.compareAndSet(null, Crypto.b64(head.copyOfRange(0, 4)))
                            stop.set(true)
                            break
                        }
                        if (System.currentTimeMillis() > deadline) stop.set(true)
                        n += workers
                    }
                } catch (e: Throwable) {
                    stop.set(true)
                }
            }
        }
        threads.forEach { it.join() }
        return found.get() ?: throw IOException("Не удалось пройти проверку MEGA, попробуйте ещё раз")
    }
}
