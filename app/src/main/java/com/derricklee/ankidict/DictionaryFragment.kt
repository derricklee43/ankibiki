package com.derricklee.ankidict

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.FragmentDictionaryBinding
import com.google.android.material.tabs.TabLayout

/**
 * Root fragment for the 辞書 (Dictionary: 単語 | ユーザー事典 | フォルダー) tab.
 */
class DictionaryFragment : Fragment(), MiningQueueObserver {

    private var _binding: FragmentDictionaryBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var ankiRepository: AnkiRepository
    private lateinit var dictWordsAdapter: WordDefinitionAdapter
    private lateinit var folderWordsAdapter: WordDefinitionAdapter
    private lateinit var dictFoldersAdapter: FolderAdapter
    private lateinit var userDictionaryController: UserDictionaryController

    private var dictWordRows: List<WordDefinitionRow> = emptyList()
    private var dictFolders: List<WordFolder> = emptyList()
    private var openedFolderId: Long = -1L
    private var openedFolderName: String = ""
    private var openedFolderRows: List<WordDefinitionRow> = emptyList()
    private var displayedFolderRows: List<WordDefinitionRow> = emptyList()
    private var isFolderSelectionMode: Boolean = false
    private val selectedFolderKeys = LinkedHashSet<CanonicalItemKey>()
    private var dictTabIndex: Int = 0 // 0 = 単語, 1 = ユーザー事典, 2 = フォルダー

    private val miningExecutor = AppIo.io

