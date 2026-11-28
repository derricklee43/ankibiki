package com.derricklee.ankidict

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import com.derricklee.ankidict.databinding.ActivityVideoClipLibraryBinding

/**
 * Dedicated full-grid gallery of saved Stremio video clips (`すべての動画クリップ`),
 * mirroring [PhotoLibraryActivity] with `未読` / `日本語` / `中国語` facet filters.
 * Opened from the recent-clips "すべて表示" button in [StremioConsoleActivity].
 */
class VideoClipLibraryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityVideoClipLibraryBinding
    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: VideoClipThumbnailAdapter
    private val ioExecutor = AppIo.io

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityVideoClipLibraryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        miningRepository = MiningRepository(this)
        adapter = VideoClipThumbnailAdapter { clip ->
            startActivity(
                SentenceDetailActivity.newIntent(
                    context = this,
                    photoId = -1L,
                    sentence = clip.sentence,
                    languageTag = clip.languageTag,
                    mediaId = clip.mediaId,
                ),
            )
        }

        binding.clipsGrid.layoutManager = GridLayoutManager(this, 3)
        binding.clipsGrid.adapter = adapter
        binding.backButton.setOnClickListener { finish() }

        binding.filterUnseenChip.setOnCheckedChangeListener { _, _ -> loadClips() }
        binding.filterJapaneseChip.setOnCheckedChangeListener { _, _ -> loadClips() }
        binding.filterChineseChip.setOnCheckedChangeListener { _, _ -> loadClips() }
    }

    override fun onResume() {
        super.onResume()
        loadClips()
        UndoUi.maybeShow(binding.root, miningRepository) { loadClips() }
    }

    override fun onDestroy() {
        miningRepository.close()
        super.onDestroy()
    }

    private fun loadClips() {
        val unseen = binding.filterUnseenChip.isChecked
        val tags = buildSet {
            if (binding.filterJapaneseChip.isChecked) add(LanguageTag.JAPANESE)
            if (binding.filterChineseChip.isChecked) add(LanguageTag.CHINESE)
        }
        val appCtx = applicationContext
        ioExecutor.execute {
            val clips = miningRepository.getSavedVideoClipsFiltered(unseen, tags)
                .filter { it.hasValidFiles(appCtx) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                adapter.submitList(clips)
                binding.emptyClipsText.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }
}
