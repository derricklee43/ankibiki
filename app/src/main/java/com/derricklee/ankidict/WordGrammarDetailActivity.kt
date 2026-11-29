package com.derricklee.ankidict

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityWordGrammarDetailBinding
import com.derricklee.ankidict.databinding.ItemMatchedSentenceBinding
import java.util.Collections

class WordGrammarDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWordGrammarDetailBinding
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

    // Sentence editing lives in the sentence view now (user UI tweak 2026-11-13).

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWordGrammarDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        occurrenceId = intent.getLongExtra(EXTRA_OCCURRENCE_ID, -1L)
        languageTag = intent.getStringExtra(EXTRA_LANGUAGE_TAG)
            ?.let { runCatching { LanguageTag.valueOf(it) }.getOrNull() }
            ?: LanguageTag.JAPANESE
        itemType = intent.getStringExtra(EXTRA_ITEM_TYPE)
            ?.let { runCatching { ItemType.valueOf(it) }.getOrNull() }
            ?: ItemType.WORD
        expression = intent.getStringExtra(EXTRA_EXPRESSION).orEmpty()

        miningRepository = MiningRepository(this)
        dictionaryRepository = DictionaryRepository(this)
        shinjitaiRepository = ShinjitaiRepository(this)
        hskRepository = HskRepository(this)
        idsRepository = IdsRepository(this)
        heisigRadicalRepository = HeisigRadicalRepository(
            idsRepository = idsRepository,
            dictionaryRepository = dictionaryRepository,
            ankiRepository = AnkiRepository(this),
        )
        ankiCardService = AnkiCardService(AnkiDroidAccountGateway(this))
        miningPipelineRunner = MiningPipelineRunner.createDefault(
            context = this,
            miningRepository = miningRepository,
            dictionaryRepository = dictionaryRepository,
            shinjitaiRepository = shinjitaiRepository,
            hskRepository = hskRepository,
            ankiMatchLookup = ankiCardService,
        )

        photosAdapter = PhotoThumbnailAdapter(horizontalStrip = true) { photo ->
            val allPhotoIds = currentDetail?.photos?.map { it.mediaStoreId }?.toLongArray()
            startActivity(
                PhotoDetailActivity.newIntent(
                    context = this,
                    mediaStoreId = photo.mediaStoreId,
                    contentUri = photo.contentUri,
                    dateAdded = photo.dateAdded,
                    photoIds = allPhotoIds,
                ),
            )
        }

        binding.matchingPhotosStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        binding.matchingPhotosStrip.adapter = photosAdapter

        val openMatchedSentence: (MatchedSentence) -> Unit = { matched ->
            val detail = currentDetail
            if (detail != null) {
                val anchorPhotoId = when {
                    // v15 U4 (superseded 2026-11-26): non-photo sentences are no longer
                    // text-only viewers - the mediaId extra below drives their
                    // chips/editor/delete; never anchor a video row to a photo.
                    matched.mediaKind != "photo" -> -1L
                    matched.photoId >= 0L -> matched.photoId
                    else -> detail.photos.firstOrNull()?.mediaStoreId ?: -1L
                }
                startActivity(
                    SentenceDetailActivity.newIntent(
                        context = this,
                        photoId = anchorPhotoId,
                        sentence = matched.sentence,
                        languageTag = detail.languageTag,
                        // media anchor (2026-11-26): powers chips/editor/delete for
                        // video-cue sentences and provenance for every media kind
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
                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}
                override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(recyclerView, viewHolder)
                    if (moved) {
                        moved = false
                        persistSentenceOrder(sentencesAdapter.currentSentences())
                    }
                }
            },
        )
        binding.sentencesRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.sentencesRecyclerView.adapter = sentencesAdapter
        sentenceTouchHelper.attachToRecyclerView(binding.sentencesRecyclerView)
        binding.unlinkedSentencesRecyclerView.layoutManager = LinearLayoutManager(this)
        binding.unlinkedSentencesRecyclerView.adapter = unlinkedSentencesAdapter

        binding.backButton.setOnClickListener { finish() }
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

        // v16 merged definition editor (docs/definition-model-design.md §3.2/§3.3):
        // the 意味 row is THE definition; the pencil writes user text (source USER,
        // mirror, revert target) or blank = revert to the stored dictionary value.
        // The old 定義 row is gone (layout visibility gone; user_definition keeps
        // exporting as the card_templates mirror).
        binding.meaningEditButton.setOnClickListener { showDefinitionEditorDialog() }
        binding.userNotesEditButton.setOnClickListener {
            showUserTextEditor(
                getString(R.string.user_notes_dialog_title),
                currentDetail?.userNotes,
            ) { text ->
                ioExecutor.execute {
                    miningRepository.setUserNotes(languageTag, itemType, expression, text)
                    runOnUiThread { loadDetail() }
                }
            }
        }
        binding.folderEditButton.setOnClickListener { showFolderPicker() }

        // v13 entry picks (user go 2026-11-23, docs/item-meaning-reselect-proposal.md):
        // re-select WHICH dictionary entry is this word's system definition. Grammar items
        // have no candidate list (single-entry catalog, §3.5) — button hidden.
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
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.occurrence_marked_seen_toast, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }

        binding.hideItemButton.setOnClickListener {
            setActionButtonsEnabled(false)
            ioExecutor.execute {
                miningRepository.hideItem(languageTag, itemType, expression)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.item_hidden_toast, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }

        binding.archiveItemButton.setOnClickListener {
            setActionButtonsEnabled(false)
            ioExecutor.execute {
                miningRepository.archiveItem(languageTag, itemType, expression)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.item_archived_toast, Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun showHeaderOverflowMenu(anchor: View) {
        val detail = currentDetail ?: return
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        val menu = popup.menu
        if (detail.isUserDictionaryWord) {
            menu.add(0, MENU_REPARSE_USER_WORD, 0, getString(R.string.user_word_reparse_action))
            val delUwTitle = android.text.SpannableString(getString(R.string.user_word_delete_action)).apply {
                setSpan(android.text.style.ForegroundColorSpan(0xFFD32F2F.toInt()), 0, length, 0)
            }
            menu.add(0, MENU_DELETE_USER_WORD, 1, delUwTitle)
        }
        if (occurrenceId >= 0L) {
            val delOccTitle = android.text.SpannableString(getString(R.string.btn_delete)).apply {
                setSpan(android.text.style.ForegroundColorSpan(0xFFD32F2F.toInt()), 0, length, 0)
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
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this, R.string.occurrence_deleted_toast, Toast.LENGTH_SHORT).show()
                finish()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        loadDetail()
        // undo delivery: a screen resumed behind this one may hold the newest memento offer.
        UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    /** Persists drag-and-drop sentence ordering on the word entity. */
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
            // undo delivery: a drag persisted a REORDER_SENTENCES memento; offer it here.
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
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
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                currentDetail = detail
                currentKanjiTrees = kanjiTrees
                if (detail == null) {
                    finish()
                    return@runOnUiThread
                }
                renderUserRows()

                photosAdapter.submitList(detail.photos)
                binding.matchingPhotosStrip.visibility =
                    if (detail.photos.isEmpty()) View.GONE else View.VISIBLE
                renderMediaSources(detail)

                binding.targetExpressionText.text = detail.expression
                updateRevealViews()

                binding.corpusFrequencyText.text =
                    getString(R.string.label_corpus_frequency, detail.formatFrequencyLine())

                renderActionVisibility(detail)
                populateMatchedSentences(detail)
                populateUnlinkedSentences(detail)
            }
        }
    }

    private fun renderActionVisibility(detail: ExtractedItemDetail) {
        val isUserWord = detail.isUserDictionaryWord
        val hasCorpusRow = detail.hasExtractedItemRow
        val hasOccurrence = occurrenceId >= 0L

        binding.kanaEditButton.visibility = if (isUserWord) View.VISIBLE else View.GONE
        binding.reparseUserWordButton.visibility = if (isUserWord) View.VISIBLE else View.GONE
        val hasOverflow = hasOccurrence || isUserWord
        binding.overflowMenuButton.visibility = if (hasOverflow) View.VISIBLE else View.GONE
        binding.folderRow.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        binding.meaningPickButton.visibility =
            if (detail.itemType != ItemType.GRAMMAR && hasCorpusRow) View.VISIBLE else View.GONE

        binding.markSeenButton.visibility = if (hasOccurrence) View.VISIBLE else View.GONE
        binding.hideItemButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        binding.archiveItemButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        binding.folderActionButton.visibility = if (hasCorpusRow) View.VISIBLE else View.GONE
        val showButtonsRow = hasOccurrence || hasCorpusRow
        binding.wordActionDivider.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
        binding.corpusActionRow.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
        binding.corpusActionRow.post { alignTargetWordWithFirstButton() }
    }

    private fun alignTargetWordWithFirstButton() {
        val density = resources.displayMetrics.density
        // Align visible arrow glyph left edge (x=4/24 inside drawable box) with the <hr> left edge.
        val backBtn = binding.backButton
        val dividerLeft = binding.wordActionDivider.left.takeIf { it > 0 } ?: (16 * density).toInt()
        val drawableBox = (backBtn.width - backBtn.paddingStart - backBtn.paddingEnd)
            .takeIf { it > 0 } ?: (32 * density).toInt()
        val arrowInset = backBtn.paddingStart + (drawableBox * 4f / 24f).toInt()
        val backLp = backBtn.layoutParams as? android.view.ViewGroup.MarginLayoutParams
        val targetBackMargin = (dividerLeft - arrowInset).coerceAtLeast(0)
        if (backLp != null && backLp.marginStart != targetBackMargin) {
            backLp.marginStart = targetBackMargin
            backBtn.layoutParams = backLp
        }
        val arrowVisualRight = dividerLeft + (drawableBox * 16f / 24f).toInt()
        val minTitleStart = arrowVisualRight + (10 * density).toInt()

        val row = binding.corpusActionRow
        val title = binding.targetExpressionText
        if (row.visibility != View.VISIBLE) {
            if (title.paddingStart != minTitleStart) {
                title.setPaddingRelative(minTitleStart, title.paddingTop, title.paddingEnd, title.paddingBottom)
            }
            return
        }
        val firstBtn = (0 until row.childCount)
            .map { row.getChildAt(it) }
            .firstOrNull { it.visibility == View.VISIBLE && it is android.widget.TextView && it.width > 0 }
            as? android.widget.TextView ?: return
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
        val unlinked = detail.unlinkedSentences
        if (unlinked.isEmpty()) {
            binding.unlinkedSentencesSection.visibility = View.GONE
            unlinkedSentencesAdapter.submitList(emptyList(), allowReorder = false)
        } else {
            binding.unlinkedSentencesSection.visibility = View.VISIBLE
            binding.unlinkedSentencesHeader.text =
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

    /** Stage-2 M2 (R4 / U3): renders grouped non-photo media sources (e.g. anime episodes). */
    private fun renderMediaSources(detail: ExtractedItemDetail) {
        val sources = detail.mediaSources
        binding.videoSourcesContainer.removeAllViews()
        if (sources.isEmpty()) {
            binding.videoSourcesSection.visibility = View.GONE
            return
        }
        binding.videoSourcesSection.visibility = View.VISIBLE
        val ripple = android.util.TypedValue().also {
            theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        }
        for (src in sources) {
            val row = android.widget.TextView(this).apply {
                text = getString(R.string.video_source_item, src.label, src.occurrenceCount)
                textSize = 13f
                setPadding(4, 10, 4, 10)
                setBackgroundResource(ripple.resourceId)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val firstMatch = detail.matchedSentences.firstOrNull { it.mediaId == src.mediaId }
                        ?: return@setOnClickListener
                    startActivity(
                        SentenceDetailActivity.newIntent(
                            context = this@WordGrammarDetailActivity,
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
            binding.videoSourcesContainer.addView(row)
        }
    }

    private fun updateRevealViews() {
        val detail = currentDetail

        if (isKanjiRevealed) {
            binding.kanjiRevealButton.visibility = View.GONE
            if (currentKanjiTrees.isNotEmpty()) {
                binding.kanjiValueText.visibility = View.GONE
                binding.kanjiDecompositionTree.visibility = View.VISIBLE
                binding.kanjiDecompositionTree.textSelectable = true
                binding.kanjiDecompositionTree.renderTrees(currentKanjiTrees) { clickedChar ->
                    startActivity(MainActivity.newLookupIntent(this, clickedChar))
                }
            } else {
                binding.kanjiDecompositionTree.visibility = View.GONE
                binding.kanjiValueText.visibility = View.VISIBLE
                binding.kanjiValueText.text = detail?.kanji?.ifBlank { "—" } ?: "—"
                TextLocales.apply(binding.kanjiValueText, languageTag)
            }
        } else {
            binding.kanjiRevealButton.visibility = View.VISIBLE
            binding.kanjiValueText.visibility = View.GONE
            binding.kanjiDecompositionTree.visibility = View.GONE
        }

        val userKanaDirect = detail?.isUserDictionaryWord == true
        if (isKanaRevealed || userKanaDirect) {
            binding.kanaRevealButton.visibility = View.GONE
            binding.kanaValueText.visibility = View.VISIBLE
            binding.kanaValueText.text = detail?.kana?.ifBlank { "—" } ?: "—"
            TextLocales.apply(binding.kanaValueText, languageTag)
        } else {
            binding.kanaRevealButton.visibility = View.VISIBLE
            binding.kanaValueText.visibility = View.GONE
        }

        val meaningText = detail?.meaning?.takeIf { it.isNotBlank() }
        // v16 merged definition row: source chip + reveal-gate follows the SOURCE
        // (E6a: user-authored text renders directly — the 表示 ceremony gates DICTIONARY
        // spoilers, not the user's own typing; USER_DICT too).
        val source = detail?.definitionSource ?: DefinitionSource.AUTO
        val chip = when {
            meaningText == null || meaningText == "—" -> null
            source == DefinitionSource.USER -> getString(R.string.chip_source_user)
            source == DefinitionSource.USER_DICT -> getString(R.string.chip_source_userdict)
            source == DefinitionSource.PICK -> getString(R.string.chip_source_pick)
            else -> getString(R.string.chip_source_auto)
        }
        binding.definitionSourceChip.text = chip.orEmpty()
        binding.definitionSourceChip.visibility = if (chip != null) View.VISIBLE else View.GONE
        val userVoice = source == DefinitionSource.USER || source == DefinitionSource.USER_DICT
        if (detail != null && (meaningText == null || meaningText == "—")) {
            binding.meaningRevealButton.visibility = View.GONE
            binding.meaningValueText.visibility = View.VISIBLE
            binding.meaningValueText.text = "—"
        } else if (isMeaningRevealed || userVoice) {
            binding.meaningRevealButton.visibility = View.GONE
            binding.meaningValueText.visibility = View.VISIBLE
            binding.meaningValueText.text = meaningText ?: "—"
        } else {
            binding.meaningRevealButton.visibility = View.VISIBLE
            binding.meaningValueText.visibility = View.GONE
        }
    }

    /** v16 merged definition editor (§3.2/§3.3): save user text -> USER voice;
     *  blank save (or 辞書に戻す) -> revert to the stored system_meaning. One undo. */
    private fun showDefinitionEditorDialog() {
        val d = currentDetail ?: return
        val input = android.widget.EditText(this).apply {
            setText(d.meaning.takeIf { it != "—" }.orEmpty())
            hint = getString(R.string.definition_edit_hint)
            minLines = 2
            maxLines = 6
            setSelection(text.length)
        }
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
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
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (applied) {
                    isMeaningRevealed = true
                    loadDetail()
                    UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
                }
            }
        }
    }

    private fun showReadingEditorDialog() {
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord) return
        val input = android.widget.EditText(this).apply {
            setText(d.kana.takeIf { it != "—" }.orEmpty())
            hint = getString(R.string.user_word_reading_hint)
            isSingleLine = true
            setSelection(text.length)
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.user_word_reading_dialog_title)
            .setView(container)
            .setNegativeButton(R.string.btn_cancel, null)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                val reading = input.text.toString().trim().ifEmpty { null }
                ioExecutor.execute {
                    val updated = miningRepository.setUserWordReading(d.languageTag, d.expression, reading)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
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
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord || userDictBusy) return
        userDictBusy = true
        binding.reparseUserWordButton.isEnabled = false
        binding.unlinkedSentencesApplyButton.isEnabled = false
        Toast.makeText(this, R.string.user_word_reparsing, Toast.LENGTH_SHORT).show()
        val appCtx = applicationContext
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
            runOnUiThread {
                userDictBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                binding.reparseUserWordButton.isEnabled = true
                binding.unlinkedSentencesApplyButton.isEnabled = true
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
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                loadDetail()
                if (summary != null && summary.hasCorpusChanges) {
                    UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
                }
            }
        }
    }

    private fun confirmDeleteUserWord() {
        val d = currentDetail ?: return
        if (!d.isUserDictionaryWord || userDictBusy) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.user_word_delete_title)
            .setMessage(getString(R.string.user_word_delete_message) + "\n\n" + d.expression)
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.word_editor_delete) { _, _ ->
                userDictBusy = true
                ioExecutor.execute {
                    val removed = miningRepository.deleteUserWord(d.languageTag, d.expression)
                    runOnUiThread {
                        userDictBusy = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (removed) {
                            Toast.makeText(this, R.string.user_word_saved, Toast.LENGTH_SHORT).show()
                            if (!d.hasExtractedItemRow) {
                                finish()
                            } else {
                                loadDetail()
                                UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
                            }
                        }
                    }
                }
            }
            .show()
    }

    // ---- v11 user rows (definition / notes / folder) ----

    private fun renderUserRows() {
        val d = currentDetail
        // v16: userDefinitionValueText row hidden (merged into the definition row);
        // the column keeps being mirrored for card_templates compatibility.
        binding.userNotesValueText.text = d?.userNotes?.takeIf { it.isNotBlank() } ?: "—"
        binding.folderValueText.text = d?.folderName?.takeIf { it.isNotBlank() } ?: "—"
    }

    /** Multiline text dialog for user_definition/user_notes; blank save clears the value. */
    private fun showUserTextEditor(title: String, initial: String?, onSave: (String?) -> Unit) {
        val input = android.widget.EditText(this).apply {
            setText(initial.orEmpty())
            setSelection(initial?.length ?: 0)
            minLines = 3
            maxLines = 6
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = android.widget.FrameLayout(this).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(
                input,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                onSave(input.text.toString().trim().ifEmpty { null })
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** 1:1 folder assignment (user answer 2026-11-15). Row 0 clears the assignment. */
    private fun showFolderPicker() {
        ioExecutor.execute {
            val folders = miningRepository.listWordFolders()
            val labels = (listOf(getString(R.string.folder_none)) + folders.map { it.name }).toTypedArray()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.folder_pick_title)
                    .setItems(labels) { _, which ->
                        val target: Long? = if (which == 0) null else folders[which - 1].id
                        ioExecutor.execute {
                            miningRepository.moveItemToFolder(languageTag, itemType, expression, target)
                            runOnUiThread { loadDetail() }
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    /** Pick dialog row (hoisted file-private so applyDefinitionPick takes it). */
    private data class PickRow(val label: String, val headword: String, val reading: String)

    /**
     * v13: candidate dialog for re-selecting the system definition. Candidates are the same
     * list the auto-heuristic saw, in the same order (is_common DESC / surname-demote), so
     * the user sees the ranking that produced the wrong pick. Row 0 resets to auto. One
     * undo step via pickItemDefinition's ITEM_MEANING_PICK memento.
     */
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
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (rows.isEmpty()) return@runOnUiThread
                val labels = (listOf(getString(R.string.meaning_pick_auto)) + rows.map { it.label }).toTypedArray()
                val checked = if (d.pickedHeadword != null && d.pickedReading != null) {
                    rows.indexOfFirst { it.headword == d.pickedHeadword && it.reading == d.pickedReading }
                        .let { if (it >= 0) it + 1 else 0 }
                } else {
                    0
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.title_definition_pick)
                    .setSingleChoiceItems(labels, checked) { dialog, which ->
                        dialog.dismiss()
                        // E4a + Option A: picking a dictionary candidate over a user-owned
                        // definition (USER or USER_DICT) replaces it behind an explicit confirm.
                        if (d.definitionSource == DefinitionSource.USER ||
                            d.definitionSource == DefinitionSource.USER_DICT
                        ) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                androidx.appcompat.app.AlertDialog.Builder(this)
                                    .setMessage(R.string.pick_over_user_confirm)
                                    .setNegativeButton(R.string.btn_cancel, null)
                                    .setPositiveButton(R.string.pick_over_user_ok) { _, _ -> applyDefinitionPick(d, rows, which) }
                                    .show()
                            }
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
            if (applied) runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                // Design §3.2: the dialog just showed the glosses — the row
                // reveals directly, no re-hide ceremony after a deliberate pick.
                isMeaningRevealed = true
                loadDetail()
                UndoUi.maybeShow(binding.root, miningRepository) { loadDetail() }
            }
        }
    }

    private fun String.takeForPicker(): String =
        if (length <= 90) this else substring(0, 90).trimEnd() + "…"

    private fun setActionButtonsEnabled(enabled: Boolean) {
        binding.markSeenButton.isEnabled = enabled
        binding.hideItemButton.isEnabled = enabled
        binding.archiveItemButton.isEnabled = enabled
        binding.folderActionButton.isEnabled = enabled
        binding.overflowMenuButton.isEnabled = enabled
    }

    companion object {
        private const val MENU_REPARSE_USER_WORD = 1
        private const val MENU_DELETE_USER_WORD = 2
        private const val MENU_DELETE_OCCURRENCE = 3
        private const val EXTRA_OCCURRENCE_ID = "extra_occurrence_id"
        private const val EXTRA_LANGUAGE_TAG = "extra_language_tag"
        private const val EXTRA_ITEM_TYPE = "extra_item_type"
        private const val EXTRA_EXPRESSION = "extra_expression"

        fun newIntent(
            context: Context,
            occurrenceId: Long,
            languageTag: LanguageTag,
            itemType: ItemType,
            expression: String,
        ): Intent = Intent(context, WordGrammarDetailActivity::class.java).apply {
            putExtra(EXTRA_OCCURRENCE_ID, occurrenceId)
            putExtra(EXTRA_LANGUAGE_TAG, languageTag.name)
            putExtra(EXTRA_ITEM_TYPE, itemType.name)
            putExtra(EXTRA_EXPRESSION, expression)
        }
    }
}