    private val bulkExportLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            exitFolderSelectionMode()
            loadOpenedFolderWords()
        }
    }

    private val folderBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (isFolderSelectionMode) {
                exitFolderSelectionMode()
            } else {
                closeOpenedFolder()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        miningRepository = MiningRepository(ctx)
        ankiRepository = AnkiRepository(ctx)
        dictTabIndex = savedInstanceState?.getInt(STATE_SUB_TAB, 0) ?: 0
        openedFolderId = savedInstanceState?.getLong(STATE_OPENED_FOLDER_ID, -1L) ?: -1L
        openedFolderName = savedInstanceState?.getString(STATE_OPENED_FOLDER_NAME).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentDictionaryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        dictWordsAdapter = WordDefinitionAdapter { row ->
            openWordDetail(row)
        }
        binding.dictWordsRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.dictWordsRecyclerView.adapter = dictWordsAdapter

        folderWordsAdapter = WordDefinitionAdapter(
            showAnkiDecksColumn = true,
            onRowLongClick = { row ->
                if (!isFolderSelectionMode) {
                    enterFolderSelectionMode(row.canonicalKey())
                } else {
                    toggleFolderSelection(row.canonicalKey())
                }
                true
            },
            onRowClick = { row ->
                if (isFolderSelectionMode) {
                    toggleFolderSelection(row.canonicalKey())
                } else {
                    openWordDetail(row)
                }
            },
        )
        binding.dictFolderWordsRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.dictFolderWordsRecyclerView.adapter = folderWordsAdapter

        dictFoldersAdapter = FolderAdapter(
            onOpenFolder = { folder -> openFolder(folder) },
            onDeleteFolder = { folder -> confirmDeleteFolder(folder) },
        )
        binding.dictFoldersRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.dictFoldersRecyclerView.adapter = dictFoldersAdapter

        binding.dictCreateFolderButton.setOnClickListener {
            showCreateFolderDialog()
        }
        binding.dictFolderBackButton.setOnClickListener {
            if (isFolderSelectionMode) {
                exitFolderSelectionMode()
            } else {
                closeOpenedFolder()
            }
        }
        binding.dictFolderHeaderActionButton.setOnClickListener {
            if (!isFolderSelectionMode) {
                enterFolderSelectionMode(initialKey = null)
            } else {
                toggleSelectAllVisibleFolderRows()
            }
        }
        binding.dictFolderSelectUnexportedButton.setOnClickListener {
            selectUnexportedVisibleFolderRows()
        }
        binding.dictFolderBulkAddAnkiButton.setOnClickListener {
            launchBulkAnkiExport()
        }

        userDictionaryController = UserDictionaryController(
            activity = requireActivity() as AppCompatActivity,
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
        binding.dictionaryTabs.getTabAt(dictTabIndex)?.select()
        applySubTabVisibility(dictTabIndex)
        binding.dictionaryTabs.addOnTabSelectedListener(
            object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    selectDictionarySubTab(tab.position)
                }
                override fun onTabUnselected(tab: TabLayout.Tab) = Unit
                override fun onTabReselected(tab: TabLayout.Tab) {
                    if (tab.position == 2 && openedFolderId >= 0L) {
                        if (isFolderSelectionMode) {
                            exitFolderSelectionMode()
                        } else {
                            closeOpenedFolder()
                        }
                    }
                }
            },
        )

        binding.dictSearchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString().orEmpty()
                renderDictionaryWords()
                renderDictionaryFolders()
                renderOpenedFolderWords()
                userDictionaryController.setFilterQuery(q)
            }
        })

        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, folderBackCallback)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SUB_TAB, dictTabIndex)
        outState.putLong(STATE_OPENED_FOLDER_ID, openedFolderId)
        outState.putString(STATE_OPENED_FOLDER_NAME, openedFolderName)
    }

    override fun onResume() {
        super.onResume()
        syncFolderBackCallback()
        refreshDictionaryTab()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { refreshDictionaryTab() }
        }
    }

    override fun onPause() {
        folderBackCallback.isEnabled = false
        super.onPause()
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
        if (jobJustFinished) {
            refreshDictionaryTab()
        }
    }

    private fun selectDictionarySubTab(position: Int) {
        dictTabIndex = position
        applySubTabVisibility(position)
        refreshDictionaryTab()
    }

    private fun applySubTabVisibility(position: Int) {
        val b = _binding ?: return
        val showingFolderDetail = position == 2 && openedFolderId >= 0L
        b.dictWordsPanel.visibility = if (position == 0) View.VISIBLE else View.GONE
        b.dictUserPanel.visibility = if (position == 1) View.VISIBLE else View.GONE
        b.dictAddUserWordButton.visibility = if (position == 1) View.VISIBLE else View.GONE
        b.dictCreateFolderButton.visibility = if (position == 2 && !showingFolderDetail) View.VISIBLE else View.GONE
        b.dictFoldersPanel.visibility = if (position == 2 && !showingFolderDetail) View.VISIBLE else View.GONE
        b.dictFolderHeaderBar.visibility = if (showingFolderDetail) View.VISIBLE else View.GONE
        b.dictFolderDetailPanel.visibility = if (showingFolderDetail) View.VISIBLE else View.GONE
        updateFolderSelectionChrome()
        syncFolderBackCallback()
    }

    private fun syncFolderBackCallback() {
        folderBackCallback.isEnabled = isResumed && dictTabIndex == 2 && openedFolderId >= 0L
    }

    private fun enterFolderSelectionMode(initialKey: CanonicalItemKey?) {
        isFolderSelectionMode = true
        if (initialKey != null) {
            selectedFolderKeys.add(initialKey)
        }
        updateFolderSelectionChrome()
    }

    private fun exitFolderSelectionMode() {
        isFolderSelectionMode = false
        selectedFolderKeys.clear()
        updateFolderSelectionChrome()
    }

    private fun toggleFolderSelection(key: CanonicalItemKey) {
        if (!selectedFolderKeys.remove(key)) {
            selectedFolderKeys.add(key)
        }
        updateFolderSelectionChrome()
    }

    private fun toggleSelectAllVisibleFolderRows() {
        val visibleKeys = displayedFolderRows.map { it.canonicalKey() }
        if (visibleKeys.isEmpty()) return
        val allSelected = visibleKeys.all { it in selectedFolderKeys }
        if (allSelected) {
            selectedFolderKeys.removeAll(visibleKeys.toSet())
        } else {
            selectedFolderKeys.addAll(visibleKeys)
        }
        updateFolderSelectionChrome()
    }

    private fun selectUnexportedVisibleFolderRows() {
        isFolderSelectionMode = true
        selectedFolderKeys.clear()
        displayedFolderRows
            .filter { it.ankiDeckNames.isEmpty() }
            .forEach { selectedFolderKeys.add(it.canonicalKey()) }
        updateFolderSelectionChrome()
    }

    private fun updateFolderSelectionChrome() {
        val b = _binding ?: return
        val showingFolderDetail = dictTabIndex == 2 && openedFolderId >= 0L
        val showBulkBar = showingFolderDetail && isFolderSelectionMode
        b.dictFolderBulkActionBar.visibility = if (showBulkBar) View.VISIBLE else View.GONE

        if (showingFolderDetail) {
            if (isFolderSelectionMode) {
                b.dictFolderBackButton.setImageResource(R.drawable.ic_close)
                b.dictFolderTitleText.text = getString(R.string.folder_selected_count, selectedFolderKeys.size)
                val allVisibleSelected = displayedFolderRows.isNotEmpty() &&
                    displayedFolderRows.all { it.canonicalKey() in selectedFolderKeys }
                b.dictFolderHeaderActionButton.setText(
                    if (allVisibleSelected) R.string.folder_deselect_all else R.string.folder_select_all,
                )
            } else {
                b.dictFolderBackButton.setImageResource(R.drawable.ic_arrow_back)
                b.dictFolderTitleText.text = openedFolderName
                b.dictFolderHeaderActionButton.setText(R.string.folder_select_mode)
            }
            b.dictFolderHeaderActionButton.visibility =
                if (openedFolderRows.isNotEmpty() || isFolderSelectionMode) View.VISIBLE else View.GONE
        }

        val count = selectedFolderKeys.size
        b.dictFolderBulkAddAnkiButton.text = getString(R.string.folder_bulk_add_anki, count)
        b.dictFolderBulkAddAnkiButton.isEnabled = count > 0
        folderWordsAdapter.setSelectionState(isFolderSelectionMode, selectedFolderKeys.toSet())
    }

    private fun launchBulkAnkiExport() {
        val ctx = context ?: return
        if (selectedFolderKeys.isEmpty()) return
        // Preserve display order of the folder list when handing items to the exporter.
        val orderedSelected = openedFolderRows
            .map { it.canonicalKey() }
            .filter { it in selectedFolderKeys }
            .ifEmpty { selectedFolderKeys.toList() }
        bulkExportLauncher.launch(
            BulkAnkiExportActivity.newIntent(
                context = ctx,
                folderName = openedFolderName,
                items = orderedSelected,
            ),
        )
    }

    fun refreshDictionaryTab() {
        if (_binding == null) return
        when (dictTabIndex) {
            0 -> loadDictionaryWords()
            1 -> userDictionaryController.loadEntries()
            else -> {
                if (openedFolderId >= 0L) {
                    loadOpenedFolderWords()
                } else {
                    loadDictionaryFolders()
                }
            }
        }
    }

    private fun openFolder(folder: WordFolder) {
        openedFolderId = folder.id
        openedFolderName = folder.name
        openedFolderRows = emptyList()
        displayedFolderRows = emptyList()
        isFolderSelectionMode = false
        selectedFolderKeys.clear()
        _binding?.dictSearchEditText?.setText("")
        applySubTabVisibility(dictTabIndex)
        loadOpenedFolderWords()
    }

    private fun closeOpenedFolder() {
        if (openedFolderId < 0L) return
        openedFolderId = -1L
        openedFolderName = ""
        openedFolderRows = emptyList()
        displayedFolderRows = emptyList()
        isFolderSelectionMode = false
        selectedFolderKeys.clear()
        _binding?.dictSearchEditText?.setText("")
        applySubTabVisibility(dictTabIndex)
        loadDictionaryFolders()
    }

    private fun loadOpenedFolderWords() {
        val folderId = openedFolderId
        if (folderId < 0L) return
        miningExecutor.execute {
            val rows = miningRepository.listWordRowsInFolder(folderId, LanguageTag.JAPANESE, itemType = null)
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || openedFolderId != folderId) return@runOnUiThread
                openedFolderRows = rows
                val validKeys = rows.map { it.canonicalKey() }.toSet()
                selectedFolderKeys.retainAll(validKeys)
                renderOpenedFolderWords()
                updateFolderSelectionChrome()
            }

            if (rows.isEmpty()) return@execute
            // Phase 2: enrich each word with ALL live Anki deck names from AnkiDroid.
            val liveDecksByExpr = ankiRepository.findDeckNamesByExpression(rows.map { it.expression })
            if (liveDecksByExpr.isEmpty()) return@execute
            val enriched = rows.map { row ->
                val liveDecks = liveDecksByExpr[row.expression].orEmpty()
                val merged = (liveDecks + row.ankiDeckNames).distinct()
                if (merged != row.ankiDeckNames) row.copy(ankiDeckNames = merged) else row
            }
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || openedFolderId != folderId) return@runOnUiThread
                openedFolderRows = enriched
                renderOpenedFolderWords()
            }
        }
    }

    private fun renderOpenedFolderWords() {
        val b = _binding ?: return
        if (openedFolderId < 0L) return
        val query = b.dictSearchEditText.text?.toString().orEmpty()
        val shown = if (query.isBlank()) {
            openedFolderRows
        } else {
            val q = query.trim().lowercase()
            openedFolderRows.filter { row ->
                ItemSearch.matches(row.expression, row.kana, query) ||
                    row.meaning.lowercase().contains(q) ||
                    row.ankiDeckNames.any { it.lowercase().contains(q) }
            }
        }
        displayedFolderRows = shown
        folderWordsAdapter.submitList(shown)
        b.dictEmptyFolderWordsText.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        if (isFolderSelectionMode) {
            updateFolderSelectionChrome()
        }
    }

    private fun openWordDetail(row: WordDefinitionRow) {
        (activity as? AppNavigator)?.push(
            WordGrammarDetailFragment.newInstance(
                occurrenceId = row.occurrenceId,
                languageTag = row.languageTag,
                itemType = row.itemType,
                expression = row.expression,
            ),
        )
    }

    private fun loadDictionaryFolders() {
        miningExecutor.execute {
            val folders = miningRepository.listWordFolders()
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                dictFolders = folders
                renderDictionaryFolders()
            }
        }
    }

    private fun renderDictionaryFolders() {
        val b = _binding ?: return
        val query = b.dictSearchEditText.text?.toString().orEmpty().trim()
        val shown = if (query.isEmpty()) {
            dictFolders
        } else {
            dictFolders.filter { it.name.contains(query, ignoreCase = true) }
        }
        dictFoldersAdapter.submitList(shown)
    }

    private fun showCreateFolderDialog() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = getString(R.string.folder_name_hint)
            maxLines = 2
        }
        val toggle = Switch(ctx).apply {
            text = getString(R.string.folder_skip_inbox_label)
            setPadding(0, (8 * resources.displayMetrics.density).toInt(), 0, 0)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(
                input,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                toggle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.folder_create_button)
            .setView(container)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                miningExecutor.execute {
                    miningRepository.createWordFolder(name, toggle.isChecked)
                    activity?.runOnUiThread {
                        if (isAdded && _binding != null) loadDictionaryFolders()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun confirmDeleteFolder(folder: WordFolder) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setMessage(R.string.folder_delete_title)
            .setPositiveButton(R.string.word_editor_delete) { _, _ ->
                miningExecutor.execute {
                    miningRepository.deleteWordFolder(folder.id)
                    activity?.runOnUiThread {
                        if (isAdded && _binding != null) loadDictionaryFolders()
                    }
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun loadDictionaryWords() {
        miningExecutor.execute {
            val rows = miningRepository.getCanonicalItemDefinitions(LanguageTag.JAPANESE, ItemType.WORD)
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                dictWordRows = rows
                renderDictionaryWords()
            }
        }
    }

    private fun renderDictionaryWords() {
        val b = _binding ?: return
        val query = b.dictSearchEditText.text?.toString().orEmpty()
        val shown = if (query.isBlank()) {
            dictWordRows
        } else {
            dictWordRows.filter { ItemSearch.matches(it.expression, it.kana, query) }
        }
        dictWordsAdapter.submitList(shown)
        b.dictEmptyWordsText.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    companion object {
        private const val STATE_SUB_TAB = "state_dict_sub_tab"
        private const val STATE_OPENED_FOLDER_ID = "state_dict_opened_folder_id"
        private const val STATE_OPENED_FOLDER_NAME = "state_dict_opened_folder_name"
    }
}
