package com.derricklee.ankidict

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ItemVideoClipThumbnailBinding
import kotlin.math.max

/**
 * Reusable thumbnail grid adapter for permanently saved video clips (`saved_video_clips`),
 * shared by the Mining tab Stremio preview, the Stremio Console recent clips strip, and
 * [VideoClipLibraryActivity].
 */
class VideoClipThumbnailAdapter(
    private val onClipClick: (SavedVideoClip) -> Unit,
) : RecyclerView.Adapter<VideoClipThumbnailAdapter.ViewHolder>() {

    private var items: List<SavedVideoClip> = emptyList()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun submitList(newItems: List<SavedVideoClip>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemVideoClipThumbnailBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class ViewHolder(
        private val binding: ItemVideoClipThumbnailBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundKey: String = ""

        fun bind(clip: SavedVideoClip) {
            val cacheKey = "${clip.id}:${clip.savedAt}"
            boundKey = cacheKey
            binding.root.setOnClickListener { onClipClick(clip) }

            val cached = videoThumbCache.get(cacheKey)
            if (cached != null) {
                binding.thumbnailImage.setImageBitmap(cached)
                return
            }

            binding.thumbnailImage.setImageDrawable(null)
            val appContext = binding.root.context.applicationContext
            thumbnailExecutor.execute {
                val bmp = decodeClipThumbnail(clip.imageFile(appContext).absolutePath)
                if (bmp != null) {
                    videoThumbCache.put(cacheKey, bmp)
                }
                mainHandler.post {
                    if (boundKey == cacheKey) {
                        binding.thumbnailImage.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    companion object {
        private const val CLIP_THUMB_EDGE_PX = 512

        private val thumbnailExecutor = AppIo.thumbnails
        private val videoThumbCache = object : LruCache<String, Bitmap>(60) {}

        private fun decodeClipThumbnail(path: String): Bitmap? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
            var sampleSize = 1
            while (max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize) > CLIP_THUMB_EDGE_PX * 2) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }
}
