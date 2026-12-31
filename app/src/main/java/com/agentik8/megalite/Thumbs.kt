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

/** Создаёт миниатюру (JPEG до 200x200) для фото и видео перед отправкой на сервер; для прочих файлов возвращает null. */
object Thumbnailer {
    private const val SIDE = 200

    fun make(file: java.io.File, name: String): ByteArray? {
        val kind = kindOf(name)
        return try {
            val src: Bitmap? = when (kind) {
                Kind.IMAGE -> decodeImage(file)
                Kind.VIDEO -> decodeVideo(file)
                else -> null
            }
            src?.let { squareJpeg(it) }
        } catch (e: OutOfMemoryError) {
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun decodeImage(f: java.io.File): Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        var sample = 1
        while (minOf(o.outWidth, o.outHeight) / (sample * 2) >= SIDE) sample *= 2
        val bmp = android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val deg = try {
            when (android.media.ExifInterface(f.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                6 -> 90f
                3 -> 180f
                8 -> 270f
                else -> 0f
            }
        } catch (e: Exception) {
            0f
        }
        if (deg == 0f) return bmp
        val m = android.graphics.Matrix().apply { postRotate(deg) }
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    }

    private fun decodeVideo(f: java.io.File): Bitmap? {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            return r.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: r.getFrameAtTime(0)
        } finally {
            runCatching { r.release() }
        }
    }

    /** Обрезает по центру до квадрата и сжимает. */
    private fun squareJpeg(b: Bitmap): ByteArray {
        val side = minOf(b.width, b.height)
        val sq = Bitmap.createBitmap(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        val scaled = if (side > SIDE) Bitmap.createScaledBitmap(sq, SIDE, SIDE, true) else sq
        val out = java.io.ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }
}
