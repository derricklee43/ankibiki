package com.derricklee.ankidict

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityStremioEpisodeTranscriptBinding
import com.derricklee.ankidict.databinding.ItemEpisodeTranscriptRowBinding

/**
 * Chronological transcript view for a mined Stremio episode (Phase 1,
 * docs/episode-transcript-view-design.md; rulings D1a/D2a/D3b/D5a).
 *
 * Lists every cue from `stremio_cues` in timestamp order with search + filter chips
 * (`すべて` / `未読あり` / `保存済み`). Tapping a line opens [SentenceDetailActivity]
 * anchored to that exact `cueId`.
 */
class StremioEpisodeTranscriptActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStremioEpisodeTranscriptBinding
    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: TranscriptAdapter
    private lateinit var audioPlayer: EpisodeAudioPlayer

    private var videoId: String = ""
    private var baseId: String = ""
    private var requestedDocId: Long = -1L
    private var showName: String = ""
    private var episodeTitle: String = ""
    private var season: Int? = null
    private var episodeNumber: Int? = null
    private var anchorCueId: Long = -1L
    private var hasScrolledToAnchor: Boolean = false

    private var bundle: EpisodeTranscriptBundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStremioEpisodeTranscriptBinding.inflate(layoutInflater)
        setContentView(binding.root)

        videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        baseId = intent.getStringExtra(EXTRA_BASE_ID).orEmpty()
        requestedDocId = intent.getLongExtra(EXTRA_DOC_ID, -1L)
        showName = intent.getStringExtra(EXTRA_SHOW_NAME).orEmpty()
        episodeTitle = intent.getStringExtra(EXTRA_EPISODE_TITLE).orEmpty()
        season = if (intent.hasExtra(EXTRA_SEASON)) intent.getIntExtra(EXTRA_SEASON, -1).takeIf { it >= 0 } else null
        episodeNumber = if (intent.hasExtra(EXTRA_EPISODE_NUMBER)) intent.getIntExtra(EXTRA_EPISODE_NUMBER, -1).takeIf { it >= 0 } else null
        anchorCueId = intent.getLongExtra(EXTRA_ANCHOR_CUE_ID, -1L)

        binding.episodeTitleText.text = EpisodeTranscript.formatEpisodeTitle(
            season = season,
            episode = episodeNumber,
            episodeTitle = episodeTitle,
            fallbackVideoId = videoId,
        )
        binding.episodeSubtitleText.text = showName

        miningRepository = MiningRepository(this)
        audioPlayer = EpisodeAudioPlayer(
            onStateChanged = { playingId ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) adapter.setPlayingCueId(playingId)
                }
            },
            onError = { err ->
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            getString(R.string.video_slice_failed, err.message ?: "?"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
        adapter = TranscriptAdapter(
            onLineClick = { line ->
                val current = bundle ?: return@TranscriptAdapter
                startActivity(
                    SentenceDetailActivity.newIntent(
                        context = this,
                        photoId = -1L,
                        sentence = line.text,
                        languageTag = current.languageTag,
                        mediaId = current.mediaId,
                        cueId = line.cueId,
                    ),
                )
            },
            onPlayClick = { line ->
                val path = line.audioFilePath ?: return@TranscriptAdapter
                audioPlayer.toggle(line.cueId, path)
            },
        )
        binding.transcriptRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.transcriptRecyclerView.adapter = adapter
        binding.backButton.setOnClickListener { finish() }

        binding.transcriptFilterChipGroup.setOnCheckedStateChangeListener { _, _ -> renderLines() }
        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = renderLines()
        })
    }

    override fun onResume() {
        super.onResume()
        loadTranscript()
        UndoUi.maybeShow(binding.root, miningRepository) { loadTranscript() }
    }

    override fun onStop() {
        audioPlayer.stop()
        super.onStop()
    }

    override fun onDestroy() {
        audioPlayer.stop(notify = false)
        miningRepository.close()
        super.onDestroy()
    }

    private fun currentFilter(): EpisodeTranscriptFilter =
        when (binding.transcriptFilterChipGroup.checkedChipId) {
            R.id.filterUnseenChip -> EpisodeTranscriptFilter.HAS_UNSEEN
            R.id.filterMinedChip -> EpisodeTranscriptFilter.MINED
            R.id.filterCachedChip -> EpisodeTranscriptFilter.CACHED_CLIPS
            R.id.filterSavedChip -> EpisodeTranscriptFilter.SAVED_CLIPS
            else -> EpisodeTranscriptFilter.ALL
        }

    private fun loadTranscript() {
        val appCtx = applicationContext
        AppIo.io.execute {
            val loaded = miningRepository.loadEpisodeTranscript(
                videoId = videoId,
                baseId = baseId,
                requestedDocId = requestedDocId,
                context = appCtx,
            )
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                bundle = loaded
                renderLines()
            }
        }
    }

    private fun renderLines() {
        val current = bundle
        if (current == null) {
            adapter.submitList(emptyList(), LanguageTag.JAPANESE)
            binding.emptyTranscriptText.visibility = View.VISIBLE
            binding.episodeSubtitleText.text = showName
            return
        }
        val query = binding.searchEditText.text?.toString().orEmpty()
        val filter = currentFilter()
        val filtered = EpisodeTranscript.filterLines(current.lines, filter, query)
        adapter.submitList(filtered, current.languageTag, anchorCueId)
        binding.emptyTranscriptText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        if (!hasScrolledToAnchor && anchorCueId > 0L) {
            val anchorPos = filtered.indexOfFirst { it.cueId == anchorCueId }
            if (anchorPos >= 0) {
                hasScrolledToAnchor = true
                binding.transcriptRecyclerView.post {
                    val lm = binding.transcriptRecyclerView.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(anchorPos, (binding.transcriptRecyclerView.height / 3).coerceAtLeast(120))
                }
            }
        }

        val total = current.lines.size
        val countPart = if (filtered.size == total) {
            getString(R.string.episode_transcript_line_count, total)
        } else {
            getString(R.string.episode_transcript_filtered_count, filtered.size, total)
        }
        binding.episodeSubtitleText.text =
            if (showName.isNotBlank()) "$showName · $countPart" else countPart
    }

    private class TranscriptAdapter(
        private val onLineClick: (EpisodeTranscriptLine) -> Unit,
        private val onPlayClick: (EpisodeTranscriptLine) -> Unit,
    ) : RecyclerView.Adapter<TranscriptAdapter.ViewHolder>() {

        private var items: List<EpisodeTranscriptLine> = emptyList()
        private var languageTag: LanguageTag = LanguageTag.JAPANESE
        private var highlightCueId: Long = -1L
        private var playingCueId: Long? = null

        fun submitList(newItems: List<EpisodeTranscriptLine>, lang: LanguageTag, anchorCueId: Long = -1L) {
            items = newItems
            languageTag = lang
            highlightCueId = anchorCueId
            notifyDataSetChanged()
        }

        fun setPlayingCueId(cueId: Long?) {
            if (playingCueId == cueId) return
            playingCueId = cueId
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemEpisodeTranscriptRowBinding.inflate(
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
            private val binding: ItemEpisodeTranscriptRowBinding,
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(line: EpisodeTranscriptLine) {
                val ctx = binding.root.context
                binding.timestampText.text = EpisodeTranscript.formatTimestamp(line.startMs)
                binding.sentenceText.text = line.text
                TextLocales.apply(binding.sentenceText, languageTag)
                if (highlightCueId > 0L && line.cueId == highlightCueId) {
                    val tv = TypedValue()
                    val bgColor = if (ctx.theme.resolveAttribute(
                            com.google.android.material.R.attr.colorSecondaryContainer, tv, true,
                        )
                    ) {
                        tv.data
                    } else {
                        Color.argb(40, 25, 118, 210)
                    }
                    binding.root.setBackgroundColor(bgColor)
                } else {
                    val tv = TypedValue()
                    if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                        binding.root.setBackgroundResource(tv.resourceId)
                    } else {
                        binding.root.background = null
                    }
                }
                binding.root.setOnClickListener { onLineClick(line) }
                if (line.audioFilePath != null) {
                    binding.playAudioButton.visibility = View.VISIBLE
                    binding.playAudioButton.text = if (playingCueId == line.cueId) "■" else "▶"
                    binding.playAudioButton.setOnClickListener { onPlayClick(line) }
                } else {
                    binding.playAudioButton.visibility = View.GONE
                    binding.playAudioButton.setOnClickListener(null)
                }
            }
        }
    }

    companion object {
        private const val EXTRA_VIDEO_ID = "extra_video_id"
        private const val EXTRA_BASE_ID = "extra_base_id"
        private const val EXTRA_DOC_ID = "extra_doc_id"
        private const val EXTRA_SHOW_NAME = "extra_show_name"
        private const val EXTRA_EPISODE_TITLE = "extra_episode_title"
        private const val EXTRA_SEASON = "extra_season"
        private const val EXTRA_EPISODE_NUMBER = "extra_episode_number"
        private const val EXTRA_ANCHOR_CUE_ID = "extra_anchor_cue_id"

        fun newIntent(
            context: Context,
            videoId: String,
            baseId: String,
            docId: Long,
            showName: String,
            episodeTitle: String,
            season: Int? = null,
            episodeNumber: Int? = null,
            anchorCueId: Long = -1L,
        ): Intent = Intent(context, StremioEpisodeTranscriptActivity::class.java).apply {
            putExtra(EXTRA_VIDEO_ID, videoId)
            putExtra(EXTRA_BASE_ID, baseId)
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_SHOW_NAME, showName)
            putExtra(EXTRA_EPISODE_TITLE, episodeTitle)
            if (season != null) putExtra(EXTRA_SEASON, season)
            if (episodeNumber != null) putExtra(EXTRA_EPISODE_NUMBER, episodeNumber)
            if (anchorCueId > 0L) putExtra(EXTRA_ANCHOR_CUE_ID, anchorCueId)
        }
    }
}
