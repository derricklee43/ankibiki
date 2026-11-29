package com.derricklee.ankidict

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.FragmentMiningDashboardBinding

private const val PREVIEW_ROW_LIMIT = 3

/**
 * Root fragment for the 採掘 (Mining dashboard) tab.
 */
class MiningDashboardFragment : Fragment(), MiningQueueObserver {

    private var _binding: FragmentMiningDashboardBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var recentPhotosAdapter: PhotoThumbnailAdapter
    private lateinit var recentVideoClipsAdapter: VideoClipThumbnailAdapter
    private lateinit var recentWordsAdapter: ExtractedOccurrenceAdapter
    private lateinit var recentGrammarAdapter: ExtractedOccurrenceAdapter
    private var currentRecentPhotos: List<ScrapedPhoto> = emptyList()

    private val miningExecutor = AppIo.io
    private val scanExecutor = AppIo.pipeline

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && isAdded) {
            runPhotoScan()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        miningRepository = MiningRepository(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentMiningDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        recentPhotosAdapter = PhotoThumbnailAdapter(horizontalStrip = false) { photo ->
            val allIds = currentRecentPhotos.map { it.mediaStoreId }.toLongArray()
            (activity as? AppNavigator)?.push(
                PhotoDetailFragment.newInstance(
                    mediaStoreId = photo.mediaStoreId,
                    contentUri = photo.contentUri,
                    dateAdded = photo.dateAdded,
                    photoIds = allIds,
                ),
            )
        }
        binding.recentPhotosRecyclerView.layoutManager = GridLayoutManager(ctx, PREVIEW_ROW_LIMIT)
        binding.recentPhotosRecyclerView.adapter = recentPhotosAdapter

        recentVideoClipsAdapter = VideoClipThumbnailAdapter { clip ->
            (activity as? AppNavigator)?.push(
                SentenceDetailFragment.newInstance(
                    photoId = -1L,
                    sentence = clip.sentence,
                    languageTag = clip.languageTag,
                    mediaId = clip.mediaId,
                ),
            )
        }
        binding.recentVideoClipsRecyclerView.layoutManager = GridLayoutManager(ctx, PREVIEW_ROW_LIMIT)
        binding.recentVideoClipsRecyclerView.adapter = recentVideoClipsAdapter

        val openStremioConsole = View.OnClickListener {
            (activity as? AppNavigator)?.push(StremioConsoleFragment())
        }
        binding.stremioConsoleCard.setOnClickListener(openStremioConsole)
        binding.openStremioConsoleButton.setOnClickListener(openStremioConsole)

        recentWordsAdapter = ExtractedOccurrenceAdapter { row ->
            openFullListAndDetail(row)
        }
        binding.recentWordsRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.recentWordsRecyclerView.adapter = recentWordsAdapter

        recentGrammarAdapter = ExtractedOccurrenceAdapter { row ->
            openFullListAndDetail(row)
        }
        binding.recentGrammarRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.recentGrammarRecyclerView.adapter = recentGrammarAdapter

        binding.scanButton.setOnClickListener { runPhotoScan() }
        binding.seeAllPhotosButton.setOnClickListener {
            (activity as? AppNavigator)?.push(PhotoLibraryFragment())
        }
        binding.seeAllWordsButton.setOnClickListener {
            (activity as? AppNavigator)?.push(ExtractedListFragment.newInstance(ItemType.WORD))
        }
        binding.seeAllGrammarButton.setOnClickListener {
            (activity as? AppNavigator)?.push(ExtractedListFragment.newInstance(ItemType.GRAMMAR))
        }
        binding.claimsQueueButton.setOnClickListener {
            (activity as? AppNavigator)?.push(ClaimsQueueFragment())
        }

        updateScanButton(MiningJobQueue.snapshot())
    }

    override fun onResume() {
        super.onResume()
        updateScanButton(MiningJobQueue.snapshot())
        refreshMiningDashboard()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { refreshMiningDashboard() }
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

    override fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot, jobJustFinished: Boolean) {
        updateScanButton(snapshot)
        if (jobJustFinished) {
            refreshMiningDashboard()
        }
    }

    private fun updateScanButton(snapshot: MiningQueueSnapshot) {
        val b = _binding ?: return
        val photoPending = snapshot.isPhotoScanPending()
        b.scanButton.isEnabled = !photoPending
        b.scanButton.setText(
            if (photoPending) R.string.scan_in_progress else R.string.btn_scan_photos,
        )
    }

    private fun runPhotoScan() {
        val ctx = context ?: return
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            mediaPermissionLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
            return
        }
        // Keep scanExecutor referenced as the serial pipeline alias.
        val enqueued = MiningJobQueue.enqueuePhotoScan(ctx)
        if (enqueued) {
            Toast.makeText(ctx, R.string.mining_queue_photo_scan_enqueued, Toast.LENGTH_SHORT).show()
        }
    }

    private fun openFullListAndDetail(row: ExtractedOccurrenceRow) {
        val nav = activity as? AppNavigator ?: return
        nav.push(ExtractedListFragment.newInstance(itemType = row.itemType, languageTag = row.languageTag))
        val detailFragment = if (row.sentence.isNotBlank()) {
            val anchorPhotoId = if (row.mediaKind == "photo") row.photoId else -1L
            SentenceDetailFragment.newInstance(
                photoId = anchorPhotoId,
                sentence = row.sentence,
                languageTag = row.languageTag,
                mediaId = row.mediaId,
                focusExpression = row.expression,
                focusItemType = row.itemType,
                focusOccurrenceId = row.occurrenceId,
            )
        } else {
            WordGrammarDetailFragment.newInstance(
                occurrenceId = row.occurrenceId,
                languageTag = row.languageTag,
                itemType = row.itemType,
                expression = row.expression,
            )
        }
        nav.push(detailFragment)
    }

    fun refreshMiningDashboard() {
        val appCtx = context?.applicationContext ?: return
        miningExecutor.execute {
            val recentPhotos = miningRepository.getRecentPhotos(limit = PREVIEW_ROW_LIMIT)
            val recentVideoClips = miningRepository.getSavedVideoClipsFiltered()
                .filter { it.hasValidFiles(appCtx) }
                .take(PREVIEW_ROW_LIMIT)
            val recentWords = miningRepository.getActiveOccurrences(
                OccurrenceQuery(
                    languageTag = LanguageTag.JAPANESE,
                    itemType = ItemType.WORD,
                    sortOrder = OccurrenceSortOrder.NEWEST_FIRST,
                    limit = PREVIEW_ROW_LIMIT,
                ),
            )
            val recentGrammar = miningRepository.getActiveOccurrences(
                OccurrenceQuery(
                    languageTag = LanguageTag.JAPANESE,
                    itemType = ItemType.GRAMMAR,
                    sortOrder = OccurrenceSortOrder.NEWEST_FIRST,
                    limit = PREVIEW_ROW_LIMIT,
                ),
            )
            val pendingClaims = miningRepository.countPendingNameplateClaims()

            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                currentRecentPhotos = recentPhotos
                recentPhotosAdapter.submitList(recentPhotos)
                b.emptyRecentPhotosText.visibility =
                    if (recentPhotos.isEmpty()) View.VISIBLE else View.GONE

                recentVideoClipsAdapter.submitList(recentVideoClips)
                b.emptyRecentVideoClipsText.visibility =
                    if (recentVideoClips.isEmpty()) View.VISIBLE else View.GONE

                recentWordsAdapter.submitList(recentWords)
                b.emptyRecentWordsText.visibility =
                    if (recentWords.isEmpty()) View.VISIBLE else View.GONE

                recentGrammarAdapter.submitList(recentGrammar)
                b.emptyRecentGrammarText.visibility =
                    if (recentGrammar.isEmpty()) View.VISIBLE else View.GONE

                b.claimsQueueCard.visibility = if (pendingClaims > 0) View.VISIBLE else View.GONE
                if (pendingClaims > 0) {
                    b.claimsQueueCountText.text =
                        getString(R.string.claims_queue_pending_count, pendingClaims)
                }
            }
        }
    }
}
