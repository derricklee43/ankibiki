package com.derricklee.ankidict

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.PopupWindow
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.ActivityMainBinding
import com.derricklee.ankidict.databinding.ItemSettingsActionBinding
import com.derricklee.ankidict.databinding.ItemSettingsToggleBinding
import com.derricklee.ankidict.databinding.PopupSettingsBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.provider.OpenableColumns
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private const val PERMISSION_REQUEST_CODE = 1
private const val MEDIA_PERMISSION_REQUEST_CODE = 2
private const val SEARCH_DEBOUNCE_MS = 250L
private const val READ_WRITE_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
private const val PREVIEW_ROW_LIMIT = 3

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: AnkiRepository
    private lateinit var searchService: SearchService
    private lateinit var syncService: HanziWordSyncService
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var miningRepository: MiningRepository
    private lateinit var miningBannerController: MiningProgressBannerController
    private var lastObservedQueueFinishedSeq: Long = 0L
    private lateinit var adapter: SearchResultAdapter

    private lateinit var recentPhotosAdapter: PhotoThumbnailAdapter
    private lateinit var recentVideoClipsAdapter: VideoClipThumbnailAdapter
    private lateinit var recentWordsAdapter: ExtractedOccurrenceAdapter
    private lateinit var recentGrammarAdapter: ExtractedOccurrenceAdapter
    private lateinit var dictWordsAdapter: WordDefinitionAdapter
    private lateinit var dictFoldersAdapter: FolderAdapter
    private lateinit var userDictionaryController: UserDictionaryController
    private var currentRecentPhotos: List<ScrapedPhoto> = emptyList()
    private var dictWordRows: List<WordDefinitionRow> = emptyList()
    private var dictFolders: List<WordFolder> = emptyList()
    private var dictTabIndex: Int = 0 // 0 = 単語, 1 = ユーザー事典, 2 = フォルダー

    private val searchHandler = Handler(Looper.getMainLooper())
    private var pendingSearch: Runnable? = null
    private val searchExecutor = AppIo.io
    private val syncExecutor = AppIo.pipeline
    private val miningExecutor = AppIo.io
    private val scanExecutor = AppIo.pipeline
    private val searchGeneration = AtomicInteger(0)

    // Corpus recovery (docs/recovery.md): export/restore of the self-verifying bundle.
    private val recoveryManager by lazy { RecoveryManager(this, miningRepository) }
    private var recoveryBusy = false
    private val exportBundleLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let { startRecoveryExport(it) } }
    private val restoreBundleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { uriStr -> planRecoveryRestore(uriStr, queryDisplayName(uriStr)) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.action == Intent.ACTION_MAIN &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
        ) {
            finish()
            return
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = AnkiRepository(this)
        val dictionaryRepository = DictionaryRepository(this)
        val hskRepository = HskRepository(this)
        val shinjitaiRepository = ShinjitaiRepository(this)
        val idsRepository = IdsRepository(this)
        val heisigRadicalRepository = HeisigRadicalRepository(
            idsRepository = idsRepository,
            dictionaryRepository = dictionaryRepository,
            ankiRepository = repository,
        )
        searchService = SearchService(repository, dictionaryRepository, heisigRadicalRepository)
        syncService = HanziWordSyncService(
            repository, dictionaryRepository, idsRepository, hskRepository, shinjitaiRepository,
        )
        settingsRepository = SettingsRepository(this)
        miningRepository = MiningRepository(this)
        // v9 one-shot maintenance: photos mined before the claims ledger existed get PENDING
        // audit rows (standalone drafts + H9v2 inline proposals) from stored artifacts —
        // offline proxy + bundled lexicon, no re-OCR. Idempotent by UNIQUE constraint; the flag
        // only avoids the scan on every launch.
        if (!getSharedPreferences("maintenance", Context.MODE_PRIVATE)
                .getBoolean("nameplate_backfill_v9", false)
        ) {
            miningExecutor.execute {
                runCatching {
                    miningRepository.backfillNameplateClaims(
                        inlineLexicon = runCatching { GateLexiconProvider.lexicon(this) }.getOrNull(),
                    )
                }
                getSharedPreferences("maintenance", Context.MODE_PRIVATE).edit()
                    .putBoolean("nameplate_backfill_v9", true).apply()
            }
        }
        // One-time cleanup (2026-11-27): strip HTML bidi entities (&lrm; etc.) & invisible
        // controls from any already-mined sentences/cues/undo rows.
        val maintPrefs = getSharedPreferences("maintenance", Context.MODE_PRIVATE)
        if (!maintPrefs.getBoolean("strip_lrm_entities_v1", false)) {
            miningExecutor.execute {
                runCatching { miningRepository.cleanSubtitleBidiEntitiesFromCorpus() }
                maintPrefs.edit().putBoolean("strip_lrm_entities_v1", true).apply()
            }
        }
        // One-time migration (2026-11-28, Option A): bring existing Word View definitions
        // (definition_source = 'USER' on WORD items) into user_words so ユーザー事典 and
        // Word View share one authoritative data model.
        if (!maintPrefs.getBoolean("sync_user_defs_to_user_words_v1", false)) {
            miningExecutor.execute {
                val migrated = runCatching { miningRepository.migrateUserDefinitionsToUserWords() }.getOrDefault(0)
                maintPrefs.edit().putBoolean("sync_user_defs_to_user_words_v1", true).apply()
                if (migrated > 0) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && binding.dictionaryContainer.visibility == View.VISIBLE) {
                            refreshDictionaryTab()
                        }
                    }
                }
            }
        }
        MiningJobQueue.recoverInterruptedIfNeeded(this)
        lastObservedQueueFinishedSeq = MiningJobQueue.snapshot().finishedSeq
        miningBannerController = MiningProgressBannerController(
            activity = this,
            binding = binding.miningProgressBanner,
            onSnapshot = ::onMiningQueueSnapshot,
        )
        adapter = SearchResultAdapter(AudioRepository(this)) { clickedChar ->
            binding.bottomNav.selectedItemId = R.id.nav_lookup
            binding.searchBox.setText(clickedChar)
            binding.searchBox.setSelection(clickedChar.length)
        }

        binding.resultsList.layoutManager = LinearLayoutManager(this)
        binding.resultsList.adapter = adapter

        binding.searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                scheduleSearch(s?.toString().orEmpty())
            }
        })

        binding.settingsButton.setOnClickListener { showSettingsMenu() }
        binding.syncButton.setOnClickListener { runSync() }

        setupBottomNavAndMiningTab()

        if (settingsRepository.isFloatingBubbleEnabled() && Settings.canDrawOverlays(this)) {
            FloatingBubbleService.startOrStop(this, true)
            if (!AnkiAccessibilityService.isServiceEnabled(this)) {
                Toast.makeText(this, R.string.accessibility_permission_needed, Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }

        checkAccessAndMaybeSearch()
        handleInitialQueryIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInitialQueryIntent(intent)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        if (binding.bottomNav.selectedItemId == R.id.nav_mine) {
            binding.lookupContainer.visibility = View.GONE
            binding.mineContainer.visibility = View.VISIBLE
            refreshMiningDashboard()
        } else {
            binding.lookupContainer.visibility = View.VISIBLE
            binding.mineContainer.visibility = View.GONE
        }
    }

    override fun onStart() {
        super.onStart()
        miningBannerController.start()
    }

    override fun onStop() {
        miningBannerController.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (binding.mineContainer.visibility == View.VISIBLE) {
            refreshMiningDashboard()
            // undo delivery: a child screen (photo delete, word action) that finish()ed back
            // here owns the newest unannounced memento until this snackbar is offered (once).
            UndoUi.maybeShow(binding.root, miningRepository) { refreshMiningDashboard() }
        } else if (binding.dictionaryContainer.visibility == View.VISIBLE) {
            refreshDictionaryTab()
            UndoUi.maybeShow(binding.root, miningRepository) { refreshDictionaryTab() }
        }
    }

    private fun handleInitialQueryIntent(intent: Intent?) {
        val initialQuery = intent?.getStringExtra(EXTRA_INITIAL_QUERY)?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(EXTRA_INITIAL_QUERY)
        binding.bottomNav.selectedItemId = R.id.nav_lookup
        binding.searchBox.setText(initialQuery)
        binding.searchBox.setSelection(initialQuery.length)
    }

    private fun setupBottomNavAndMiningTab() {
        recentPhotosAdapter = PhotoThumbnailAdapter(horizontalStrip = false) { photo ->
            val allIds = currentRecentPhotos.map { it.mediaStoreId }.toLongArray()
            startActivity(
                PhotoDetailActivity.newIntent(
                    context = this,
                    mediaStoreId = photo.mediaStoreId,
                    contentUri = photo.contentUri,
                    dateAdded = photo.dateAdded,
                    photoIds = allIds,
                ),
            )
        }
        binding.recentPhotosRecyclerView.layoutManager = GridLayoutManager(this, PREVIEW_ROW_LIMIT)
        binding.recentPhotosRecyclerView.adapter = recentPhotosAdapter

        recentVideoClipsAdapter = VideoClipThumbnailAdapter { clip ->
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
        binding.recentVideoClipsRecyclerView.layoutManager = GridLayoutManager(this, PREVIEW_ROW_LIMIT)
        binding.recentVideoClipsRecyclerView.adapter = recentVideoClipsAdapter
        val openStremioConsole = View.OnClickListener {
            startActivity(Intent(this, StremioConsoleActivity::class.java))
        }
        binding.stremioConsoleCard.setOnClickListener(openStremioConsole)
        binding.openStremioConsoleButton.setOnClickListener(openStremioConsole)

        recentWordsAdapter = ExtractedOccurrenceAdapter { row ->
            openFullListAndDetail(row)
        }
        binding.recentWordsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.recentWordsRecyclerView.adapter = recentWordsAdapter

        recentGrammarAdapter = ExtractedOccurrenceAdapter { row ->
            openFullListAndDetail(row)
        }
        binding.recentGrammarRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.recentGrammarRecyclerView.adapter = recentGrammarAdapter

        binding.scanButton.setOnClickListener {
            runPhotoScan()
        }
        binding.seeAllPhotosButton.setOnClickListener {
            startActivity(Intent(this, PhotoLibraryActivity::class.java))
        }
        binding.seeAllWordsButton.setOnClickListener {
            startActivity(ExtractedListActivity.newIntent(this, ItemType.WORD))
        }
        binding.seeAllGrammarButton.setOnClickListener {
            startActivity(ExtractedListActivity.newIntent(this, ItemType.GRAMMAR))
        }
        binding.claimsQueueButton.setOnClickListener {
            startActivity(Intent(this, ClaimsQueueActivity::class.java))
        }

        setupDictionaryTab()

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_lookup -> {
                    binding.lookupContainer.visibility = View.VISIBLE
                    binding.mineContainer.visibility = View.GONE
                    binding.dictionaryContainer.visibility = View.GONE
                    true
                }
                R.id.nav_mine -> {
                    hideKeyboard()
                    binding.lookupContainer.visibility = View.GONE
                    binding.mineContainer.visibility = View.VISIBLE
                    binding.dictionaryContainer.visibility = View.GONE
                    refreshMiningDashboard()
                    true
                }
                R.id.nav_dictionary -> {
                    hideKeyboard()
                    binding.lookupContainer.visibility = View.GONE
                    binding.mineContainer.visibility = View.GONE
                    binding.dictionaryContainer.visibility = View.VISIBLE
                    refreshDictionaryTab()
                    true
                }
                else -> false
            }
        }
        binding.bottomNav.selectedItemId = R.id.nav_lookup
    }

    private fun setupDictionaryTab() {
        dictWordsAdapter = WordDefinitionAdapter { row ->
            startActivity(
                WordGrammarDetailActivity.newIntent(
                    context = this,
                    occurrenceId = row.occurrenceId,
                    languageTag = row.languageTag,
                    itemType = row.itemType,
                    expression = row.expression,
                ),
            )
        }
        binding.dictWordsRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.dictWordsRecyclerView.adapter = dictWordsAdapter

        dictFoldersAdapter = FolderAdapter(
            onCreateFolder = { showCreateFolderDialog() },
            onOpenFolder = { folder -> showFolderWordsDialog(folder) },
            onDeleteFolder = { folder -> confirmDeleteFolder(folder) },
        )
        binding.dictFoldersRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.dictFoldersRecyclerView.adapter = dictFoldersAdapter

        userDictionaryController = UserDictionaryController(
            activity = this,
            miningRepository = miningRepository,
            listContainer = binding.dictUserListContainer,
            addButton = binding.dictAddUserWordButton,
            statusView = binding.dictUserStatusText,
            undoAnchor = binding.root,
            onCorpusChanged = { loadDictionaryWords() },
        )
        binding.dictAddUserWordButton.setOnClickListener {
            userDictionaryController.showEntryDialog(null)
        }

        binding.dictionaryTabs.addTab(
            binding.dictionaryTabs.newTab().setText(getString(R.string.col_word)),
        )
        binding.dictionaryTabs.addTab(
            binding.dictionaryTabs.newTab().setText(getString(R.string.user_dictionary_title)),
        )
        binding.dictionaryTabs.addTab(
            binding.dictionaryTabs.newTab().setText(getString(R.string.tab_folders)),
        )
        binding.dictionaryTabs.addOnTabSelectedListener(
            object : com.google.android.material.tabs.TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: com.google.android.material.tabs.TabLayout.Tab) {
                    selectDictionarySubTab(tab.position)
                }
                override fun onTabUnselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
                override fun onTabReselected(tab: com.google.android.material.tabs.TabLayout.Tab) = Unit
            },
        )

        binding.dictSearchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                renderDictionaryWords()
                renderDictionaryFolders()
                userDictionaryController.setFilterQuery(q)
            }
        })
    }

    private fun selectDictionarySubTab(position: Int) {
        dictTabIndex = position
        binding.dictWordsPanel.visibility = if (position == 0) View.VISIBLE else View.GONE
        binding.dictUserPanel.visibility = if (position == 1) View.VISIBLE else View.GONE
        binding.dictAddUserWordButton.visibility = if (position == 1) View.VISIBLE else View.GONE
        binding.dictFoldersPanel.visibility = if (position == 2) View.VISIBLE else View.GONE
        refreshDictionaryTab()
    }

    private fun refreshDictionaryTab() {
        when (dictTabIndex) {
            0 -> loadDictionaryWords()
            1 -> userDictionaryController.loadEntries()
            else -> loadDictionaryFolders()
        }
    }

    private fun loadDictionaryFolders() {
        miningExecutor.execute {
            val folders = miningRepository.listWordFolders()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dictFolders = folders
                renderDictionaryFolders()
            }
        }
    }

    private fun renderDictionaryFolders() {
        val query = binding.dictSearchEditText.text?.toString().orEmpty().trim()
        val shown = if (query.isEmpty()) {
            dictFolders
        } else {
            dictFolders.filter { it.name.contains(query, ignoreCase = true) }
        }
        dictFoldersAdapter.submitList(shown)
    }

    private fun showCreateFolderDialog() {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.folder_name_hint)
            maxLines = 2
        }
        val toggle = android.widget.Switch(this).apply {
            text = getString(R.string.folder_skip_inbox_label)
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(
                input,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                toggle,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.folder_create_button)
            .setView(container)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                miningExecutor.execute {
                    miningRepository.createWordFolder(name, toggle.isChecked)
                    runOnUiThread { if (!isFinishing && !isDestroyed) loadDictionaryFolders() }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showFolderWordsDialog(folder: WordFolder) {
        miningExecutor.execute {
            val rows = miningRepository.listWordRowsInFolder(folder.id, LanguageTag.JAPANESE, itemType = null)
            val labels = rows.map { r ->
                buildString {
                    append(r.expression)
                    r.kana?.takeIf { it.isNotBlank() }?.let { append("　").append(it) }
                    append(" — ")
                    append(r.meaning.ifBlank { "—" })
                }
            }.toTypedArray()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(folder.name)
                    .setItems(labels) { _, which ->
                        val row = rows[which]
                        startActivity(
                            WordGrammarDetailActivity.newIntent(
                                context = this,
                                occurrenceId = row.occurrenceId,
                                languageTag = row.languageTag,
                                itemType = row.itemType,
                                expression = row.expression,
                            ),
                        )
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private fun confirmDeleteFolder(folder: WordFolder) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setMessage(R.string.folder_delete_title)
            .setPositiveButton(R.string.word_editor_delete) { _, _ ->
                miningExecutor.execute {
                    miningRepository.deleteWordFolder(folder.id)
                    runOnUiThread { if (!isFinishing && !isDestroyed) loadDictionaryFolders() }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun loadDictionaryWords() {
        miningExecutor.execute {
            val rows = miningRepository.getCanonicalItemDefinitions(LanguageTag.JAPANESE, ItemType.WORD)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                dictWordRows = rows
                renderDictionaryWords()
            }
        }
    }

    private fun renderDictionaryWords() {
        val query = binding.dictSearchEditText.text?.toString().orEmpty()
        val shown = if (query.isBlank()) {
            dictWordRows
        } else {
            dictWordRows.filter { ItemSearch.matches(it.expression, it.kana, query) }
        }
        dictWordsAdapter.submitList(shown)
        binding.dictEmptyWordsText.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openFullListAndDetail(row: ExtractedOccurrenceRow) {
        val listIntent = ExtractedListActivity.newIntent(
            context = this,
            itemType = row.itemType,
            languageTag = row.languageTag,
        )
        val detailIntent = if (row.sentence.isNotBlank()) {
            val anchorPhotoId = if (row.mediaKind == "photo") row.photoId else -1L
            SentenceDetailActivity.newIntent(
                context = this,
                photoId = anchorPhotoId,
                sentence = row.sentence,
                languageTag = row.languageTag,
                mediaId = row.mediaId,
                focusExpression = row.expression,
                focusItemType = row.itemType,
                focusOccurrenceId = row.occurrenceId,
            )
        } else {
            WordGrammarDetailActivity.newIntent(
                context = this,
                occurrenceId = row.occurrenceId,
                languageTag = row.languageTag,
                itemType = row.itemType,
                expression = row.expression,
            )
        }
        startActivities(arrayOf(listIntent, detailIntent))
    }

    private fun refreshMiningDashboard() {
        val appCtx = applicationContext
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

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                currentRecentPhotos = recentPhotos
                recentPhotosAdapter.submitList(recentPhotos)
                binding.emptyRecentPhotosText.visibility =
                    if (recentPhotos.isEmpty()) View.VISIBLE else View.GONE

                recentVideoClipsAdapter.submitList(recentVideoClips)
                binding.emptyRecentVideoClipsText.visibility =
                    if (recentVideoClips.isEmpty()) View.VISIBLE else View.GONE

                recentWordsAdapter.submitList(recentWords)
                binding.emptyRecentWordsText.visibility =
                    if (recentWords.isEmpty()) View.VISIBLE else View.GONE

                recentGrammarAdapter.submitList(recentGrammar)
                binding.emptyRecentGrammarText.visibility =
                    if (recentGrammar.isEmpty()) View.VISIBLE else View.GONE

                // claims-queue entry badge (B1): visible while rulings are pending.
                binding.claimsQueueCard.visibility = if (pendingClaims > 0) View.VISIBLE else View.GONE
                if (pendingClaims > 0) {
                    binding.claimsQueueCountText.text =
                        getString(R.string.claims_queue_pending_count, pendingClaims)
                }
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.windowToken?.let { token ->
            imm.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun runSync() {
        binding.syncButton.isEnabled = false
        Toast.makeText(this, R.string.sync_running, Toast.LENGTH_SHORT).show()

        syncExecutor.execute {
            val outcome = runCatching { syncService.sync() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.syncButton.isEnabled = true
                outcome.fold(
                    onSuccess = { result ->
                        Toast.makeText(
                            this,
                            getString(R.string.sync_result, result.hanziCreated, result.wordsUpdated, result.hanziUpdated),
                            Toast.LENGTH_LONG,
                        ).show()
                        scheduleSearch(binding.searchBox.text?.toString().orEmpty())
                    },
                    onFailure = { error ->
                        Toast.makeText(this, getString(R.string.sync_failed, error.message), Toast.LENGTH_LONG).show()
                    },
                )
            }
        }
    }

    // Iterates SearchSource.entries so a new source added later needs no UI changes here.
    private fun showSettingsMenu() {
        val popupBinding = PopupSettingsBinding.inflate(layoutInflater)
        var recoveryPopup: PopupWindow? = null
        for (source in SearchSource.entries) {
            val rowBinding = ItemSettingsToggleBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
            rowBinding.toggleLabelText.text = source.label
            rowBinding.toggleSwitch.isChecked = settingsRepository.isEnabled(source)
            rowBinding.toggleSwitch.setOnCheckedChangeListener { _, isChecked ->
                settingsRepository.setEnabled(source, isChecked)
                scheduleSearch(binding.searchBox.text?.toString().orEmpty())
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
        // gold dashboard (roadmap B2): quality scoreboard entry, settings menu
        val dashboardRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        dashboardRow.actionLabel.setText(R.string.dashboard_open)
        dashboardRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            startActivity(Intent(this, GoldDashboardActivity::class.java))
        }
        // undo history (cross-view undo, user go 2026-11-15): newest-first undo stack viewer
        val historyRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        historyRow.actionLabel.setText(R.string.undo_history_title)
        historyRow.root.setOnClickListener {
            recoveryPopup?.dismiss()
            startActivity(Intent(this, UndoHistoryActivity::class.java))
        }
        // a11y capture health (roadmap D1): read-only status row — a silent WebView
        // selection-capture regression must surface here, not as an "app is broken" debug day
        val captureRow = ItemSettingsActionBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
        captureRow.root.isClickable = false
        captureRow.root.setOnClickListener(null)
        val health = A11yCaptureHealth
        val time = if (health.lastSuccessAt > 0)
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(health.lastSuccessAt)) else null
        captureRow.actionLabel.text = buildString {
            when {
                health.triggerCount == 0 -> append(getString(R.string.capture_health_none))
                health.lastStatus == CaptureStatus.FRESH -> append(getString(R.string.capture_health_ok, health.freshCount, health.triggerCount))
                else -> append(getString(R.string.capture_health_degraded, health.freshCount, health.triggerCount))
            }
            if (time != null) append(" — ${getString(R.string.capture_health_last, time)}")
            health.ankiPackageVersion?.let { append(" · AnkiDroid $it") }
        }
        bubbleRow.toggleSwitch.isChecked =
            settingsRepository.isFloatingBubbleEnabled() && Settings.canDrawOverlays(this)
        bubbleRow.toggleSwitch.setOnCheckedChangeListener { buttonView, isChecked ->
            if (isChecked && !Settings.canDrawOverlays(this)) {
                buttonView.isChecked = false
                Toast.makeText(this, R.string.overlay_permission_needed, Toast.LENGTH_LONG).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName"),
                    ),
                )
                return@setOnCheckedChangeListener
            }
            settingsRepository.setFloatingBubbleEnabled(isChecked)
            FloatingBubbleService.startOrStop(this, isChecked)
            if (isChecked && !AnkiAccessibilityService.isServiceEnabled(this)) {
                Toast.makeText(this, R.string.accessibility_permission_needed, Toast.LENGTH_LONG).show()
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
        recoveryBusy = true
        Toast.makeText(this, R.string.recovery_export_progress, Toast.LENGTH_SHORT).show()
        scanExecutor.execute {
            val outcome = runCatching { recoveryManager.exportBundle(dest) }
            runOnUiThread {
                recoveryBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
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
        recoveryBusy = true
        Toast.makeText(this, R.string.recovery_restore_progress, Toast.LENGTH_SHORT).show()
        scanExecutor.execute {
            val outcome = runCatching { recoveryManager.validateBundle(src, name) }
            runOnUiThread {
                recoveryBusy = false
                if (isFinishing || isDestroyed) {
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
        MaterialAlertDialogBuilder(this)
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
        recoveryBusy = true
        Toast.makeText(this, R.string.recovery_restore_apply_progress, Toast.LENGTH_SHORT).show()
        scanExecutor.execute {
            // On success this kills the process and an alarm relaunches the app.
            val outcome = runCatching { recoveryManager.applyRestore(plan) }
            runOnUiThread {
                recoveryBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.fold(
                    onSuccess = {
                        // Fresh activity over the swapped database; CLEAR_TASK discards
                        // every stale MiningRepository. Android 15 blocks background
                        // relaunch tricks, so this happens from the foreground dialog.
                        val launch = packageManager.getLaunchIntentForPackage(packageName)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                            startActivity(launch)
                        } else {
                            showRecoveryDialog(getString(R.string.recovery_export_title),
                                getString(R.string.recovery_restart_manually))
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
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.recovery_dismiss, null)
            .show()
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot) {
        val photoPending = snapshot.isPhotoScanPending()
        binding.scanButton.isEnabled = !photoPending
        binding.scanButton.setText(
            if (photoPending) R.string.scan_in_progress else R.string.btn_scan_photos,
        )
        if (snapshot.finishedSeq != lastObservedQueueFinishedSeq) {
            lastObservedQueueFinishedSeq = snapshot.finishedSeq
            if (binding.mineContainer.visibility == View.VISIBLE) {
                refreshMiningDashboard()
            } else if (binding.dictionaryContainer.visibility == View.VISIBLE) {
                refreshDictionaryTab()
            }
        }
    }

    private fun runPhotoScan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.READ_MEDIA_IMAGES),
                MEDIA_PERMISSION_REQUEST_CODE,
            )
            return
        }

        if (MiningJobQueue.enqueuePhotoScan(this)) {
            Toast.makeText(this, R.string.mining_queue_photo_scan_enqueued, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        pendingSearch?.let { searchHandler.removeCallbacks(it) }
        // NEVER shutdown AppIo lanes here: syncExecutor/scanExecutor alias the SHARED
        // process-lifetime AppIo.pipeline singleton. MainActivity onDestroy (back nav,
        // config change) used to call shutdown() on it and poisoned the lane for the
        // whole process: every later AppIo.pipeline.execute threw
        // RejectedExecutionException on the caller thread (device crash
        // 2026-11-26 07:43:33, tapped
        // 抽出 -> pool [Terminated] -> FATAL on main). Lanes die with the process.
        adapter.stopAudio()
        super.onDestroy()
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
            requestPermissions(arrayOf(READ_WRITE_PERMISSION), PERMISSION_REQUEST_CODE)
            return
        }
        hideStatus()
    }

    private fun hasReadWritePermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return ContextCompat.checkSelfPermission(this, READ_WRITE_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                hideStatus()
                scheduleSearch(binding.searchBox.text?.toString().orEmpty())
            } else {
                showStatus(getString(R.string.status_permission_denied))
            }
        } else if (requestCode == MEDIA_PERMISSION_REQUEST_CODE) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                runPhotoScan()
            }
        }
    }

    private fun runSearch(query: String) {
        if (!repository.isAnkiDroidAvailable() || !hasReadWritePermission()) return
        val generation = searchGeneration.incrementAndGet()
        if (query.isBlank()) {
            adapter.submitList(emptyList())
            return
        }
        val enabledSources = settingsRepository.enabledSources()
        searchExecutor.execute {
            val results = searchService.search(query, enabledSources)
            runOnUiThread {
                if (isFinishing || isDestroyed || searchGeneration.get() != generation) return@runOnUiThread
                adapter.submitList(results)
            }
        }
    }

    private fun showStatus(message: String) {
        binding.statusText.text = message
        binding.statusText.visibility = View.VISIBLE
    }

    private fun hideStatus() {
        binding.statusText.visibility = View.GONE
    }

    companion object {
        const val EXTRA_INITIAL_QUERY = "extra_initial_query"

        fun newLookupIntent(context: Context, query: String): Intent =
            Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
    }
}
