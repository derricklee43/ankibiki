package com.derricklee.ankidict

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivitySentenceContextBinding
import com.derricklee.ankidict.databinding.ItemSentenceContextRowBinding
import com.google.android.material.button.MaterialButton

/**
 * Phase 2 surrounding-lines context view (docs/episode-transcript-view-design.md, D4a):
 * displays a focused chronological window (±5 lines, expandable earlier/later) around an
 * anchor sentence from a mined episode, with duplicate-occurrence switching and a deep-link
 * into the full [StremioEpisodeTranscriptActivity].
 */
class SentenceContextActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySentenceContextBinding
    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: ContextAdapter
    private lateinit var audioPlayer: EpisodeAudioPlayer

    private var mediaId: Long = -1L
    private var docId: Long = -1L
    private var videoId: String = ""
    private var baseId: String = ""
    private var sentence: String = ""
    private var initialCueId: Long = -1L
    private var languageTag: LanguageTag = LanguageTag.JAPANESE
    private var provenanceLabel: String = ""

    private var bundle: EpisodeTranscriptBundle? = null
    private var provenance: SentenceProvenance? = null
    private var anchorIndex: Int = -1
    private var beforeCount: Int = INITIAL_WINDOW_RADIUS
    private var afterCount: Int = INITIAL_WINDOW_RADIUS
    private var currentSlice: ContextWindowSlice? = null
    private var hasInitialScroll: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySentenceContextBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, -1L)
        docId = intent.getLongExtra(EXTRA_DOC_ID, -1L)
        videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        baseId = intent.getStringExtra(EXTRA_BASE_ID).orEmpty()
        sentence = intent.getStringExtra(EXTRA_SENTENCE).orEmpty()
        initialCueId = intent.getLongExtra(EXTRA_CUE_ID, -1L)
        languageTag = intent.getStringExtra(EXTRA_LANGUAGE_TAG)
            ?.let { runCatching { LanguageTag.valueOf(it) }.getOrNull() }
            ?: LanguageTag.JAPANESE
        provenanceLabel = intent.getStringExtra(EXTRA_PROVENANCE_LABEL).orEmpty()

        binding.contextSubtitleText.text = provenanceLabel
        binding.contextSubtitleText.visibility =
            if (provenanceLabel.isNotBlank()) View.VISIBLE else View.GONE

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
        adapter = ContextAdapter(
            onLoadBefore = { expandBefore() },
            onLoadAfter = { expandAfter() },
            onNeighborClick = { line ->
                val current = bundle ?: return@ContextAdapter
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
                val path = line.audioFilePath ?: return@ContextAdapter
                audioPlayer.toggle(line.cueId, path)
            },
        )
        binding.contextRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.contextRecyclerView.adapter = adapter

        binding.backButton.setOnClickListener { finish() }
        binding.openFullEpisodeButton.setOnClickListener { openFullEpisodeTranscript() }
        binding.prevMatchButton.setOnClickListener { stepDuplicateMatch(-1) }
        binding.nextMatchButton.setOnClickListener { stepDuplicateMatch(+1) }
    }

    override fun onResume() {
        super.onResume()
        loadContext()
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

    private fun loadContext() {
        val appCtx = applicationContext
        AppIo.io.execute {
            val loaded = miningRepository.loadEpisodeTranscript(
                videoId = videoId,
                baseId = baseId,
                requestedDocId = docId,
                context = appCtx,
            )
            val effectiveMediaId = loaded?.mediaId ?: mediaId
            val prov = runCatching { miningRepository.getSentenceProvenance(effectiveMediaId) }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                bundle = loaded
                provenance = prov
                if (provenanceLabel.isBlank() && prov != null) {
                    val label = VideoSourceLabel.display(prov.seriesName, prov.episodeLabel, prov.episodeTitle)
                    if (!label.isNullOrBlank()) {
                        provenanceLabel = label
                        binding.contextSubtitleText.text = label
                        binding.contextSubtitleText.visibility = View.VISIBLE
                    }
                }
                if (loaded == null || loaded.lines.isEmpty()) {
                    binding.emptyContextText.visibility = View.VISIBLE
                    binding.openFullEpisodeButton.isEnabled = false
                    return@runOnUiThread
                }
                val isFirstLoad = anchorIndex !in loaded.lines.indices
                if (isFirstLoad) {
                    anchorIndex = EpisodeTranscript.resolveAnchorIndex(loaded.lines, initialCueId, sentence)
                }
                if (anchorIndex < 0) {
                    binding.emptyContextText.visibility = View.VISIBLE
                    return@runOnUiThread
                }
                binding.emptyContextText.visibility = View.GONE
                renderWindow(scrollToAnchor = isFirstLoad)
            }
        }
    }

    private fun renderWindow(scrollToAnchor: Boolean) {
        val current = bundle ?: return
        val slice = EpisodeTranscript.sliceContextWindow(
            lines = current.lines,
            anchorIndex = anchorIndex,
            beforeCount = beforeCount,
            afterCount = afterCount,
            sentence = sentence,
        ) ?: return
        currentSlice = slice
        adapter.submit(slice, current.languageTag)
        renderDuplicateMatchBar(slice)

        if (scrollToAnchor || !hasInitialScroll) {
            hasInitialScroll = true
            val anchorAdapterPos = slice.anchorIndexInWindow + if (slice.hasMoreBefore) 1 else 0
            binding.contextRecyclerView.post {
                val lm = binding.contextRecyclerView.layoutManager as? LinearLayoutManager ?: return@post
                lm.scrollToPositionWithOffset(
                    anchorAdapterPos,
                    (binding.contextRecyclerView.height / 3).coerceAtLeast(120),
                )
            }
        }
    }

    private fun renderDuplicateMatchBar(slice: ContextWindowSlice) {
        val matches = slice.matchingCueIndices
        if (matches.size <= 1) {
            binding.duplicateMatchBar.visibility = View.GONE
            return
        }
        binding.duplicateMatchBar.visibility = View.VISIBLE
        val anchorLine = slice.lines[slice.anchorIndexInWindow]
        binding.duplicateMatchText.text = getString(
            R.string.sentence_context_match_indicator,
            slice.activeMatchOrdinal + 1,
            matches.size,
            EpisodeTranscript.formatTimestamp(anchorLine.startMs),
        )
        binding.prevMatchButton.isEnabled = slice.activeMatchOrdinal > 0
        binding.nextMatchButton.isEnabled = slice.activeMatchOrdinal < matches.size - 1
    }

    private fun stepDuplicateMatch(delta: Int) {
        val slice = currentSlice ?: return
        val matches = slice.matchingCueIndices
        if (matches.size <= 1) return
        val nextOrd = (slice.activeMatchOrdinal + delta).coerceIn(0, matches.lastIndex)
        if (nextOrd == slice.activeMatchOrdinal) return
        anchorIndex = matches[nextOrd]
        beforeCount = INITIAL_WINDOW_RADIUS
        afterCount = INITIAL_WINDOW_RADIUS
        renderWindow(scrollToAnchor = true)
    }

    private fun expandBefore() {
        val prevSlice = currentSlice ?: return
        val lm = binding.contextRecyclerView.layoutManager as? LinearLayoutManager
        val firstVisiblePos = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val firstVisibleTop = lm?.findViewByPosition(firstVisiblePos)?.top ?: 0

        beforeCount += WINDOW_STEP
        val current = bundle ?: return
        val nextSlice = EpisodeTranscript.sliceContextWindow(
            lines = current.lines,
            anchorIndex = anchorIndex,
            beforeCount = beforeCount,
            afterCount = afterCount,
            sentence = sentence,
        ) ?: return
        currentSlice = nextSlice
        adapter.submit(nextSlice, current.languageTag)
        renderDuplicateMatchBar(nextSlice)

        // Keep the user's current line anchored in place as earlier lines are prepended above it.
        if (lm != null && firstVisiblePos != RecyclerView.NO_POSITION) {
            val prependedLines = prevSlice.windowStartIndex - nextSlice.windowStartIndex
            val headerDelta = (if (nextSlice.hasMoreBefore) 1 else 0) - (if (prevSlice.hasMoreBefore) 1 else 0)
            val targetPos = (firstVisiblePos + prependedLines + headerDelta).coerceAtLeast(0)
            lm.scrollToPositionWithOffset(targetPos, firstVisibleTop)
        }
    }

    private fun expandAfter() {
        afterCount += WINDOW_STEP
        renderWindow(scrollToAnchor = false)
    }

    private fun openFullEpisodeTranscript() {
        val current = bundle ?: return
        val anchorCueId = currentSlice?.let { it.lines[it.anchorIndexInWindow].cueId } ?: initialCueId
        val epRef = AddonResources.regexEpisodeRef(videoId)
        val showName = provenance?.seriesName.orEmpty()
        val epTitle = provenance?.episodeTitle.orEmpty()
        startActivity(
            StremioEpisodeTranscriptActivity.newIntent(
                context = this,
                videoId = videoId,
                baseId = baseId,
                docId = current.docId,
                showName = showName,
                episodeTitle = epTitle,
                season = epRef?.season,
                episodeNumber = epRef?.episode,
                anchorCueId = anchorCueId,
            ),
        )
    }

    private class ContextAdapter(
        private val onLoadBefore: () -> Unit,
        private val onLoadAfter: () -> Unit,
        private val onNeighborClick: (EpisodeTranscriptLine) -> Unit,
        private val onPlayClick: (EpisodeTranscriptLine) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var slice: ContextWindowSlice? = null
        private var languageTag: LanguageTag = LanguageTag.JAPANESE
        private var playingCueId: Long? = null

        fun submit(newSlice: ContextWindowSlice, lang: LanguageTag) {
            slice = newSlice
            languageTag = lang
            notifyDataSetChanged()
        }

        fun setPlayingCueId(cueId: Long?) {
            if (playingCueId == cueId) return
            playingCueId = cueId
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int {
            val s = slice ?: return 0
            return s.lines.size + (if (s.hasMoreBefore) 1 else 0) + (if (s.hasMoreAfter) 1 else 0)
        }

        override fun getItemViewType(position: Int): Int {
            val s = slice ?: return TYPE_LINE
            if (s.hasMoreBefore && position == 0) return TYPE_LOAD_BEFORE
            val lineOffset = if (s.hasMoreBefore) 1 else 0
            if (s.hasMoreAfter && position == lineOffset + s.lines.size) return TYPE_LOAD_AFTER
            return TYPE_LINE
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                TYPE_LOAD_BEFORE, TYPE_LOAD_AFTER -> {
                    val container = FrameLayout(ctx).apply {
                        layoutParams = RecyclerView.LayoutParams(
                            RecyclerView.LayoutParams.MATCH_PARENT,
                            RecyclerView.LayoutParams.WRAP_CONTENT,
                        )
                    }
                    val btn = MaterialButton(
                        ctx, null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            FrameLayout.LayoutParams.WRAP_CONTENT,
                            Gravity.CENTER_HORIZONTAL,
                        ).apply {
                            val vPad = (6 * ctx.resources.displayMetrics.density).toInt()
                            setMargins(0, vPad, 0, vPad)
                        }
                    }
                    container.addView(btn)
                    ExpandVH(container, btn)
                }
                else -> LineVH(
                    ItemSentenceContextRowBinding.inflate(LayoutInflater.from(ctx), parent, false),
                )
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val s = slice ?: return
            when (holder) {
                is ExpandVH -> {
                    if (getItemViewType(position) == TYPE_LOAD_BEFORE) {
                        holder.button.setText(R.string.sentence_context_load_before)
                        holder.button.setOnClickListener { onLoadBefore() }
                    } else {
                        holder.button.setText(R.string.sentence_context_load_after)
                        holder.button.setOnClickListener { onLoadAfter() }
                    }
                }
                is LineVH -> {
                    val lineIdx = position - if (s.hasMoreBefore) 1 else 0
                    val line = s.lines[lineIdx]
                    val isAnchor = lineIdx == s.anchorIndexInWindow
                    holder.bind(line, isAnchor, playingCueId == line.cueId, languageTag, onNeighborClick, onPlayClick)
                }
            }
        }

        private class ExpandVH(root: View, val button: MaterialButton) : RecyclerView.ViewHolder(root)

        private class LineVH(
            private val binding: ItemSentenceContextRowBinding,
        ) : RecyclerView.ViewHolder(binding.root) {

            fun bind(
                line: EpisodeTranscriptLine,
                isAnchor: Boolean,
                isPlaying: Boolean,
                languageTag: LanguageTag,
                onNeighborClick: (EpisodeTranscriptLine) -> Unit,
                onPlayClick: (EpisodeTranscriptLine) -> Unit,
            ) {
                val ctx = binding.root.context
                binding.timestampText.text = EpisodeTranscript.formatTimestamp(line.startMs)
                binding.sentenceText.text = line.text
                TextLocales.apply(binding.sentenceText, languageTag)
                binding.sentenceText.setTypeface(null, if (isAnchor) Typeface.BOLD else Typeface.NORMAL)
                binding.anchorAccentBar.visibility = if (isAnchor) View.VISIBLE else View.INVISIBLE

                if (isAnchor) {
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
                    binding.root.setOnClickListener(null)
                    binding.root.isClickable = false
                } else {
                    val tv = TypedValue()
                    if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                        binding.root.setBackgroundResource(tv.resourceId)
                    } else {
                        binding.root.background = null
                    }
                    binding.root.isClickable = true
                    binding.root.setOnClickListener { onNeighborClick(line) }
                }

                if (line.audioFilePath != null) {
                    binding.playAudioButton.visibility = View.VISIBLE
                    binding.playAudioButton.text = if (isPlaying) "■" else "▶"
                    binding.playAudioButton.setOnClickListener { onPlayClick(line) }
                } else {
                    binding.playAudioButton.visibility = View.GONE
                    binding.playAudioButton.setOnClickListener(null)
                }
            }
        }

        companion object {
            private const val TYPE_LOAD_BEFORE = 0
            private const val TYPE_LINE = 1
            private const val TYPE_LOAD_AFTER = 2
        }
    }

    companion object {
        private const val INITIAL_WINDOW_RADIUS = 5
        private const val WINDOW_STEP = 5

        private const val EXTRA_MEDIA_ID = "extra_media_id"
        private const val EXTRA_DOC_ID = "extra_doc_id"
        private const val EXTRA_VIDEO_ID = "extra_video_id"
        private const val EXTRA_BASE_ID = "extra_base_id"
        private const val EXTRA_SENTENCE = "extra_sentence"
        private const val EXTRA_LANGUAGE_TAG = "extra_language_tag"
        private const val EXTRA_CUE_ID = "extra_cue_id"
        private const val EXTRA_PROVENANCE_LABEL = "extra_provenance_label"

        fun newIntent(
            context: Context,
            mediaId: Long,
            docId: Long,
            videoId: String,
            baseId: String,
            sentence: String,
            languageTag: LanguageTag,
            cueId: Long = -1L,
            provenanceLabel: String = "",
        ): Intent = Intent(context, SentenceContextActivity::class.java).apply {
            putExtra(EXTRA_MEDIA_ID, mediaId)
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_VIDEO_ID, videoId)
            putExtra(EXTRA_BASE_ID, baseId)
            putExtra(EXTRA_SENTENCE, sentence)
            putExtra(EXTRA_LANGUAGE_TAG, languageTag.name)
            putExtra(EXTRA_CUE_ID, cueId)
            putExtra(EXTRA_PROVENANCE_LABEL, provenanceLabel)
        }
    }
}
