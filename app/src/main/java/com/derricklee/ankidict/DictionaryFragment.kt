package com.derricklee.ankidict

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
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
    private lateinit var dictWordsAdapter: WordDefinitionAdapter
    private lateinit var dictFoldersAdapter: FolderAdapter
    private lateinit var userDictionaryController: UserDictionaryController

    private var dictWordRows: List<WordDefinitionRow> = emptyList()
    private var dictFolders: List<WordFolder> = emptyList()
    private var dictTabIndex: Int = 0 // 0 = 単語, 1 = ユーザー事典, 2 = フォルダー

    private val miningExecutor = AppIo.io

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        miningRepository = MiningRepository(requireContext())
        dictTabIndex = savedInstanceState?.getInt(STATE_SUB_TAB, 0) ?: 0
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
            (activity as? AppNavigator)?.push(
                WordGrammarDetailFragment.newInstance(
                    occurrenceId = row.occurrenceId,
                    languageTag = row.languageTag,
                    itemType = row.itemType,
                    expression = row.expression,
                ),
            )
        }
        binding.dictWordsRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.dictWordsRecyclerView.adapter = dictWordsAdapter

        dictFoldersAdapter = FolderAdapter(
            onCreateFolder = { showCreateFolderDialog() },
            onOpenFolder = { folder -> showFolderWordsDialog(folder) },
            onDeleteFolder = { folder -> confirmDeleteFolder(folder) },
        )
        binding.dictFoldersRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.dictFoldersRecyclerView.adapter = dictFoldersAdapter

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
                override fun onTabReselected(tab: TabLayout.Tab) = Unit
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SUB_TAB, dictTabIndex)
    }

    override fun onResume() {
        super.onResume()
        refreshDictionaryTab()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { refreshDictionaryTab() }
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
        b.dictWordsPanel.visibility = if (position == 0) View.VISIBLE else View.GONE
        b.dictUserPanel.visibility = if (position == 1) View.VISIBLE else View.GONE
        b.dictAddUserWordButton.visibility = if (position == 1) View.VISIBLE else View.GONE
        b.dictFoldersPanel.visibility = if (position == 2) View.VISIBLE else View.GONE
    }

    fun refreshDictionaryTab() {
        if (_binding == null) return
        when (dictTabIndex) {
            0 -> loadDictionaryWords()
            1 -> userDictionaryController.loadEntries()
            else -> loadDictionaryFolders()
        }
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
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                AlertDialog.Builder(ctx)
                    .setTitle(folder.name)
                    .setItems(labels) { _, which ->
                        val row = rows[which]
                        (activity as? AppNavigator)?.push(
                            WordGrammarDetailFragment.newInstance(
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
    }
}
