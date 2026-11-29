package com.derricklee.ankidict

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityWordGrammarDetailBinding
import com.derricklee.ankidict.databinding.ItemMatchedSentenceBinding
import java.util.Collections

/**
 * Word / Grammar detail Fragment hosted inside a [TabHostFragment] back stack.
 * Tapping a kanji in the decomposition tree switches cleanly to the 引き tab via
 * [AppNavigator.openAnkiLookup] so swiping back returns right here with state intact.
 */
class WordGrammarDetailFragment : Fragment() {

    private var _binding: ActivityWordGrammarDetailBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var dictionaryRepository: DictionaryRepository
    private lateinit var shinjitaiRepository: ShinjitaiRepository
    private lateinit var hskRepository: HskRepository
    private lateinit var idsRepository: IdsRepository
    private lateinit var heisigRadicalRepository: HeisigRadicalRepository
    private lateinit var ankiCardService: AnkiCardService
    private lateinit var miningPipelineRunner: MiningPipelineRunner
    private lateinit var photosAdapter: PhotoThumbnailAdapter
    private lateinit var sentencesAdapter: MatchedSentenceAdapter
    private lateinit var unlinkedSentencesAdapter: MatchedSentenceAdapter
    private lateinit var sentenceTouchHelper: ItemTouchHelper
    private val ioExecutor = AppIo.io

    private var occurrenceId: Long = -1L
    private var languageTag: LanguageTag = LanguageTag.JAPANESE
    private var itemType: ItemType = ItemType.WORD
    private var expression: String = ""

    private var isKanjiRevealed = false
    private var isKanaRevealed = false
    private var isMeaningRevealed = false
    private var userDictBusy = false
    private var currentDetail: ExtractedItemDetail? = null
    private var currentKanjiTrees: List<DecompositionNode> = emptyList()

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = arguments
        occurrenceId = args?.getLong(ARG_OCCURRENCE_ID, -1L) ?: -1L
        languageTag = args?.getString(ARG_LANGUAGE_TAG)
            ?.let { runCatching { LanguageTag.valueOf(it) }.getOrNull() }
            ?: LanguageTag.JAPANESE
        itemType = args?.getString(ARG_ITEM_TYPE)
            ?.let { runCatching { ItemType.valueOf(it) }.getOrNull() }
            ?: ItemType.WORD
        expression = args?.getString(ARG_EXPRESSION).orEmpty()

        if (savedInstanceState != null) {
            isKanjiRevealed = savedInstanceState.getBoolean(STATE_KANJI_REVEALED, false)
            isKanaRevealed = savedInstanceState.getBoolean(STATE_KANA_REVEALED, false)
            isMeaningRevealed = savedInstanceState.getBoolean(STATE_MEANING_REVEALED, false)
        }

        val ctx = requireContext()
        miningRepository = MiningRepository(ctx)
        dictionaryRepository = DictionaryRepository(ctx)
        shinjitaiRepository = ShinjitaiRepository(ctx)
        hskRepository = HskRepository(ctx)
        idsRepository = IdsRepository(ctx)
        heisigRadicalRepository = HeisigRadicalRepository(
            idsRepository = idsRepository,
            dictionaryRepository = dictionaryRepository,
            ankiRepository = AnkiRepository(ctx),
        )
        ankiCardService = AnkiCardService(AnkiDroidAccountGateway(ctx))
        miningPipelineRunner = MiningPipelineRunner.createDefault(
            context = ctx,
            miningRepository = miningRepository,
            dictionaryRepository = dictionaryRepository,
            shinjitaiRepository = shinjitaiRepository,
            hskRepository = hskRepository,
            ankiMatchLookup = ankiCardService,
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityWordGrammarDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        photosAdapter = PhotoThumbnailAdapter(horizontalStrip = true) { photo ->
            val allPhotoIds = currentDetail?.photos?.map { it.mediaStoreId }?.toLongArray()
            navigator?.push(
                PhotoDetailFragment.newInstance(
                    mediaStoreId = photo.mediaStoreId,
                    contentUri = photo.contentUri,
                    dateAdded = photo.dateAdded,
                    photoIds = allPhotoIds,
                ),
            )
        }

        binding.matchingPhotosStrip.layoutManager =
            LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false)
        binding.matchingPhotosStrip.adapter = photosAdapter

