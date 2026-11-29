package com.derricklee.ankidict

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityStremioEpisodeTranscriptBinding
import com.derricklee.ankidict.databinding.ItemEpisodeTranscriptRowBinding

/**
 * Chronological episode transcript Fragment hosted inside a [TabHostFragment] back stack.
 */
class StremioEpisodeTranscriptFragment : Fragment() {

    private var _binding: ActivityStremioEpisodeTranscriptBinding? = null
    private val binding get() = _binding!!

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

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = arguments
        videoId = args?.getString(ARG_VIDEO_ID).orEmpty()
        baseId = args?.getString(ARG_BASE_ID).orEmpty()
        requestedDocId = args?.getLong(ARG_DOC_ID, -1L) ?: -1L
        showName = args?.getString(ARG_SHOW_NAME).orEmpty()
        episodeTitle = args?.getString(ARG_EPISODE_TITLE).orEmpty()
        season = if (args?.containsKey(ARG_SEASON) == true) args.getInt(ARG_SEASON, -1).takeIf { it >= 0 } else null
        episodeNumber = if (args?.containsKey(ARG_EPISODE_NUMBER) == true) args.getInt(ARG_EPISODE_NUMBER, -1).takeIf { it >= 0 } else null
        anchorCueId = args?.getLong(ARG_ANCHOR_CUE_ID, -1L) ?: -1L

        miningRepository = MiningRepository(requireContext())
        audioPlayer = EpisodeAudioPlayer(
            onStateChanged = { playingId ->
                activity?.runOnUiThread {
                    if (isAdded && _binding != null) adapter.setPlayingCueId(playingId)
                }
            },
            onError = { err ->
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (isAdded && _binding != null) {
                        Toast.makeText(
                            ctx,
                            getString(R.string.video_slice_failed, err.message ?: "?"),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            },
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityStremioEpisodeTranscriptBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.episodeTitleText.text = EpisodeTranscript.formatEpisodeTitle(
            season = season,
            episode = episodeNumber,
            episodeTitle = episodeTitle,
            fallbackVideoId = videoId,
        )
        binding.episodeSubtitleText.text = showName

        adapter = TranscriptAdapter(
            onLineClick = { line ->
                val current = bundle ?: return@TranscriptAdapter
                navigator?.push(
                    SentenceDetailFragment.newInstance(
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
        binding.transcriptRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.transcriptRecyclerView.adapter = adapter
        binding.backButton.setOnClickListener { navigator?.pop() }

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
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { loadTranscript() }
        }
    }

    override fun onPause() {
        if (::audioPlayer.isInitialized) audioPlayer.stop()
        super.onPause()
    }

    override fun onStop() {
        if (::audioPlayer.isInitialized) audioPlayer.stop()
        super.onStop()
    }

    override fun onDestroyView() {
        if (::audioPlayer.isInitialized) audioPlayer.stop(notify = false)
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::audioPlayer.isInitialized) audioPlayer.stop(notify = false)
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun currentFilter(): EpisodeTranscriptFilter =
        when (_binding?.transcriptFilterChipGroup?.checkedChipId) {
            R.id.filterUnseenChip -> EpisodeTranscriptFilter.HAS_UNSEEN
            R.id.filterMinedChip -> EpisodeTranscriptFilter.MINED
            R.id.filterCachedChip -> EpisodeTranscriptFilter.CACHED_CLIPS
            R.id.filterSavedChip -> EpisodeTranscriptFilter.SAVED_CLIPS
            else -> EpisodeTranscriptFilter.ALL
        }

    private fun loadTranscript() {
        val appCtx = context?.applicationContext ?: return
        AppIo.io.execute {
            val loaded = miningRepository.loadEpisodeTranscript(
                videoId = videoId,
                baseId = baseId,
                requestedDocId = requestedDocId,
                context = appCtx,
            )
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                bundle = loaded
                renderLines()
            }
        }
    }

    private fun renderLines() {
        val b = _binding ?: return
        val current = bundle
        if (current == null) {
            adapter.submitList(emptyList(), LanguageTag.JAPANESE)
            b.emptyTranscriptText.visibility = View.VISIBLE
            b.episodeSubtitleText.text = showName
            return
        }
        val query = b.searchEditText.text?.toString().orEmpty()
        val filter = currentFilter()
        val filtered = EpisodeTranscript.filterLines(current.lines, filter, query)
        adapter.submitList(filtered, current.languageTag, anchorCueId)
        b.emptyTranscriptText.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE

        if (!hasScrolledToAnchor && anchorCueId > 0L) {
            val anchorPos = filtered.indexOfFirst { it.cueId == anchorCueId }
            if (anchorPos >= 0) {
                hasScrolledToAnchor = true
                b.transcriptRecyclerView.post {
                    val cur = _binding ?: return@post
                    val lm = cur.transcriptRecyclerView.layoutManager as? LinearLayoutManager
                    lm?.scrollToPositionWithOffset(
                        anchorPos,
                        (cur.transcriptRecyclerView.height / 3).coerceAtLeast(120),
                    )
                }
            }
        }

        val total = current.lines.size
        val countPart = if (filtered.size == total) {
            getString(R.string.episode_transcript_line_count, total)
        } else {
            getString(R.string.episode_transcript_filtered_count, filtered.size, total)
        }
        b.episodeSubtitleText.text =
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
        private const val ARG_VIDEO_ID = "arg_video_id"
        private const val ARG_BASE_ID = "arg_base_id"
        private const val ARG_DOC_ID = "arg_doc_id"
        private const val ARG_SHOW_NAME = "arg_show_name"
        private const val ARG_EPISODE_TITLE = "arg_episode_title"
        private const val ARG_SEASON = "arg_season"
        private const val ARG_EPISODE_NUMBER = "arg_episode_number"
        private const val ARG_ANCHOR_CUE_ID = "arg_anchor_cue_id"

        fun newInstance(
            videoId: String,
            baseId: String,
            docId: Long,
            showName: String,
            episodeTitle: String,
            season: Int? = null,
            episodeNumber: Int? = null,
            anchorCueId: Long = -1L,
        ): StremioEpisodeTranscriptFragment = StremioEpisodeTranscriptFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_VIDEO_ID, videoId)
                putString(ARG_BASE_ID, baseId)
                putLong(ARG_DOC_ID, docId)
                putString(ARG_SHOW_NAME, showName)
                putString(ARG_EPISODE_TITLE, episodeTitle)
                if (season != null) putInt(ARG_SEASON, season)
                if (episodeNumber != null) putInt(ARG_EPISODE_NUMBER, episodeNumber)
                if (anchorCueId > 0L) putLong(ARG_ANCHOR_CUE_ID, anchorCueId)
            }
        }
    }
}
