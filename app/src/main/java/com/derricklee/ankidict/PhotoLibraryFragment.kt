package com.derricklee.ankidict

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import com.derricklee.ankidict.databinding.ActivityPhotoLibraryBinding

/**
 * Full photo library Fragment hosted inside a [TabHostFragment] back stack.
 */
class PhotoLibraryFragment : Fragment(), MiningQueueObserver {

    private var _binding: ActivityPhotoLibraryBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: PhotoLibraryAdapter
    private val ioExecutor = AppIo.io
    private var currentPhotos: List<ScrapedPhoto> = emptyList()

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!isAdded || _binding == null) return@registerForActivityResult
        if (granted) {
            loadPhotos()
        } else {
            binding.cameraRollSwitch.isChecked = false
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
        _binding = ActivityPhotoLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = PhotoLibraryAdapter { photo ->
            val allIds = currentPhotos.map { it.mediaStoreId }.toLongArray()
            navigator?.push(
                PhotoDetailFragment.newInstance(
                    mediaStoreId = photo.mediaStoreId,
                    contentUri = photo.contentUri,
                    dateAdded = photo.dateAdded,
                    photoIds = allIds,
                ),
            )
        }

        binding.photosGrid.layoutManager = GridLayoutManager(requireContext(), 3)
        binding.photosGrid.adapter = adapter
        binding.backButton.setOnClickListener { navigator?.pop() }

        binding.filterUnseenChip.setOnCheckedChangeListener { _, _ -> loadPhotos() }
        binding.filterGoldChip.setOnCheckedChangeListener { _, _ -> loadPhotos() }
        binding.filterFlagChip.setOnCheckedChangeListener { _, _ -> loadPhotos() }
        binding.filterJapaneseChip.setOnCheckedChangeListener { _, _ -> loadPhotos() }
        binding.filterChineseChip.setOnCheckedChangeListener { _, _ -> loadPhotos() }

        binding.cameraRollSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !hasReadMediaPermission()) {
                mediaPermissionLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
                return@setOnCheckedChangeListener
            }
            loadPhotos()
        }
    }

    override fun onResume() {
        super.onResume()
        loadPhotos()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { loadPhotos() }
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
        if (jobJustFinished && isResumed && _binding != null) {
            loadPhotos()
        }
    }

    private fun hasReadMediaPermission(): Boolean {
        val ctx = context ?: return false
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun loadPhotos() {
        val b = _binding ?: return
        val showFullCameraRoll = b.cameraRollSwitch.isChecked && hasReadMediaPermission()
        b.filterChipScroll.visibility = if (showFullCameraRoll) View.GONE else View.VISIBLE
        val unseen = b.filterUnseenChip.isChecked
        val gold = b.filterGoldChip.isChecked
        val flagged = b.filterFlagChip.isChecked
        val tags = buildSet {
            if (b.filterJapaneseChip.isChecked) add(LanguageTag.JAPANESE)
            if (b.filterChineseChip.isChecked) add(LanguageTag.CHINESE)
        }
        ioExecutor.execute {
            val photos = if (showFullCameraRoll) {
                miningRepository.getCameraRollPhotos()
            } else {
                miningRepository.getScrapedPhotosFiltered(unseen, gold, tags, flagged)
            }
            activity?.runOnUiThread {
                val cur = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                currentPhotos = photos
                adapter.submitList(photos)
                cur.emptyPhotosText.visibility = if (photos.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }
}