        val openMatchedSentence: (MatchedSentence) -> Unit = { matched ->
            val detail = currentDetail
            if (detail != null) {
                val anchorPhotoId = when {
                    matched.mediaKind != "photo" -> -1L
                    matched.photoId >= 0L -> matched.photoId
                    else -> detail.photos.firstOrNull()?.mediaStoreId ?: -1L
                }
                navigator?.push(
                    SentenceDetailFragment.newInstance(
                        photoId = anchorPhotoId,
                        sentence = matched.sentence,
                        languageTag = detail.languageTag,
                        mediaId = matched.mediaId,
                        focusExpression = detail.expression,
                        focusItemType = detail.itemType,
                        focusOccurrenceId = matched.occurrenceId,
                        fromWordDetail = true,
                    ),
                )
            }
        }
        sentencesAdapter = MatchedSentenceAdapter(
            languageTag = languageTag,
            onStartDrag = { holder -> sentenceTouchHelper.startDrag(holder) },
            onOpenSentence = openMatchedSentence,
        )
        unlinkedSentencesAdapter = MatchedSentenceAdapter(
            languageTag = languageTag,
            onStartDrag = {},
            onOpenSentence = openMatchedSentence,
        )
        sentenceTouchHelper = ItemTouchHelper(
            object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0) {
                private var moved = false
                override fun isLongPressDragEnabled(): Boolean = false
                override fun onMove(
                    recyclerView: RecyclerView,
                    viewHolder: RecyclerView.ViewHolder,
                    target: RecyclerView.ViewHolder,
                ): Boolean {
                    val from = viewHolder.bindingAdapterPosition
                    val to = target.bindingAdapterPosition
                    if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                    sentencesAdapter.moveItem(from, to)
                    moved = true
                    return true
                }
                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit
                override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(recyclerView, viewHolder)
                    if (moved) {
                        moved = false
                        persistSentenceOrder(sentencesAdapter.currentSentences())
                    }
                }
            },
        )
        binding.sentencesRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.sentencesRecyclerView.adapter = sentencesAdapter
        sentenceTouchHelper.attachToRecyclerView(binding.sentencesRecyclerView)
        binding.unlinkedSentencesRecyclerView.layoutManager = LinearLayoutManager(ctx)
        binding.unlinkedSentencesRecyclerView.adapter = unlinkedSentencesAdapter

        binding.backButton.setOnClickListener { navigator?.pop() }
        binding.targetExpressionText.text = expression
        TextLocales.apply(binding.targetExpressionText, languageTag)

        binding.kanjiRevealButton.setOnClickListener {
            isKanjiRevealed = true
            updateRevealViews()
        }
        binding.kanaRevealButton.setOnClickListener {
            isKanaRevealed = true
            updateRevealViews()
        }
        binding.kanaEditButton.setOnClickListener { showReadingEditorDialog() }
        binding.reparseUserWordButton.setOnClickListener { runReparseUserWord() }
        binding.unlinkedSentencesApplyButton.setOnClickListener { runReparseUserWord() }
        binding.overflowMenuButton.setOnClickListener { showHeaderOverflowMenu(it) }
        binding.meaningRevealButton.setOnClickListener {
            isMeaningRevealed = true
            updateRevealViews()
        }

        binding.meaningEditButton.setOnClickListener { showDefinitionEditorDialog() }
        binding.userNotesEditButton.setOnClickListener {
            showUserTextEditor(
                getString(R.string.user_notes_dialog_title),
                currentDetail?.userNotes,
            ) { text ->
                ioExecutor.execute {
                    miningRepository.setUserNotes(languageTag, itemType, expression, text)
                    activity?.runOnUiThread {
                        if (isAdded && _binding != null) loadDetail()
                    }
                }
            }
        }
        binding.folderEditButton.setOnClickListener { showFolderPicker() }

        binding.meaningPickButton.visibility = if (itemType == ItemType.GRAMMAR) View.GONE else View.VISIBLE
        binding.meaningPickButton.setOnClickListener { showDefinitionPickDialog() }
        binding.folderActionButton.setOnClickListener { showFolderPicker() }
        binding.corpusActionRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            alignTargetWordWithFirstButton()
        }

        binding.markSeenButton.setOnClickListener {
            setActionButtonsEnabled(false)
            ioExecutor.execute {
                if (occurrenceId >= 0L) {
                    miningRepository.markOccurrenceSeen(occurrenceId)
                }
                activity?.runOnUiThread {
                    val uiCtx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(uiCtx, R.string.occurrence_marked_seen_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }

        binding.hideItemButton.setOnClickListener {
            setActionButtonsEnabled(false)
            ioExecutor.execute {
                miningRepository.hideItem(languageTag, itemType, expression)
                activity?.runOnUiThread {
                    val uiCtx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(uiCtx, R.string.item_hidden_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }

        binding.archiveItemButton.setOnClickListener {
            setActionButtonsEnabled(false)
            ioExecutor.execute {
                miningRepository.archiveItem(languageTag, itemType, expression)
                activity?.runOnUiThread {
                    val uiCtx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(uiCtx, R.string.item_archived_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_KANJI_REVEALED, isKanjiRevealed)
        outState.putBoolean(STATE_KANA_REVEALED, isKanaRevealed)
        outState.putBoolean(STATE_MEANING_REVEALED, isMeaningRevealed)
    }

    override fun onResume() {
        super.onResume()
        loadDetail()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) { loadDetail() }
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

    private fun showHeaderOverflowMenu(anchor: View) {
        val ctx = context ?: return
        val detail = currentDetail ?: return
        val popup = PopupMenu(ctx, anchor)
        val menu = popup.menu
        if (detail.isUserDictionaryWord) {
            menu.add(0, MENU_REPARSE_USER_WORD, 0, getString(R.string.user_word_reparse_action))
            val delUwTitle = SpannableString(getString(R.string.user_word_delete_action)).apply {
                setSpan(ForegroundColorSpan(0xFFD32F2F.toInt()), 0, length, 0)
            }
            menu.add(0, MENU_DELETE_USER_WORD, 1, delUwTitle)
        }
        if (occurrenceId >= 0L) {
            val delOccTitle = SpannableString(getString(R.string.btn_delete)).apply {
                setSpan(ForegroundColorSpan(0xFFD32F2F.toInt()), 0, length, 0)
            }
            menu.add(0, MENU_DELETE_OCCURRENCE, 2, delOccTitle)
        }
        if (menu.size() == 0) return
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_REPARSE_USER_WORD -> {
                    runReparseUserWord()
                    true
                }
                MENU_DELETE_USER_WORD -> {
                    confirmDeleteUserWord()
                    true
                }
                MENU_DELETE_OCCURRENCE -> {
                    deleteCurrentOccurrence()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun deleteCurrentOccurrence() {
        if (occurrenceId < 0L) return
        setActionButtonsEnabled(false)
        ioExecutor.execute {
            miningRepository.deleteOccurrence(occurrenceId)
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                Toast.makeText(ctx, R.string.occurrence_deleted_toast, Toast.LENGTH_SHORT).show()
                navigator?.pop()
            }
        }
    }

    private fun persistSentenceOrder(orderedSentences: List<String>) {
        val detail = currentDetail ?: return
        ioExecutor.execute {
            runCatching {
                miningRepository.saveSentenceOrder(
                    languageTag = detail.languageTag,
                    itemType = detail.itemType,
                    expression = detail.expression,
                    orderedSentences = orderedSentences,
                )
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                UndoUi.maybeShow(b.root, miningRepository) { loadDetail() }
            }
        }
    }

    private fun loadDetail() {
        ioExecutor.execute {
            var detail = miningRepository.getItemDetail(languageTag, itemType, expression)
            var kanjiTrees: List<DecompositionNode> = emptyList()
            if (detail != null) {
                val kanjiSource = detail.kanji
                if (kanjiSource.isNotBlank()) {
                    kanjiTrees = heisigRadicalRepository.buildWordDecompositionTrees(kanjiSource)
                }
                if (detail.ankiNoteId == null) {
                    val match = ankiCardService.findMatch(
                        languageTag = detail.languageTag,
                        itemType = detail.itemType,
                        expression = detail.expression,
                        reading = detail.kana,
                    )
                    if (match != null) {
                        miningRepository.updateExtractedItemAnkiMatch(
                            languageTag = detail.languageTag,
                            itemType = detail.itemType,
                            expression = detail.expression,
                            match = match,
                        )
                        detail = detail.copy(
                            ankiAccountId = match.accountId,
                            deckId = match.deckId,
                            deckName = match.deckName,
                            ankiNoteId = match.noteId,
                        )
                    }
                } else if (detail.deckId != null && detail.deckId > 0L) {
                    val liveDeckName = ankiCardService.resolveDeckDisplayName(
                        accountId = detail.ankiAccountId,
                        deckId = detail.deckId,
                        cachedDeckName = detail.deckName,
                    )
                    if (liveDeckName != null && liveDeckName != detail.deckName) {
                        miningRepository.updateCachedDeckName(
                            accountId = detail.ankiAccountId,
                            deckId = detail.deckId,
                            deckName = liveDeckName,
                        )
                        detail = detail.copy(deckName = liveDeckName)
                    }
                }
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                currentDetail = detail
                currentKanjiTrees = kanjiTrees
                if (detail == null) {
                    navigator?.pop()
                    return@runOnUiThread
                }
                renderUserRows()

                photosAdapter.submitList(detail.photos)
                b.matchingPhotosStrip.visibility =
                    if (detail.photos.isEmpty()) View.GONE else View.VISIBLE
                renderMediaSources(detail)

                b.targetExpressionText.text = detail.expression
                updateRevealViews()

                b.corpusFrequencyText.text =
                    getString(R.string.label_corpus_frequency, detail.formatFrequencyLine())

                renderActionVisibility(detail)
                populateMatchedSentences(detail)
                populateUnlinkedSentences(detail)
            }
        }
    }

    private fun renderActionVisibility(detail: ExtractedItemDetail) {
        val b = _binding ?: return
        val isUserWord = detail.isUserDictionaryWord
        val hasCorpusRow = detail.hasExtractedItemRow
        val hasOccurrence = occurrenceId >= 0L

        b.kanaEditButton.visibility = if (isUserWord) View.VISIBLE else View.GONE
        b.reparseUserWordButton.visibility = if (isUserWord) View.VISIBLE else View.GONE
        val hasOverflow = hasOccurrence || isUserWord
        b.overflowMenuButton.visibility = if (hasOverflow) View.VISIBLE else View.GONE
        b.folderRow.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        b.meaningPickButton.visibility =
            if (detail.itemType != ItemType.GRAMMAR && hasCorpusRow) View.VISIBLE else View.GONE

        b.markSeenButton.visibility = if (hasOccurrence) View.VISIBLE else View.GONE
        b.hideItemButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        b.archiveItemButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        b.folderActionButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        val showButtonsRow = hasOccurrence || hasCorpusRow
        b.wordActionDivider.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
        b.corpusActionRow.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
        b.corpusActionRow.post { alignTargetWordWithFirstButton() }
    }

    private fun alignTargetWordWithFirstButton() {
        val b = _binding ?: return
        val density = resources.displayMetrics.density
        val backBtn = b.backButton
        val dividerLeft = b.wordActionDivider.left.takeIf { it > 0 } ?: (16 * density).toInt()
        val drawableBox = (backBtn.width - backBtn.paddingStart - backBtn.paddingEnd)
            .takeIf { it > 0 } ?: (32 * density).toInt()
        val arrowInset = backBtn.paddingStart + (drawableBox * 4f / 24f).toInt()
        val backLp = backBtn.layoutParams as? ViewGroup.MarginLayoutParams
        val targetBackMargin = (dividerLeft - arrowInset).coerceAtLeast(0)
        if (backLp != null && backLp.marginStart != targetBackMargin) {
            backLp.marginStart = targetBackMargin
            backBtn.layoutParams = backLp
        }
        val arrowVisualRight = dividerLeft + (drawableBox * 16f / 24f).toInt()
        val minTitleStart = arrowVisualRight + (10 * density).toInt()

        val row = b.corpusActionRow
        val title = b.targetExpressionText
        if (row.visibility != View.VISIBLE) {
            if (title.paddingStart != minTitleStart) {
                title.setPaddingRelative(minTitleStart, title.paddingTop, title.paddingEnd, title.paddingBottom)
            }
            return
        }
        val firstBtn = (0 until row.childCount)
            .map { row.getChildAt(it) }
            .firstOrNull { it.visibility == View.VISIBLE && it is TextView && it.width > 0 }
            as? TextView ?: return
        val textWidth = firstBtn.paint.measureText(firstBtn.text.toString())
        val textLeft = (firstBtn.left + (firstBtn.width - textWidth) / 2f).toInt()
        val targetTitleStart = textLeft.coerceAtLeast(minTitleStart)
        if (title.paddingStart != targetTitleStart) {
            title.setPaddingRelative(targetTitleStart, title.paddingTop, title.paddingEnd, title.paddingBottom)
        }
    }

    private fun populateMatchedSentences(detail: ExtractedItemDetail) {
        val items: List<MatchedSentence> = if (detail.matchedSentences.isNotEmpty()) {
            detail.matchedSentences
        } else {
            detail.sentences.map { s -> MatchedSentence(occurrenceId = -1L, photoId = -1L, sentence = s) }
        }
        sentencesAdapter.submitList(items, allowReorder = detail.hasExtractedItemRow)
    }

    private fun populateUnlinkedSentences(detail: ExtractedItemDetail) {
        val b = _binding ?: return
        val unlinked = detail.unlinkedSentences
        if (unlinked.isEmpty()) {
            b.unlinkedSentencesSection.visibility = View.GONE
            unlinkedSentencesAdapter.submitList(emptyList(), allowReorder = false)
        } else {
            b.unlinkedSentencesSection.visibility = View.VISIBLE
            b.unlinkedSentencesHeader.text =
                getString(R.string.unlinked_sentences_title, unlinked.size)
            unlinkedSentencesAdapter.submitList(unlinked, allowReorder = false)
        }
    }

    private class MatchedSentenceAdapter(
        private val languageTag: LanguageTag,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
        private val onOpenSentence: (MatchedSentence) -> Unit,
    ) : RecyclerView.Adapter<MatchedSentenceAdapter.ViewHolder>() {

        private val items = mutableListOf<MatchedSentence>()
        private var allowReorder = true

        fun submitList(newItems: List<MatchedSentence>, allowReorder: Boolean = true) {
            this.allowReorder = allowReorder
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        fun moveItem(from: Int, to: Int) {
            if (from !in items.indices || to !in items.indices) return
            Collections.swap(items, from, to)
            notifyItemMoved(from, to)
        }

        fun currentSentences(): List<String> = items.map { it.sentence }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val binding = ItemMatchedSentenceBinding.inflate(
                LayoutInflater.from(parent.context), parent, false,
            )
            return ViewHolder(binding)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position], allowReorder && items.size > 1)
        }

        override fun getItemCount(): Int = items.size

        inner class ViewHolder(
            private val binding: ItemMatchedSentenceBinding,
        ) : RecyclerView.ViewHolder(binding.root) {

            @SuppressLint("ClickableViewAccessibility")
            fun bind(matched: MatchedSentence, movable: Boolean) {
                binding.sentenceText.text = matched.sentence
                TextLocales.apply(binding.sentenceText, languageTag)
                binding.dragHandle.visibility = if (movable) View.VISIBLE else View.GONE
                binding.dragHandle.setOnTouchListener { _, event ->
                    if (movable && event.actionMasked == MotionEvent.ACTION_DOWN) {
                        onStartDrag(this)
                    }
                    false
                }
                binding.sentenceViewButton.setOnClickListener { onOpenSentence(matched) }
            }
        }
    }

    private fun renderMediaSources(detail: ExtractedItemDetail) {
        val b = _binding ?: return
        val ctx = context ?: return
        val sources = detail.mediaSources
        b.videoSourcesContainer.removeAllViews()
        if (sources.isEmpty()) {
            b.videoSourcesSection.visibility = View.GONE
            return
        }
        b.videoSourcesSection.visibility = View.VISIBLE
        val ripple = TypedValue().also {
            ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }
        for (src in sources) {
            val row = TextView(ctx).apply {
                text = getString(R.string.video_source_item, src.label, src.occurrenceCount)
                textSize = 13f
                setPadding(4, 10, 4, 10)
                setBackgroundResource(ripple.resourceId)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val firstMatch = detail.matchedSentences.firstOrNull { it.mediaId == src.mediaId }
                        ?: return@setOnClickListener
                    navigator?.push(
                        SentenceDetailFragment.newInstance(
                            photoId = -1L,
                            sentence = firstMatch.sentence,
                            languageTag = detail.languageTag,
                            mediaId = firstMatch.mediaId,
                            focusExpression = detail.expression,
                            focusItemType = detail.itemType,
                            focusOccurrenceId = firstMatch.occurrenceId,
                            fromWordDetail = true,
                        ),
                    )
                }
            }
            b.videoSourcesContainer.addView(row)
        }
    }

    private fun updateRevealViews() {
        val b = _binding ?: return
        val detail = currentDetail

        if (isKanjiRevealed) {
            b.kanjiRevealButton.visibility = View.GONE
            if (currentKanjiTrees.isNotEmpty()) {
                b.kanjiValueText.visibility = View.GONE
                b.kanjiDecompositionTree.visibility = View.VISIBLE
                b.kanjiDecompositionTree.textSelectable = true
                b.kanjiDecompositionTree.renderTrees(currentKanjiTrees) { clickedChar ->
                    navigator?.openAnkiLookup(clickedChar)
                }
            } else {
                b.kanjiDecompositionTree.visibility = View.GONE
                b.kanjiValueText.visibility = View.VISIBLE
                b.kanjiValueText.text = detail?.kanji?.ifBlank { "—" } ?: "—"
                TextLocales.apply(b.kanjiValueText, languageTag)
            }
        } else {
            b.kanjiRevealButton.visibility = View.VISIBLE
            b.kanjiValueText.visibility = View.GONE
            b.kanjiDecompositionTree.visibility = View.GONE
        }

        val userKanaDirect = detail?.isUserDictionaryWord == true
        if (isKanaRevealed || userKanaDirect) {
            b.kanaRevealButton.visibility = View.GONE
            b.kanaValueText.visibility = View.VISIBLE
            b.kanaValueText.text = detail?.kana?.ifBlank { "—" } ?: "—"
            TextLocales.apply(b.kanaValueText, languageTag)
        } else {
            b.kanaRevealButton.visibility = View.VISIBLE
            b.kanaValueText.visibility = View.GONE
        }

        val meaningText = detail?.meaning?.takeIf { it.isNotBlank() }
        val source = detail?.definitionSource ?: DefinitionSource.AUTO
        val chip = when {
            meaningText == null || meaningText == "—" -> null
            source == DefinitionSource.USER -> getString(R.string.chip_source_user)
            source == DefinitionSource.USER_DICT -> getString(R.string.chip_source_userdict)
            source == DefinitionSource.PICK -> getString(R.string.chip_source_pick)
            else -> getString(R.string.chip_source_auto)
        }
        b.definitionSourceChip.text = chip.orEmpty()
        b.definitionSourceChip.visibility = if (chip != null) View.VISIBLE else View.GONE
        val userVoice = source == DefinitionSource.USER || source == DefinitionSource.USER_DICT
        if (detail != null && (meaningText == null || meaningText == "—")) {
            b.meaningRevealButton.visibility = View.GONE
            b.meaningValueText.visibility = View.VISIBLE
            b.meaningValueText.text = "—"
        } else if (isMeaningRevealed || userVoice) {
            b.meaningRevealButton.visibility = View.GONE
            b.meaningValueText.visibility = View.VISIBLE
            b.meaningValueText.text = meaningText ?: "—"
        } else {
            b.meaningRevealButton.visibility = View.VISIBLE
            b.meaningValueText.visibility = View.GONE
        }
    }

    private fun showDefinitionEditorDialog() {
        val ctx = context ?: return
        val d = currentDetail ?: return
        val input = EditText(ctx).apply {
            setText(d.meaning.takeIf { it != "—" }.orEmpty())
            hint = getString(R.string.definition_edit_hint)
            minLines = 2
            maxLines = 6
            setSelection(text.length)
        }
        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.definition_edit_title)
            .setView(input)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                applyDefinitionEdit(input.text.toString())
            }
        if (!d.systemMeaning.isNullOrBlank()) {
            builder.setNeutralButton(R.string.revert_to_dictionary) { _, _ ->
                applyDefinitionEdit("")
            }
        }
        builder.show()
    }

    private fun applyDefinitionEdit(text: String) {
        val d = currentDetail ?: return
        ioExecutor.execute {
            val applied = miningRepository.setItemDefinition(d.languageTag, d.itemType, d.expression, text)
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                if (applied) {
                    isMeaningRevealed = true
                    loadDetail()
                    UndoUi.maybeShow(b.root, miningRepository) { loadDetail() }
                }
            }
        }
    }

    private fun showReadingEditorDialog() {
        val ctx = context ?: return
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord) return
        val input = EditText(ctx).apply {
            setText(d.kana.takeIf { it != "—" }.orEmpty())
            hint = getString(R.string.user_word_reading_hint)
            isSingleLine = true
            setSelection(text.length)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(ctx).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.user_word_reading_dialog_title)
            .setView(container)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                val reading = input.text.toString().trim().ifEmpty { null }
                ioExecutor.execute {
                    val updated = miningRepository.setUserWordReading(d.languageTag, d.expression, reading)
                    activity?.runOnUiThread {
                        if (!isAdded || _binding == null) return@runOnUiThread
                        if (updated) {
                            isKanaRevealed = true
                            loadDetail()
                        }
                    }
                }
            }
            .show()
    }

    private fun runReparseUserWord() {
        val b = _binding ?: return
        val uiCtx = context ?: return
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord || userDictBusy) return
        userDictBusy = true
        b.reparseUserWordButton.isEnabled = false
        b.unlinkedSentencesApplyButton.isEnabled = false
        Toast.makeText(uiCtx, R.string.user_word_reparsing, Toast.LENGTH_SHORT).show()
        val appCtx = uiCtx.applicationContext
        AppIo.pipeline.execute {
            val result = runCatching {
                MiningPipelineHolder.of(appCtx).saveUserWord(
                    languageTag = d.languageTag,
                    expression = d.expression,
                    readingKana = d.kana.takeIf { it.isNotBlank() && it != "—" },
                    meaning = d.meaning.takeIf { it != "—" }.orEmpty(),
                    notes = d.userNotes,
                    reparseMatches = true,
                )
            }
            activity?.runOnUiThread {
                userDictBusy = false
                val cur = _binding ?: return@runOnUiThread
                val c = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                cur.reparseUserWordButton.isEnabled = true
                cur.unlinkedSentencesApplyButton.isEnabled = true
                val summary = result.getOrNull()
                val msg = when {
                    summary == null -> getString(R.string.user_word_reparse_failed)
                    summary.matchedSentences == 0 -> getString(R.string.user_word_reparse_none)
                    summary.changedSentences == 0 -> getString(
                        R.string.user_word_reparse_unchanged,
                        summary.matchedSentences,
                    )
                    else -> getString(
                        R.string.user_word_reparse_done,
                        summary.changedSentences,
                        summary.addedOccurrences,
                        summary.removedOccurrences,
                    )
                }
                Toast.makeText(c, msg, Toast.LENGTH_LONG).show()
                loadDetail()
                if (summary != null && summary.hasCorpusChanges) {
                    UndoUi.maybeShow(cur.root, miningRepository) { loadDetail() }
                }
            }
        }
    }

    private fun confirmDeleteUserWord() {
        val uiCtx = context ?: return
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord || userDictBusy) return
        AlertDialog.Builder(uiCtx)
            .setTitle(R.string.user_word_delete_title)
            .setMessage(getString(R.string.user_word_delete_message) + "\n\n" + d.expression)
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.word_editor_delete) { _, _ ->
                userDictBusy = true
                ioExecutor.execute {
                    val removed = miningRepository.deleteUserWord(d.languageTag, d.expression)
                    activity?.runOnUiThread {
                        userDictBusy = false
                        val cur = _binding ?: return@runOnUiThread
                        val c = context ?: return@runOnUiThread
                        if (!isAdded) return@runOnUiThread
                        if (removed) {
                            Toast.makeText(c, R.string.user_word_saved, Toast.LENGTH_SHORT).show()
                            if (!d.hasExtractedItemRow) {
                                navigator?.pop()
                            } else {
                                loadDetail()
                                UndoUi.maybeShow(cur.root, miningRepository) { loadDetail() }
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun renderUserRows() {
        val b = _binding ?: return
        val d = currentDetail
        b.userNotesValueText.text = d?.userNotes?.takeIf { it.isNotBlank() } ?: "—"
        b.folderValueText.text = d?.folderName?.takeIf { it.isNotBlank() } ?: "—"
    }

    private fun showUserTextEditor(title: String, initial: String?, onSave: (String?) -> Unit) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            setText(initial.orEmpty())
            setSelection(initial?.length ?: 0)
            minLines = 3
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = FrameLayout(ctx).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                onSave(input.text.toString().trim().ifEmpty { null })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showFolderPicker() {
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
                        ioExecutor.execute {
                            miningRepository.moveItemToFolder(languageTag, itemType, expression, target)
                            activity?.runOnUiThread {
                                if (isAdded && _binding != null) loadDetail()
                            }
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private data class PickRow(val label: String, val headword: String, val reading: String)

    private fun showDefinitionPickDialog() {
        val d = currentDetail ?: return
        if (d.itemType == ItemType.GRAMMAR) return
        ioExecutor.execute {
            val rows: List<PickRow> = when (d.languageTag) {
                LanguageTag.JAPANESE -> dictionaryRepository.lookupJapaneseWords(d.expression)
                    .map {
                        PickRow(
                            "${it.headword} · ${it.reading}${if (it.isCommon) "  [常用]" else ""}\n" +
                                it.glosses.takeForPicker(),
                            it.headword,
                            it.reading,
                        )
                    }
                LanguageTag.CHINESE -> dictionaryRepository.lookupChineseWords(d.expression)
                    .map {
                        PickRow(
                            "${it.simplified}（${it.traditional}） · ${it.pinyin}\n" +
                                it.definitions.takeForPicker(),
                            it.simplified,
                            it.pinyin,
                        )
                    }
                LanguageTag.NA -> emptyList()
            }
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null || rows.isEmpty()) return@runOnUiThread
                val labels = (listOf(getString(R.string.meaning_pick_auto)) + rows.map { it.label }).toTypedArray()
                val checked = if (d.pickedHeadword != null && d.pickedReading != null) {
                    rows.indexOfFirst { it.headword == d.pickedHeadword && it.reading == d.pickedReading }
                        .let { if (it >= 0) it + 1 else 0 }
                } else {
                    0
                }
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.title_definition_pick)
                    .setSingleChoiceItems(labels, checked) { dialog, which ->
                        dialog.dismiss()
                        if (d.definitionSource == DefinitionSource.USER ||
                            d.definitionSource == DefinitionSource.USER_DICT
                        ) {
                            AlertDialog.Builder(ctx)
                                .setMessage(R.string.pick_over_user_confirm)
                                .setNegativeButton(R.string.btn_cancel, null)
                                .setPositiveButton(R.string.pick_over_user_ok) { _, _ -> applyDefinitionPick(d, rows, which) }
                                .show()
                        } else {
                            applyDefinitionPick(d, rows, which)
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private fun applyDefinitionPick(d: ExtractedItemDetail, rows: List<PickRow>, which: Int) {
        ioExecutor.execute {
            val applied = if (which == 0) {
                miningRepository.pickItemDefinition(d.languageTag, d.itemType, d.expression, null, null)
            } else {
                val r = rows[which - 1]
                miningRepository.pickItemDefinition(d.languageTag, d.itemType, d.expression, r.headword, r.reading)
            }
            if (applied) {
                activity?.runOnUiThread {
                    val b = _binding ?: return@runOnUiThread
                    if (!isAdded) return@runOnUiThread
                    isMeaningRevealed = true
                    loadDetail()
                    UndoUi.maybeShow(b.root, miningRepository) { loadDetail() }
                }
            }
        }
    }

    private fun String.takeForPicker(): String =
        if (length <= 90) this else substring(0, 90).trimEnd() + "…"

    private fun setActionButtonsEnabled(enabled: Boolean) {
        val b = _binding ?: return
        b.markSeenButton.isEnabled = enabled
        b.hideItemButton.isEnabled = enabled
        b.archiveItemButton.isEnabled = enabled
        b.folderActionButton.isEnabled = enabled
        b.overflowMenuButton.isEnabled = enabled
    }

    companion object {
        private const val MENU_REPARSE_USER_WORD = 1
        private const val MENU_DELETE_USER_WORD = 2
        private const val MENU_DELETE_OCCURRENCE = 3
        private const val ARG_OCCURRENCE_ID = "arg_occurrence_id"
        private const val ARG_LANGUAGE_TAG = "arg_language_tag"
        private const val ARG_ITEM_TYPE = "arg_item_type"
        private const val ARG_EXPRESSION = "arg_expression"
        private const val STATE_KANJI_REVEALED = "state_kanji_revealed"
        private const val STATE_KANA_REVEALED = "state_kana_revealed"
        private const val STATE_MEANING_REVEALED = "state_meaning_revealed"

        fun newInstance(
            occurrenceId: Long,
            languageTag: LanguageTag,
            itemType: ItemType,
            expression: String,
        ): WordGrammarDetailFragment = WordGrammarDetailFragment().apply {
            arguments = Bundle().apply {
                putLong(ARG_OCCURRENCE_ID, occurrenceId)
                putString(ARG_LANGUAGE_TAG, languageTag.name)
                putString(ARG_ITEM_TYPE, itemType.name)
                putString(ARG_EXPRESSION, expression)
            }
        }
    }
}
