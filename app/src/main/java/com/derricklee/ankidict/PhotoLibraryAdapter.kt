package com.derricklee.ankidict

import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ItemPhotoThumbnailBinding

/** Photo grid adapter for すべての写真 ([PhotoLibraryActivity]). */
class PhotoLibraryAdapter(
    private val onPhotoClick: (ScrapedPhoto) -> Unit,
) : RecyclerView.Adapter<PhotoLibraryAdapter.PhotoViewHolder>() {

    private var items: List<ScrapedPhoto> = emptyList()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun submitList(newItems: List<ScrapedPhoto>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PhotoViewHolder {
        val binding = ItemPhotoThumbnailBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return PhotoViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PhotoViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class PhotoViewHolder(
        private val binding: ItemPhotoThumbnailBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private var boundMediaId: Long = -1L

        fun bind(photo: ScrapedPhoto) {
            boundMediaId = photo.mediaStoreId
            binding.root.setOnClickListener { onPhotoClick(photo) }
            binding.goldChip.visibility = if (photo.isGold) View.VISIBLE else View.GONE
            val flagColor = PhotoFlagPalette.resolveColor(photo.flagColor)
            binding.flagDot.visibility = if (flagColor != null) View.VISIBLE else View.GONE
            if (flagColor != null) {
                binding.flagDot.backgroundTintList = android.content.res.ColorStateList.valueOf(flagColor)
            }

            val cached = PhotoThumbnailCache.getMemoryCached(photo.mediaStoreId)
            if (cached != null) {
                binding.thumbnailImage.setImageBitmap(cached)
                return
            }

            binding.thumbnailImage.setImageDrawable(null)
            val appContext = binding.root.context.applicationContext
            thumbnailExecutor.execute {
                val bmp = PhotoThumbnailCache.loadOrGenerateThumbnail(
                    appContext,
                    photo.mediaStoreId,
                    photo.contentUri,
                )
                mainHandler.post {
                    if (boundMediaId == photo.mediaStoreId) {
                        binding.thumbnailImage.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    companion object {
        private val thumbnailExecutor = AppIo.thumbnails
    }
}
