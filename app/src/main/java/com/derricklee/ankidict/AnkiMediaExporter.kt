package com.derricklee.ankidict

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.ichi2.anki.api.AddContentApi
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Stages screenshots (gallery photos or video frames) and sentence audio clips for import into
 * AnkiDroid's `collection.media` via [FileProvider] + [AddContentApi.addMediaFromUri].
 *
 * Important AnkiDroid API contract (verified against `AddContentApi.formatMediaName`):
 * - The 3rd argument to `addMediaFromUri(uri, preferredName, mimeType)` must be the literal
 *   category `"image"` or `"audio"` (NOT a standard MIME type like `"image/jpeg"`).
 * - `addMediaFromUri` already returns the formatted Anki field tag (`<img src="..." />` or
 *   `[sound:...]`), so callers must embed the returned string directly without double-wrapping.
 */
object AnkiMediaExporter {

    const val MEDIA_KIND_IMAGE = "image"
    const val MEDIA_KIND_AUDIO = "audio"
    const val STAGING_DIR_NAME = "anki_export"
    const val MAX_SCREENSHOT_LONG_EDGE_PX = 1280
    const val WEBP_QUALITY = 80

    /** Pure, JVM-testable aspect-ratio-preserving downscale target (never upscales). */
    fun computeScaledDimensions(
        width: Int,
        height: Int,
        maxLongEdge: Int = MAX_SCREENSHOT_LONG_EDGE_PX,
    ): Pair<Int, Int> {
        if (width <= 0 || height <= 0 || maxLongEdge <= 0) return 0 to 0
        val longEdge = max(width, height)
        if (longEdge <= maxLongEdge) return width to height
        val scale = maxLongEdge.toDouble() / longEdge.toDouble()
        val newW = (width * scale).roundToInt().coerceAtLeast(1)
        val newH = (height * scale).roundToInt().coerceAtLeast(1)
        return newW to newH
    }

    /** Pure, JVM-testable `BitmapFactory.Options.inSampleSize` power-of-2 calculation. */
    fun computeInSampleSize(
        width: Int,
        height: Int,
        maxLongEdge: Int = MAX_SCREENSHOT_LONG_EDGE_PX,
    ): Int {
        if (width <= 0 || height <= 0 || maxLongEdge <= 0) return 1
        var sample = 1
        val longEdge = max(width, height)
        while (longEdge / (sample * 2) >= maxLongEdge) {
            sample *= 2
        }
        return sample
    }

    /**
     * Pure, JVM-testable filesystem-safe base name (without extension) for `collection.media`.
     */
    fun preferredBaseName(prefix: String, expression: String, sentence: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$expression\u001F$sentence".toByteArray(Charsets.UTF_8))
        val hex = digest.take(6).joinToString("") { "%02x".format(it) }
        return "${prefix}_$hex"
    }

    fun stagingDir(context: Context): File =
        File(context.applicationContext.cacheDir, STAGING_DIR_NAME).apply { mkdirs() }

    /**
     * Reads a gallery/screenshot `content://` URI, applies EXIF rotation, downscales to at most
     * [maxLongEdge] on the long edge, and encodes to WebP inside `cacheDir/anki_export/`.
     */
    fun stagePhotoAsWebp(
        context: Context,
        contentUriString: String,
        baseName: String,
        maxLongEdge: Int = MAX_SCREENSHOT_LONG_EDGE_PX,
    ): File? = runCatching {
        val appCtx = context.applicationContext
        val uri = Uri.parse(contentUriString)
        val resolver = appCtx.contentResolver

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, maxLongEdge)
        }
        val decoded = resolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, decodeOpts)
        } ?: return null

        val orientation = runCatching {
            resolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

        val oriented = applyExifOrientation(decoded, orientation)
        if (oriented !== decoded) decoded.recycle()

        val (targetW, targetH) = computeScaledDimensions(oriented.width, oriented.height, maxLongEdge)
        val finalBmp = if (targetW != oriented.width || targetH != oriented.height) {
            Bitmap.createScaledBitmap(oriented, targetW, targetH, true).also {
                if (it !== oriented) oriented.recycle()
            }
        } else {
            oriented
        }

        val outFile = File(stagingDir(appCtx), "$baseName.webp")
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        try {
            FileOutputStream(outFile).use { fos ->
                check(finalBmp.compress(format, WEBP_QUALITY, fos)) { "WebP compression failed" }
            }
        } finally {
            finalBmp.recycle()
        }
        outFile.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()

    /**
     * Grants AnkiDroid temporary read permission on [file] via [FileProvider] and imports it into
     * AnkiDroid's `collection.media`. Returns the ready-to-embed Anki tag (`<img src="..." />` or
     * `[sound:...]`), or `null` if import failed.
     */
    fun importFileToAnki(
        context: Context,
        ankiRepository: AnkiRepository,
        file: File,
        preferredName: String,
        mediaKind: String,
    ): String? {
        if (!file.isFile || file.length() <= 0L) return null
        val appCtx = context.applicationContext
        val ankiPkg = AddContentApi.getAnkiDroidPackageName(appCtx) ?: return null
        val authority = "${appCtx.packageName}.fileprovider"
        val contentUri = runCatching {
            FileProvider.getUriForFile(appCtx, authority, file)
        }.getOrNull() ?: return null

        appCtx.grantUriPermission(ankiPkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            ankiRepository.addMediaFile(contentUri.toString(), preferredName, mediaKind)
        } finally {
            runCatching {
                appCtx.revokeUriPermission(ankiPkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    /** Removes staged WebP exports older than 1 hour so `cacheDir/anki_export/` stays small. */
    fun pruneStagingDir(context: Context, maxAgeMs: Long = 60L * 60L * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        stagingDir(context).listFiles()?.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) f.delete()
        }
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.preScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.preScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.preScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.preScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return runCatching {
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }.getOrDefault(bitmap)
    }
}
