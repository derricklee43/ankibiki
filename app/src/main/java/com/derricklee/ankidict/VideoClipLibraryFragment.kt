package com.derricklee.ankidict

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import com.derricklee.ankidict.databinding.ActivityVideoClipLibraryBinding

/**
 * Full-grid gallery of saved Stremio video clips hosted inside a [TabHostFragment] back stack.
 */
class VideoClipLibraryFragment : Fragment() {

    private var _binding: ActivityVideoClipLibraryBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: VideoClipThumbnailAdapter
    private val ioExecutor = AppIo.io

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        miningRepository = MiningRepository(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityVideoClipLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = VideoClipThumbnailAdapter { clip ->
            navigator?.push(
                SentenceDetailFragment.newInstance(
                    photoId = -1L,
                    sentence = clip.sentence,
                    languageTag = clip.languageTag,
                    mediaId = clip.mediaId,
                ),
            )
        }

        binding.clipsGrid.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.clipsGrid.adapter = adapter
        binding.backButton.setOnClickListener { navigator?.pop() }

        binding.filterUnseenChip.setOnCheckedChangeListener { _, _ -> loadClips() }
        binding.filterJapaneseChip.setOnCheckedChangeListener { _, _ -> loadClips() }
        binding.filterChineseChip.setOnCheckedChangeListener { _, _ -> loadClips() }
    }

    override fun onResume() {
        super.onResume()
        loadClips()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { loadClips() }
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun loadClips() {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val unseen = b.filterUnseenChip.isChecked
        val tags = buildSet {
            if (b.filterJapaneseChip.isChecked) add(LanguageTag.JAPANESE)
            if (b.filterChineseChip.isChecked) add(LanguageTag.CHINESE)
        }
        ioExecutor.execute {
            val clips = miningRepository.getSavedVideoClipsFiltered(unseen, tags)
                .filter { it.hasValidFiles(appCtx) }
            activity?.runOnUiThread {
                val cur = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                adapter.submitList(clips)
                cur.emptyClipsText.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }
}
