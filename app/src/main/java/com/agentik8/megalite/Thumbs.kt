package com.agentik8.megalite

import android.graphics.Bitmap
import android.util.LruCache

/**
 * Миниатюры живут только в памяти процесса (на диск не пишутся) и переживают переключение аккаунтов.
 * Ключ состоит из id аккаунта и handle файла, поэтому у разных аккаунтов они не пересекаются.
 * Миниатюры аккаунта стираются при его удалении с устройства.
 */
object ThumbCache {
    val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    /** Файлы, для которых миниатюру получить не удалось. Очищается при обновлении списка. */
    val failed = HashSet<String>()

    fun key(accId: String, handle: String) = "$accId:$handle"

    fun purge(accId: String) {
        val prefix = "$accId:"
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
        failed.removeAll { it.startsWith(prefix) }
    }
}
