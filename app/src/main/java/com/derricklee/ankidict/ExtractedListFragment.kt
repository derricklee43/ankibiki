package com.derricklee.ankidict

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.derricklee.ankidict.databinding.ActivityExtractedListBinding
import com.google.android.material.chip.Chip
import com.google.android.material.tabs.TabLayout

/**
 * Occurrence inbox / grammar definitions Fragment hosted inside a [TabHostFragment] back stack.
 */
class ExtractedListFragment : Fragment(), MiningQueueObserver {

    private enum class ListTab { OCCURRENCES, WORDS }

    private var _binding: ActivityExtractedListBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var adapter: ExtractedOccurrenceAdapter
    private lateinit var wordAdapter: WordDefinitionAdapter
    private val ioExecutor = AppIo.io

    private var itemType: ItemType = ItemType.WORD
    private var languageTag: LanguageTag = LanguageTag.JAPANESE
    private var currentTab: ListTab = ListTab.OCCURRENCES
    private val visibleTabs = mutableListOf<ListTab>()

    private val selectionState = OccurrenceSelectionState()
    private var displayedOccurrenceRows: List<ExtractedOccurrenceRow> = emptyList()
    private var isBatchRunning: Boolean = false
    private val selectionBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            exitSelectionMode()
        }
    }

    private var countSortDir: SortDirection = SortDirection.OFF
    private var dateSortDir: SortDirection = SortDirection.DESC
    private var rankSortDir: SortDirection = SortDirection.OFF
    private val sortPriorityOrder = mutableListOf(
        SortField.DATE_ADDED,
        SortField.OCCURRENCE_COUNT,
        SortField.CORPUS_RANK,
    )

    private var lastRows: List<ExtractedOccurrenceRow> = emptyList()
    private var lastWordRows: List<WordDefinitionRow> = emptyList()

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        itemType = arguments?.getString(ARG_ITEM_TYPE)
            ?.let { runCatching { ItemType.valueOf(it) }.getOrNull() }
            ?: ItemType.WORD
        languageTag = arguments?.getString(ARG_LANGUAGE_TAG)
            ?.let { runCatching { LanguageTag.valueOf(it) }.getOrNull() }
            ?: LanguageTag.JAPANESE
        miningRepository = MiningRepository(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityExtractedListBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.listTitleText.text = when (itemType) {
            ItemType.WORD -> getString(R.string.extracted_words_title)
            ItemType.GRAMMAR -> getString(R.string.extracted_grammar_title)
        }
        binding.colFirstHeader.text = when (itemType) {
            ItemType.WORD -> getString(R.string.col_word)
            ItemType.GRAMMAR -> getString(R.string.col_grammar)
        }

        adapter = ExtractedOccurrenceAdapter(
            onRowClick = { row ->
                if (selectionState.isSelectionMode) {
                    selectionState.toggle(row.occurrenceId)
                    updateSelectionUi()
                } else if (row.sentence.isNotBlank()) {
                    val anchorPhotoId = if (row.mediaKind == "photo") row.photoId else -1L
                    navigator?.push(
                        SentenceDetailFragment.newInstance(
                            photoId = anchorPhotoId,
                            sentence = row.sentence,
                            languageTag = row.languageTag,
                            mediaId = row.mediaId,
                            focusExpression = row.expression,
                            focusItemType = row.itemType,
                            focusOccurrenceId = row.occurrenceId,
                        ),
                    )
                } else {
                    navigator?.push(
                        WordGrammarDetailFragment.newInstance(
                            occurrenceId = row.occurrenceId,
                            languageTag = row.languageTag,
                            itemType = row.itemType,
                            expression = row.expression,
                        ),
                    )
                }
            },
            onRowLongClick = { row ->
                if (currentTab == ListTab.OCCURRENCES) {
                    if (!selectionState.isSelectionMode) {
                        selectionState.enter(row.occurrenceId)
                    } else {
                        selectionState.toggle(row.occurrenceId)
                    }
                    updateSelectionUi()
                    true
                } else {
                    false
                }
            },
        )
        wordAdapter = WordDefinitionAdapter { row ->
            navigator?.push(
                WordGrammarDetailFragment.newInstance(
                    occurrenceId = row.occurrenceId,
                    languageTag = row.languageTag,
                    itemType = row.itemType,
                    expression = row.expression,
                ),
            )
        }

        binding.occurrencesRecyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.occurrencesRecyclerView.adapter = adapter
        binding.backButton.setOnClickListener { navigator?.pop() }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, selectionBackCallback)

        setupSelectionControls()
        setupTabs()
        setupSortAndFilterChips()
        updateSelectionUi()
    }

    override fun onResume() {
        super.onResume()
        updateSelectionUi()
        loadActiveTab()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { loadActiveTab() }
        }
    }

    override fun onPause() {
        navigator?.setBottomNavHiddenByScreen(false)
        super.onPause()
    }

    override fun onDestroyView() {
        navigator?.setBottomNavHiddenByScreen(false)
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    override fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot, jobJustFinished: Boolean) {
        if (jobJustFinished && isResumed && _binding != null) {
            loadActiveTab()
        }
    }

    private fun setupTabs() {
        visibleTabs.clear()
        visibleTabs.add(ListTab.OCCURRENCES)
        binding.listTabs.addTab(
            binding.listTabs.newTab().setText(getString(R.string.tab_occurrences)),
        )
        if (itemType == ItemType.GRAMMAR) {
            visibleTabs.add(ListTab.WORDS)
            binding.listTabs.addTab(
                binding.listTabs.newTab().setText(getString(R.string.col_grammar)),
            )
        }
        binding.listTabs.visibility = if (visibleTabs.size > 1) View.VISIBLE else View.GONE
        binding.listTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = selectTab(
                visibleTabs.getOrElse(tab.position) { ListTab.OCCURRENCES },
            )
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    private fun selectTab(tab: ListTab) {
        if (tab != ListTab.OCCURRENCES && selectionState.isSelectionMode) {
            selectionState.exit()
        }
        currentTab = tab
        val occVisibility = if (tab == ListTab.OCCURRENCES) View.VISIBLE else View.GONE
        binding.sortAndFilterScrollView.visibility = occVisibility
        binding.sourceFilterChipGroup.visibility = occVisibility
        binding.colSecondHeader.text = when (tab) {
            ListTab.OCCURRENCES -> getString(R.string.label_folder)
            ListTab.WORDS -> getString(R.string.col_definition)
        }
        binding.occurrencesRecyclerView.adapter = when (tab) {
            ListTab.OCCURRENCES -> adapter
            ListTab.WORDS -> wordAdapter
        }
        updateSelectionUi()
        loadActiveTab()
    }

    private fun loadActiveTab() {
        if (_binding == null) return
        when (currentTab) {
            ListTab.OCCURRENCES -> loadOccurrences()
            ListTab.WORDS -> loadWords()
        }
    }

    private fun setupSortAndFilterChips() {
        restoreSessionChipState()
        updateSortChipAppearance()

        binding.sortCountChip.setOnClickListener {
            countSortDir = cycleDirection(countSortDir, defaultFirst = SortDirection.DESC)
            promoteFieldPriority(SortField.OCCURRENCE_COUNT, countSortDir)
            updateSortChipAppearance()
            persistSessionChipState()
            loadOccurrences()
        }

        binding.sortDateChip.setOnClickListener {
            dateSortDir = cycleDirection(dateSortDir, defaultFirst = SortDirection.DESC)
            promoteFieldPriority(SortField.DATE_ADDED, dateSortDir)
            updateSortChipAppearance()
            persistSessionChipState()
            loadOccurrences()
        }

        binding.sortRankChip.setOnClickListener {
            rankSortDir = cycleDirection(rankSortDir, defaultFirst = SortDirection.ASC)
            promoteFieldPriority(SortField.CORPUS_RANK, rankSortDir)
            updateSortChipAppearance()
            persistSessionChipState()
            loadOccurrences()
        }

        binding.filterActiveChip.setOnCheckedChangeListener { _, _ ->
            persistSessionChipState()
            loadOccurrences()
        }
        binding.filterHiddenChip.setOnCheckedChangeListener { _, _ ->
            persistSessionChipState()
            loadOccurrences()
        }
        binding.filterArchiveChip.setOnCheckedChangeListener { _, _ ->
            persistSessionChipState()
            loadOccurrences()
        }
        binding.sourceFilterChipGroup.setOnCheckedStateChangeListener { _, _ ->
            persistSessionChipState()
            loadOccurrences()
        }

        binding.searchEditText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = renderRows()
        })
    }

    private fun restoreSessionChipState() {
        val saved = sessionChipStates[itemType to languageTag] ?: return
        countSortDir = saved.countSortDir
        dateSortDir = saved.dateSortDir
        rankSortDir = saved.rankSortDir
        sortPriorityOrder.clear()
        sortPriorityOrder.addAll(saved.sortPriorityOrder)
        binding.filterActiveChip.isChecked = saved.filterActive
        binding.filterHiddenChip.isChecked = saved.filterHidden
        binding.filterArchiveChip.isChecked = saved.filterArchive
        val sourceChipId = when (saved.mediaKindFilter) {
            MediaKindFilter.PHOTO -> R.id.filterSourcePhotoChip
            MediaKindFilter.NON_PHOTO -> R.id.filterSourceVideoChip
            MediaKindFilter.ALL -> R.id.filterSourceAllChip
        }
        binding.sourceFilterChipGroup.check(sourceChipId)
    }

    private fun persistSessionChipState() {
        val b = _binding ?: return
        sessionChipStates[itemType to languageTag] = SessionChipState(
            countSortDir = countSortDir,
            dateSortDir = dateSortDir,
            rankSortDir = rankSortDir,
            sortPriorityOrder = sortPriorityOrder.toList(),
            filterActive = b.filterActiveChip.isChecked,
            filterHidden = b.filterHiddenChip.isChecked,
            filterArchive = b.filterArchiveChip.isChecked,
            mediaKindFilter = buildCurrentMediaKindFilter(),
        )
    }

    private fun renderRows() {
        val b = _binding ?: return
        val query = b.searchEditText.text?.toString().orEmpty()
        when (currentTab) {
            ListTab.OCCURRENCES -> {
                val rows = if (query.isBlank()) {
                    lastRows
                } else {
                    lastRows.mapNotNull { row ->
                        ItemSearch.searchTier(row.expression, row.kana, query)?.let { tier -> row to tier }
                    }.sortedBy { it.second }
                        .map { it.first }
                }
                displayedOccurrenceRows = rows
                adapter.submitList(rows)
                b.emptyOccurrencesText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                updateSelectionUi()
            }
            ListTab.WORDS -> {
                val rows = if (query.isBlank()) {
                    lastWordRows
                } else {
                    lastWordRows.filter { ItemSearch.matches(it.expression, it.kana, query) }
                }
                wordAdapter.submitList(rows)
                b.emptyOccurrencesText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun cycleDirection(current: SortDirection, defaultFirst: SortDirection): SortDirection {
        val second = if (defaultFirst == SortDirection.DESC) SortDirection.ASC else SortDirection.DESC
        return when (current) {
            SortDirection.OFF -> defaultFirst
            defaultFirst -> second
            else -> SortDirection.OFF
        }
    }

    private fun promoteFieldPriority(field: SortField, dir: SortDirection) {
        if (dir != SortDirection.OFF) {
            sortPriorityOrder.remove(field)
            sortPriorityOrder.add(0, field)
        }
    }

    private fun updateSortChipAppearance() {
        val b = _binding ?: return
        styleSortChip(b.sortCountChip, getString(R.string.sort_count), countSortDir)
        styleSortChip(b.sortDateChip, getString(R.string.sort_date), dateSortDir)
        styleSortChip(b.sortRankChip, getString(R.string.sort_rank), rankSortDir)
    }

    private fun styleSortChip(chip: Chip, baseLabel: String, dir: SortDirection) {
        chip.text = when (dir) {
            SortDirection.DESC -> "$baseLabel ↓"
            SortDirection.ASC -> "$baseLabel ↑"
            SortDirection.OFF -> baseLabel
        }
        chip.alpha = if (dir == SortDirection.OFF) 0.55f else 1.0f
    }

    private fun buildCurrentVisibilities(): Set<ItemVisibility> {
        val b = _binding ?: return setOf(ItemVisibility.ACTIVE)
        val vis = mutableSetOf<ItemVisibility>()
        if (b.filterActiveChip.isChecked) vis.add(ItemVisibility.ACTIVE)
        if (b.filterHiddenChip.isChecked) vis.add(ItemVisibility.HIDDEN)
        if (b.filterArchiveChip.isChecked) vis.add(ItemVisibility.ARCHIVED)
        if (vis.isEmpty()) {
            vis.add(ItemVisibility.ACTIVE)
        }
        return vis
    }

    private fun buildCurrentSortCriteria(): List<Pair<SortField, SortDirection>> =
        sortPriorityOrder.map { field ->
            val dir = when (field) {
                SortField.OCCURRENCE_COUNT -> countSortDir
                SortField.DATE_ADDED -> dateSortDir
                SortField.CORPUS_RANK -> rankSortDir
            }
            field to dir
        }

    private fun buildCurrentMediaKindFilter(): MediaKindFilter =
        when (_binding?.sourceFilterChipGroup?.checkedChipId) {
            R.id.filterSourcePhotoChip -> MediaKindFilter.PHOTO
            R.id.filterSourceVideoChip -> MediaKindFilter.NON_PHOTO
            else -> MediaKindFilter.ALL
        }

    private fun loadOccurrences() {
        if (_binding == null) return
        val query = OccurrenceQuery(
            languageTag = languageTag,
            itemType = itemType,
            sortOrder = OccurrenceSortOrder.OCCURRENCE_COUNT_DESC,
            sortCriteria = buildCurrentSortCriteria(),
            visibilities = buildCurrentVisibilities(),
            limit = null,
            mediaKindFilter = buildCurrentMediaKindFilter(),
        )
        ioExecutor.execute {
            val rows = miningRepository.getActiveOccurrences(query)
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                lastRows = rows
                selectionState.retainValid(rows.map { it.occurrenceId })
                renderRows()
            }
        }
    }

    // ---- Multiselect & batch triage ----

    private fun setupSelectionControls() {
        binding.selectModeButton.setOnClickListener {
            if (currentTab != ListTab.OCCURRENCES) return@setOnClickListener
            selectionState.enter()
            updateSelectionUi()
        }
        binding.selectionCloseButton.setOnClickListener { exitSelectionMode() }
        binding.selectAllButton.setOnClickListener {
            selectionState.toggleSelectAll(displayedOccurrenceRows.map { it.occurrenceId })
            updateSelectionUi()
        }
        binding.batchMarkSeenButton.setOnClickListener {
            runBatchAction { rows -> miningRepository.markOccurrencesSeen(rows.map { it.occurrenceId }) }
        }
        binding.batchHideButton.setOnClickListener {
            runBatchAction { rows -> miningRepository.hideItems(rows.map { it.canonicalKey() }) }
        }
        binding.batchArchiveButton.setOnClickListener {
            runBatchAction { rows -> miningRepository.archiveItems(rows.map { it.canonicalKey() }) }
        }
        binding.batchDeleteButton.setOnClickListener {
            runBatchAction { rows -> miningRepository.deleteOccurrences(rows.map { it.occurrenceId }) }
        }
        binding.batchUnhideButton.setOnClickListener {
            runBatchAction { rows -> miningRepository.unhideItems(rows.map { it.canonicalKey() }) }
        }
        binding.batchFolderButton.setOnClickListener { showBatchFolderPicker() }
    }

    private fun exitSelectionMode() {
        selectionState.exit()
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val b = _binding ?: return
        val active = selectionState.isSelectionMode && currentTab == ListTab.OCCURRENCES
        selectionBackCallback.isEnabled = active
        navigator?.setBottomNavHiddenByScreen(active)
        b.normalHeaderBar.visibility = if (active) View.GONE else View.VISIBLE
        b.selectionHeaderBar.visibility = if (active) View.VISIBLE else View.GONE
        b.batchActionBar.visibility = if (active) View.VISIBLE else View.GONE
        b.selectModeButton.visibility =
            if (!active && currentTab == ListTab.OCCURRENCES) View.VISIBLE else View.GONE

        if (active) {
            b.selectionCountText.text = getString(R.string.selection_count, selectionState.selectedCount)
            val visibleIds = displayedOccurrenceRows.map { it.occurrenceId }
            b.selectAllButton.text = getString(
                if (selectionState.allVisibleSelected(visibleIds)) {
                    R.string.selection_clear_all
                } else {
                    R.string.selection_select_all
                },
            )
            b.selectAllButton.isEnabled = visibleIds.isNotEmpty() && !isBatchRunning

            val canAct = selectionState.selectedCount > 0 && !isBatchRunning
            b.batchMarkSeenButton.isEnabled = canAct
            b.batchHideButton.isEnabled = canAct
            b.batchArchiveButton.isEnabled = canAct
            b.batchDeleteButton.isEnabled = canAct
            b.batchFolderButton.isEnabled = canAct
            b.batchUnhideButton.isEnabled = canAct
            val showUnhide = b.filterHiddenChip.isChecked || b.filterArchiveChip.isChecked
            b.batchUnhideButton.visibility = if (showUnhide) View.VISIBLE else View.GONE
        }

        adapter.setSelectionState(active, selectionState.selectedIds)
    }

    private fun runBatchAction(work: (List<ExtractedOccurrenceRow>) -> Int) {
        if (isBatchRunning) return
        val rows = selectionState.selectedRows(lastRows)
        if (rows.isEmpty()) return
        isBatchRunning = true
        updateSelectionUi()
        ioExecutor.execute {
            val changed = work(rows)
            activity?.runOnUiThread {
                isBatchRunning = false
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                selectionState.exit()
                updateSelectionUi()
                loadOccurrences()
                if (changed > 0) {
                    UndoUi.maybeShow(b.root, miningRepository) { loadActiveTab() }
                }
            }
        }
    }

    private fun showBatchFolderPicker() {
        if (isBatchRunning) return
        val keys = selectionState.selectedCanonicalKeys(lastRows)
        if (keys.isEmpty()) return
        ioExecutor.execute {
            val folders = miningRepository.listWordFolders()
            val labels = (listOf(getString(R.string.folder_none)) + folders.map { it.name }).toTypedArray()
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.folder_pick_title)
                    .setItems(labels) { _, which ->
                        val target: Long? = if (which == 0) null else folders[which - 1].id
                        runBatchAction { rows ->
                            miningRepository.moveItemsToFolder(rows.map { it.canonicalKey() }, target)
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private fun loadWords() {
        ioExecutor.execute {
            val rows = miningRepository.getCanonicalItemDefinitions(languageTag, itemType)
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                lastWordRows = rows
                renderRows()
            }
        }
    }

    companion object {
        private const val ARG_ITEM_TYPE = "arg_item_type"
        private const val ARG_LANGUAGE_TAG = "arg_language_tag"

        private data class SessionChipState(
            val countSortDir: SortDirection = SortDirection.OFF,
            val dateSortDir: SortDirection = SortDirection.DESC,
            val rankSortDir: SortDirection = SortDirection.OFF,
            val sortPriorityOrder: List<SortField> = listOf(
                SortField.DATE_ADDED,
                SortField.OCCURRENCE_COUNT,
                SortField.CORPUS_RANK,
            ),
            val filterActive: Boolean = true,
            val filterHidden: Boolean = false,
            val filterArchive: Boolean = false,
            val mediaKindFilter: MediaKindFilter = MediaKindFilter.ALL,
        )

        private val sessionChipStates = mutableMapOf<Pair<ItemType, LanguageTag>, SessionChipState>()

        fun newInstance(
            itemType: ItemType,
            languageTag: LanguageTag = LanguageTag.JAPANESE,
        ): ExtractedListFragment = ExtractedListFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_ITEM_TYPE, itemType.name)
                putString(ARG_LANGUAGE_TAG, languageTag.name)
            }
        }
    }
}
