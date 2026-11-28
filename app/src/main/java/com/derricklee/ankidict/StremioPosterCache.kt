package com.derricklee.ankidict

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.math.max

/**
 * Pure filename mapping for permanently saved Stremio show posters (`filesDir/stremio_posters/`).
 */
internal object StremioPosterStorage {
    const val DIR_NAME = "stremio_posters"

    fun dir(context: Context): File = File(context.applicationContext.filesDir, DIR_NAME)

    /** Safe, deterministic filename per `baseId` (handles arbitrary addon IDs cleanly). */
    fun fileNameFor(baseId: String): String {
        val safe = baseId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (safe.isNotEmpty() && safe.length <= 48 && safe == baseId) {
            "poster_$safe.webp"
        } else {
            val hex = MessageDigest.getInstance("SHA-256")
                .digest(baseId.toByteArray(Charsets.UTF_8))
                .take(8)
                .joinToString("") { "%02x".format(it) }
            "poster_$hex.webp"
        }
    }

    fun fileFor(dir: File, baseId: String): File = File(dir, fileNameFor(baseId))
}

/**
 * Local persistent poster store + in-memory LRU cache for Stremio library tiles.
 * Downloads each show's poster once, compresses it to a crisp portrait WebP under
 * `filesDir/stremio_posters/`, and serves offline on all future opens.
 */
object StremioPosterCache {

    private const val MAX_POSTER_EDGE_PX = 420
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private val memoryCache = object : LruCache<String, Bitmap>(80) {}

    fun getMemoryCached(baseId: String): Bitmap? = memoryCache.get(baseId)

    /**
     * Loads the show's saved poster from disk, or downloads and saves it if missing and
     * [posterUrl] is non-blank. Safe to call from `AppIo.thumbnails`.
     */
    fun loadOrDownload(context: Context, baseId: String, posterUrl: String?): Bitmap? {
        memoryCache.get(baseId)?.let { return it }
        val dir = StremioPosterStorage.dir(context)
        val file = StremioPosterStorage.fileFor(dir, baseId)

        if (file.isFile && file.length() > 0L) {
            decodeSampled(file.absolutePath)?.let { bmp ->
                memoryCache.put(baseId, bmp)
                return bmp
            }
        }

        val url = posterUrl?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return null

        val bytes = downloadBytes(url) ?: return null
        val bmp = decodeSampledBytes(bytes) ?: return null

        runCatching {
            dir.mkdirs()
            val tmp = File(dir, "${file.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.WEBP_LOSSY, 85, out)
            }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
        memoryCache.put(baseId, bmp)
        return bmp
    }

    private fun downloadBytes(urlString: String): ByteArray? = runCatching {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", "AnkiBiki")
        }
        try {
            if (conn.responseCode !in 200..299) return@runCatching null
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun decodeSampled(path: String): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight)
        BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun decodeSampledBytes(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
        val sample = computeSampleSize(bounds.outWidth, bounds.outHeight)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    private fun computeSampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (max(width / sample, height / sample) > MAX_POSTER_EDGE_PX * 2) {
            sample *= 2
        }
        return sample
    }
}
