package com.derricklee.ankidict

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.FragmentLookupBinding
import com.derricklee.ankidict.databinding.ItemSettingsActionBinding
import com.derricklee.ankidict.databinding.ItemSettingsToggleBinding
import com.derricklee.ankidict.databinding.PopupSettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private const val SEARCH_DEBOUNCE_MS = 250L
private const val READ_WRITE_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"

/**
 * Root fragment for the 引き (Anki / dictionary lookup) tab.
 */
class LookupFragment : Fragment() {

    private var _binding: FragmentLookupBinding? = null
    private val binding get() = _binding!!

    private lateinit var repository: AnkiRepository
    private lateinit var searchService: SearchService
    private lateinit var syncService: HanziWordSyncService
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: SearchResultAdapter

    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null
    private val searchExecutor = AppIo.io
    private val syncExecutor = AppIo.pipeline
    private val searchGeneration = AtomicInteger(0)
    private var pendingQuery: String? = null

    private val recoveryManager by lazy { RecoveryManager(requireContext(), miningRepository) }
    private var recoveryBusy = false

    private val ankiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!isAdded || _binding == null) return@registerForActivityResult
        if (granted) {
            hideStatus()
            scheduleSearch(binding.searchBox.text?.toString().orEmpty())
        } else {
            showStatus(getString(R.string.status_permission_denied))
        }
    }

    private val exportBundleLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let { startRecoveryExport(it) } }

    private val restoreBundleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { uriStr -> planRecoveryRestore(uriStr, queryDisplayName(uriStr)) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        repository = AnkiRepository(ctx)
        val dictionaryRepository = DictionaryRepository(ctx)
        val hskRepository = HskRepository(ctx)
        val shinjitaiRepository = ShinjitaiRepository(ctx)
        val idsRepository = IdsRepository(ctx)
        val heisigRadicalRepository = HeisigRadicalRepository(
            idsRepository = idsRepository,
            dictionaryRepository = dictionaryRepository,
            ankiRepository = repository,
        )
        searchService = SearchService(repository, dictionaryRepository, heisigRadicalRepository)
        syncService = HanziWordSyncService(
            repository, dictionaryRepository, idsRepository, hskRepository, shinjitaiRepository,
        )
        settingsRepository = SettingsRepository(ctx)
        miningRepository = MiningRepository(ctx)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentLookupBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        adapter = SearchResultAdapter(AudioRepository(requireContext())) { clickedChar ->
            setLookupQuery(clickedChar)
        }
        binding.resultsList.layoutManager = LinearLayoutManager(requireContext())
        binding.resultsList.adapter = adapter

        binding.searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                scheduleSearch(s?.toString().orEmpty())
            }
        })

        binding.settingsButton.setOnClickListener { showSettingsMenu() }
        binding.syncButton.setOnClickListener { runSync() }

        checkAccessAndMaybeSearch()

        pendingQuery?.let { q ->
            pendingQuery = null
            setLookupQuery(q)
        }
    }

    override fun onPause() {
        if (::adapter.isInitialized) adapter.stopAudio()
        super.onPause()
    }

    override fun onDestroyView() {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        pendingSearch = null
        if (::adapter.isInitialized) adapter.stopAudio()
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    fun setLookupQuery(query: String) {
        val b = _binding
        if (b == null) {
            pendingQuery = query
            return
        }
        b.searchBox.setText(query)
        b.searchBox.setSelection(query.length)
    }

    private fun scheduleSearch(query: String) {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        val runnable = Runnable { runSearch(query) }
        pendingSearch = runnable
        searchHandler.postDelayed(runnable, SEARCH_DEBOUNCE_MS)
    }

    private fun checkAccessAndMaybeSearch() {
        if (!repository.isAnkiDroidAvailable()) {
            showStatus(getString(R.string.status_ankidroid_missing))
            return
        }
        if (!hasReadWritePermission()) {
            showStatus(getString(R.string.status_permission_needed))
            ankiPermissionLauncher.launch(READ_WRITE_PERMISSION)
            return
        }
        hideStatus()
    }

    private fun hasReadWritePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return ContextCompat.checkSelfPermission(requireContext(), READ_WRITE_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun runSearch(query: String) {
        if (!isAdded || _binding == null) return
        if (!repository.isAnkiDroidAvailable() || !hasReadWritePermission()) return
        val generation = searchGeneration.incrementAndGet()
        if (query.isBlank()) {
            adapter.submitList(emptyList())
            return
        }
        val enabledSources = settingsRepository.enabledSources()
        searchExecutor.execute {
            val results = searchService.search(query, enabledSources)
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || searchGeneration.get() != generation) return@runOnUiThread
                adapter.submitList(results)
            }
        }
    }

    private fun runSync() {
        val ctx = context ?: return
        binding.syncButton.isEnabled = false
        Toast.makeText(ctx, R.string.sync_running, Toast.LENGTH_SHORT).show()

        syncExecutor.execute {
            val outcome = runCatching { syncService.sync() }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                b.syncButton.isEnabled = true
                outcome.fold(
                    onSuccess = { result ->
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.sync_result, result.hanziCreated, result.wordsUpdated, result.hanziUpdated),
                            Toast.LENGTH_LONG,
                        ).show()
                        scheduleSearch(b.searchBox.text?.toString().orEmpty())
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            requireContext(),
                            getString(R.string.sync_failed, error.message),
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                )
            }
        }
    }

    private fun showSettingsMenu() {
        val ctx = context ?: return
        val popupBinding = PopupSettingsBinding.inflate(layoutInflater)
        var recoveryPopup: PopupWindow? = null
        for (source in SearchSource.entries) {
            val rowBinding = ItemSettingsToggleBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
            rowBinding.toggleLabelText.text = source.label
            rowBinding.toggleSwitch.isChecked = settingsRepository.isEnabled(source)
            rowBinding.toggleSwitch.setOnCheckedChangeListener { _, isChecked ->
                settingsRepository.setEnabled(source, isChecked)
                _binding?.let { scheduleSearch(it.searchBox.text?.toString().orEmpty()) }
            }
        }

        val bubbleRow = ItemSettingsToggleBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        bubbleRow.toggleLabelText.text = getString(R.string.floating_bubble_toggle)

        val exportRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        exportRow.actionLabel.setText(R.string.recovery_export_label)
        exportRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            if (!recoveryBusy) {
                val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                exportBundleLauncher.launch("ankibiki-corpus-$ts.zip")
            }
        }
        val restoreRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        restoreRow.actionLabel.setText(R.string.recovery_restore_label)
        restoreRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            if (!recoveryBusy) {
                restoreBundleLauncher.launch(arrayOf("application/zip"))
            }
        }
        val dashboardRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        dashboardRow.actionLabel.setText(R.string.dashboard_open)
        dashboardRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            (activity as? AppNavigator)?.push(GoldDashboardFragment())
        }
        val historyRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        historyRow.actionLabel.setText(R.string.undo_history_title)
        historyRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            (activity as? AppNavigator)?.push(UndoHistoryFragment())
        }
        val captureRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        captureRow.root.isClickable = false
        captureRow.root.setOnClickListener(null)
        val health = A11yCaptureHealth
        val time = if (health.lastSuccessAt > 0) {
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(health.lastSuccessAt))
        } else {
            null
        }
        captureRow.actionLabel.text = buildString {
            when {
                health.triggerCount == 0 -> append(getString(R.string.capture_health_none))
                health.lastStatus == CaptureStatus.FRESH -> append(
                    getString(R.string.capture_health_ok, health.freshCount, health.triggerCount),
                )
                else -> append(
                    getString(R.string.capture_health_degraded, health.freshCount, health.triggerCount),
                )
            }
            if (time != null) append(" — ${getString(R.string.capture_health_last, time)}")
            health.ankiPackageVersion?.let { append(" · AnkiDroid $it") }
        }
        bubbleRow.toggleSwitch.isChecked =
            settingsRepository.isFloatingBubbleEnabled() && Settings.canDrawOverlays(ctx)
        bubbleRow.toggleSwitch.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isChecked && !Settings.canDrawOverlays(ctx)) {
                buttonView.isChecked = false
                Toast.makeText(ctx, R.string.overlay_permission_needed, Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${ctx.packageName}"),
                    ),
                )
                return@setOnCheckedChangeListener
            }
            settingsRepository.setFloatingBubbleEnabled(isChecked)
            FloatingBubbleService.startOrStop(ctx, isChecked)
            if (isChecked && !AnkiAccessibilityService.isServiceEnabled(ctx)) {
                Toast.makeText(ctx, R.string.accessibility_permission_needed, Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }

        recoveryPopup = PopupWindow(
            popupBinding.root, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true,
        ).apply { isOutsideTouchable = true }
        recoveryPopup?.showAsDropDown(binding.settingsButton)
    }

    private fun startRecoveryExport(dest: Uri) {
        if (recoveryBusy) return
        val ctx = context ?: return
        recoveryBusy = true
        Toast.makeText(ctx, R.string.recovery_export_progress, Toast.LENGTH_SHORT).show()
        syncExecutor.execute {
            val outcome = runCatching { recoveryManager.exportBundle(dest) }
            activity?.runOnUiThread {
                recoveryBusy = false
                if (!isAdded || _binding == null) return@runOnUiThread
                outcome.fold(
                    onSuccess = { s ->
                        showRecoveryDialog(
                            getString(R.string.recovery_export_title),
                            getString(
                                R.string.recovery_export_done, s.suggestedName,
                                s.rows["scraped_photos"], s.rows["extracted_items"],
                                s.rows["item_occurrences"], s.photosIncluded, s.photosMissing,
                            ),
                        )
                    },
                    onFailure = { e ->
                        showRecoveryDialog(getString(R.string.recovery_error_title), e.message.orEmpty())
                    },
                )
            }
        }
    }

    private fun planRecoveryRestore(src: Uri, name: String?) {
        if (recoveryBusy) return
        val ctx = context ?: return
        recoveryBusy = true
        Toast.makeText(ctx, R.string.recovery_restore_progress, Toast.LENGTH_SHORT).show()
        syncExecutor.execute {
            val outcome = runCatching { recoveryManager.validateBundle(src, name) }
            activity?.runOnUiThread {
                recoveryBusy = false
                if (!isAdded || _binding == null) {
                    recoveryManager.discardStaged()
                    return@runOnUiThread
                }
                outcome.fold(
                    onSuccess = { plan -> confirmRecoveryRestore(plan) },
                    onFailure = { e ->
                        recoveryManager.discardStaged()
                        showRecoveryDialog(getString(R.string.recovery_error_title), e.message.orEmpty())
                    },
                )
            }
        }
    }

    private fun confirmRecoveryRestore(plan: RecoveryManager.RestorePlan) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.recovery_restore_title)
            .setMessage(
                getString(
                    R.string.recovery_restore_confirm, plan.bundleName, plan.userVersion,
                    plan.rows["scraped_photos"], plan.rows["extracted_items"],
                    plan.rows["item_occurrences"], plan.photosAvailable,
                ),
            )
            .setNegativeButton(R.string.recovery_cancel) { _, _ -> recoveryManager.discardStaged() }
            .setPositiveButton(R.string.recovery_restore_go) { _, _ -> applyRecoveryRestore(plan) }
            .show()
    }

    private fun applyRecoveryRestore(plan: RecoveryManager.RestorePlan) {
        if (recoveryBusy) return
        val ctx = context ?: return
        recoveryBusy = true
        Toast.makeText(ctx, R.string.recovery_restore_apply_progress, Toast.LENGTH_SHORT).show()
        syncExecutor.execute {
            val outcome = runCatching { recoveryManager.applyRestore(plan) }
            activity?.runOnUiThread {
                recoveryBusy = false
                if (!isAdded || _binding == null) return@runOnUiThread
                outcome.fold(
                    onSuccess = {
                        val pkg = requireContext().packageName
                        val launch = requireContext().packageManager.getLaunchIntentForPackage(pkg)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            startActivity(launch)
                        } else {
                            showRecoveryDialog(
                                getString(R.string.recovery_export_title),
                                getString(R.string.recovery_restart_manually),
                            )
                        }
                    },
                    onFailure = { e ->
                        recoveryManager.discardStaged()
                        showRecoveryDialog(getString(R.string.recovery_error_title), e.message.orEmpty())
                    },
                )
            }
        }
    }

    private fun showRecoveryDialog(title: String, message: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.recovery_dismiss, null)
            .show()
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        requireContext().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun showStatus(message: String) {
        val b = _binding ?: return
        b.statusText.text = message
        b.statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        _binding?.statusText?.visibility = View.GONE
    }
}
