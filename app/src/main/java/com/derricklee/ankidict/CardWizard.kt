package com.derricklee.ankidict

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.text.Html
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityCardPreviewBinding
import com.derricklee.ankidict.databinding.ActivityDeckPickerBinding
import com.derricklee.ankidict.databinding.ActivityFieldMappingBinding
import com.derricklee.ankidict.databinding.ItemCardMappingRowBinding
import com.derricklee.ankidict.databinding.ItemWizardNestedRowBinding
import com.derricklee.ankidict.databinding.ItemWizardRowBinding
import com.derricklee.ankidict.databinding.ItemWizardSectionRowBinding
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

private sealed interface Row {
    data class Deck(val info: AnkiRepository.AnkiDeckInfo) : Row
    data class CurrentModel(val info: AnkiRepository.AnkiModelInfo) : Row
    data class OtherToggle(val expanded: Boolean) : Row
    data class OtherModel(val info: AnkiRepository.AnkiModelInfo) : Row
}

/** Intent keys shared by the three wizard screens (docs/card-creation-wizard-plan.md). */
internal object WizardKeys {
    const val EXTRA_LANGUAGE_TAG = "wizard_language_tag"
    const val EXTRA_ITEM_TYPE = "wizard_item_type"
    const val EXTRA_EXPRESSION = "wizard_expression"
    const val EXTRA_DECK_ID = "wizard_deck_id"
    const val EXTRA_DECK_NAME = "wizard_deck_name"
    const val EXTRA_MODEL_ID = "wizard_model_id"
    const val EXTRA_MODEL_NAME = "wizard_model_name"
    const val EXTRA_DRAFT_JSON = "wizard_draft_json"
    const val EXTRA_ROWS_JSON = "wizard_rows_json"
    const val EXTRA_DUP_COUNT = "wizard_dup_count"
    const val EXTRA_TEMPLATE_ONLY = "wizard_template_only"
}

/**
 * Screen 0: choose destination deck AND card type explicitly every run (Q1).
 * Deck list from the provider (spike P2: empties included, counts shown);
 * model list with field names (spike P3/P4).
 */
class DeckPickerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityDeckPickerBinding
    private lateinit var ankiRepository: AnkiRepository
    private val ioExecutor = AppIo.io
    private var decks: List<AnkiRepository.AnkiDeckInfo> = emptyList()
    private var models: List<AnkiRepository.AnkiModelInfo> = emptyList()
    private var selectedDeck: Long? = null
    private var selectedModel: Long? = null
    private var currentModelId = -1L
    private var otherExpanded = false
    private lateinit var adapter: PickAdapter

    private val mappingLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            setResult(Activity.RESULT_OK)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDeckPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ankiRepository = AnkiRepository(this)

        binding.screenTitle.setText(R.string.wizard_deck_title)
        binding.stepHint.setText(R.string.wizard_deck_hint)
        binding.backButton.setOnClickListener { finish() }
        binding.pickList.layoutManager = LinearLayoutManager(this)
        adapter = PickAdapter()
        binding.pickList.adapter = adapter

        if (!ankiRepository.isAnkiDroidAvailable()) {
            binding.stepHint.setText(R.string.wizard_no_ankidroid)
            return
        }
        ioExecutor.execute {
            val d = runCatching { ankiRepository.listDecks() }.getOrDefault(emptyList())
            val m = runCatching { ankiRepository.listModels() }.getOrDefault(emptyList())
            val curModel = runCatching { ankiRepository.currentModelId() }.getOrDefault(-1L)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                decks = d
                models = m
                currentModelId = curModel
                adapter.rebuild()
            }
        }

        binding.continueButton.setOnClickListener {
            val did = selectedDeck ?: return@setOnClickListener
            val mid = selectedModel ?: return@setOnClickListener
            mappingLauncher.launch(
                Intent(this, FieldMappingActivity::class.java)
                    .putExtra(WizardKeys.EXTRA_LANGUAGE_TAG, intent.getStringExtra(WizardKeys.EXTRA_LANGUAGE_TAG))
                    .putExtra(WizardKeys.EXTRA_ITEM_TYPE, intent.getStringExtra(WizardKeys.EXTRA_ITEM_TYPE))
                    .putExtra(WizardKeys.EXTRA_EXPRESSION, intent.getStringExtra(WizardKeys.EXTRA_EXPRESSION))
                    .putExtra(WizardKeys.EXTRA_DECK_ID, did)
                    .putExtra(WizardKeys.EXTRA_DECK_NAME, decks.first { it.deckId == did }.name)
                    .putExtra(WizardKeys.EXTRA_MODEL_ID, mid)
                    .putExtra(WizardKeys.EXTRA_MODEL_NAME, models.first { it.modelId == mid }.name),
            )
        }
    }

    private fun updateContinue() {
        binding.continueButton.isEnabled = selectedDeck != null && selectedModel != null
    }

    /** Deck rows globally; card-type rows nest (indented, elevated bg) under the selected deck only. */
    private inner class PickAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var rows: List<Row> = emptyList()

        fun rebuild() {
            val out = mutableListOf<Row>()
            decks.forEach { deck ->
                out += Row.Deck(deck)
                if (deck.deckId != selectedDeck) return@forEach
                val current = models.firstOrNull { it.modelId == currentModelId }
                if (current != null) out += Row.CurrentModel(current)
                out += Row.OtherToggle(otherExpanded)
                if (otherExpanded) {
                    models.filter { it.modelId != currentModelId }.forEach { out += Row.OtherModel(it) }
                }
            }
            rows = out
            notifyDataSetChanged()
            updateContinue()
        }

        override fun getItemViewType(position: Int) = when (rows[position]) {
            is Row.Deck -> 0
            is Row.CurrentModel, is Row.OtherModel -> 1
            is Row.OtherToggle -> 2
        }

        override fun getItemCount() = rows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                0 -> DeckHolder(ItemWizardRowBinding.inflate(inflater, parent, false))
                1 -> ModelHolder(ItemWizardNestedRowBinding.inflate(inflater, parent, false))
                else -> SectionHolder(ItemWizardSectionRowBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Deck -> {
                    holder as DeckHolder
                    holder.b.rowTitle.text = row.info.name
                    holder.b.rowSubtitle.text = row.info.counts.joinToString("/")
                    holder.b.rowRadio.isChecked = row.info.deckId == selectedDeck
                    holder.b.root.setOnClickListener {
                        if (selectedDeck != row.info.deckId) {
                            selectedDeck = row.info.deckId
                            selectedModel = models.firstOrNull { it.modelId == currentModelId }?.modelId
                            otherExpanded = false
                        }
                        rebuild()
                    }
                }
                is Row.CurrentModel -> {
                    holder as ModelHolder
                    holder.b.rowTitle.text = row.info.name
                    holder.b.rowSubtitle.setText(R.string.wizard_last_used)
                    holder.b.rowRadio.isChecked = row.info.modelId == selectedModel
                    holder.b.root.setOnClickListener {
                        selectedModel = row.info.modelId
                        notifyDataSetChanged()
                        updateContinue()
                    }
                }
                is Row.OtherModel -> {
                    holder as ModelHolder
                    holder.b.rowTitle.text = row.info.name
                    holder.b.rowSubtitle.text = "${row.info.fieldNames.size} flds"
                    holder.b.rowRadio.isChecked = row.info.modelId == selectedModel
                    holder.b.root.setOnClickListener {
                        selectedModel = row.info.modelId
                        notifyDataSetChanged()
                        updateContinue()
                    }
                }
                is Row.OtherToggle -> {
                    holder as SectionHolder
                    holder.b.sectionTitle.setText(R.string.wizard_other_card_types)
                    holder.b.sectionChevron.rotation = if (row.expanded) 0f else -90f
                    holder.b.root.setOnClickListener {
                        otherExpanded = !otherExpanded
                        rebuild()
                    }
                }
            }
        }

        private inner class DeckHolder(val b: ItemWizardRowBinding) : RecyclerView.ViewHolder(b.root)
        private inner class ModelHolder(val b: ItemWizardNestedRowBinding) : RecyclerView.ViewHolder(b.root)
        private inner class SectionHolder(val b: ItemWizardSectionRowBinding) : RecyclerView.ViewHolder(b.root)
    }

    companion object {
        fun newIntent(
            context: Context,
            languageTag: LanguageTag,
            itemType: ItemType,
            expression: String,
        ): Intent = Intent(context, DeckPickerActivity::class.java)
            .putExtra(WizardKeys.EXTRA_LANGUAGE_TAG, languageTag.name)
            .putExtra(WizardKeys.EXTRA_ITEM_TYPE, itemType.name)
            .putExtra(WizardKeys.EXTRA_EXPRESSION, expression)
    }
}

/** Screen 1: field-mapping template configuration (bindings only, Q7/affix rules). */
class FieldMappingActivity : AppCompatActivity() {

    private data class SentenceOption(
        val sentence: String,
        val sentenceWords: List<String>,
        val photoUri: String?,
        val screenshotFilePath: String?,
        val audioFilePath: String?,
        val mediaId: Long,
        val canFetchVideoSlice: Boolean,
        val badge: String,
    )

    private lateinit var binding: ActivityFieldMappingBinding
    private lateinit var ankiRepository: AnkiRepository
    private lateinit var miningRepository: MiningRepository
    private val ioExecutor = AppIo.io

    private var deckId = -1L
    private var deckName = ""
    private var modelId = -1L
    private var modelName = ""
    private var fieldNames: List<String> = emptyList()
    private var sentenceOptions: List<SentenceOption> = emptyList()
    private var sentenceIndex = 0
    private var detail: ExtractedItemDetail? = null
    private var kanjiDecompositionJson: String = ""
    private var dupCount = 0
    private val rowBindingByOrd = mutableMapOf<Int, ItemCardMappingRowBinding>()

    // ephemeral per-visit state: label (null = unbound blank/custom), prefix, suffix
    data class RowState(var label: String? = null, var prefix: String = "", var suffix: String = "")
    private val state = mutableMapOf<Int, RowState>()

    private val previewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            setResult(Activity.RESULT_OK)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFieldMappingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ankiRepository = AnkiRepository(this)
        miningRepository = MiningRepository(this)

        deckId = intent.getLongExtra(WizardKeys.EXTRA_DECK_ID, -1L)
        deckName = intent.getStringExtra(WizardKeys.EXTRA_DECK_NAME).orEmpty()
        modelId = intent.getLongExtra(WizardKeys.EXTRA_MODEL_ID, -1L)
        modelName = intent.getStringExtra(WizardKeys.EXTRA_MODEL_NAME).orEmpty()

        binding.screenTitle.setText(R.string.wizard_mapping_title)
        binding.backButton.setOnClickListener { finish() }
        binding.targetContextText.text =
            getString(R.string.wizard_mapping_context, intent.getStringExtra(WizardKeys.EXTRA_EXPRESSION), deckName, modelName)

        val appCtx = applicationContext
        ioExecutor.execute {
            val tag = LanguageTag.valueOf(intent.getStringExtra(WizardKeys.EXTRA_LANGUAGE_TAG) ?: LanguageTag.JAPANESE.name)
            val type = ItemType.valueOf(intent.getStringExtra(WizardKeys.EXTRA_ITEM_TYPE) ?: ItemType.WORD.name)
            val expr = intent.getStringExtra(WizardKeys.EXTRA_EXPRESSION).orEmpty()
            val d = miningRepository.getItemDetail(tag, type, expr)
            val fields = runCatching { ankiRepository.fieldNames(modelId) }.getOrDefault(emptyList())
            val saved = miningRepository.loadCardTemplate(deckId, modelId)
            val dups = if (fields.isNotEmpty()) runCatching {
                ankiRepository.findDuplicateNotes(modelId, d?.expression ?: expr).size
            }.getOrDefault(0) else 0
            val options = d?.let { loadSentenceOptions(appCtx, it) }.orEmpty()
            val kanjiJson = if (d != null && d.kanji.isNotBlank()) {
                runCatching {
                    val repo = HeisigRadicalRepository(
                        idsRepository = IdsRepository(appCtx),
                        dictionaryRepository = DictionaryRepository(appCtx),
                        ankiRepository = ankiRepository,
                    )
                    KanjiDecompositionSerializer.toJson(repo.buildWordDecompositionTrees(d.kanji))
                }.getOrDefault("")
            } else ""
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                detail = d
                kanjiDecompositionJson = kanjiJson
                fieldNames = fields
                dupCount = dups
                sentenceOptions = options
                if (saved.isNotEmpty()) {
                    saved.forEach { s -> state[s.ordinal] = RowState(label = s.fieldLabel) }
                } else {
                    fields.forEachIndexed { ord, fieldName ->
                        ExportField.suggestLabelForAnkiField(fieldName)?.let { suggested ->
                            state[ord] = RowState(label = suggested)
                        }
                    }
                }
                buildSentenceDropdown()
                buildRows()
            }
        }

        val templateOnly = intent.getBooleanExtra(WizardKeys.EXTRA_TEMPLATE_ONLY, false)
        if (templateOnly) {
            binding.continueButton.visibility = View.GONE
            binding.saveTemplateButton.setText(R.string.btn_save_text)
        }
        binding.saveTemplateButton.setOnClickListener { finishToPreview(save = true) }
        binding.continueButton.setOnClickListener { finishToPreview(save = false) }
    }

    private fun loadSentenceOptions(appCtx: Context, d: ExtractedItemDetail): List<SentenceOption> {
        val uniqueMatches = LinkedHashMap<String, MatchedSentence>()
        for (m in d.matchedSentences) {
            if (m.sentence.isNotBlank() && m.sentence !in uniqueMatches) {
                uniqueMatches[m.sentence] = m
            }
        }
        if (uniqueMatches.isEmpty()) {
            for (s in d.sentences) {
                if (s.isNotBlank() && s !in uniqueMatches) {
                    uniqueMatches[s] = MatchedSentence(occurrenceId = -1L, photoId = -1L, sentence = s)
                }
            }
        }
        return uniqueMatches.values.take(10).map { m ->
            val words = when {
                m.mediaKind == "photo" && m.photoId >= 0L ->
                    miningRepository.getSentenceCandidates(m.photoId, m.sentence)
                        .filter { it.itemType == ItemType.WORD }.map { it.expression }.distinct()
                m.mediaId >= 0L ->
                    miningRepository.getSentenceCandidatesForMedia(m.mediaId, m.sentence)
                        .filter { it.itemType == ItemType.WORD }.map { it.expression }.distinct()
                else -> emptyList()
            }
            if (m.mediaKind == "photo") {
                val photoUri = d.photos.firstOrNull { it.mediaStoreId == m.photoId }?.contentUri
                    ?: d.photos.firstOrNull()?.contentUri
                SentenceOption(
                    sentence = m.sentence,
                    sentenceWords = words,
                    photoUri = photoUri,
                    screenshotFilePath = null,
                    audioFilePath = null,
                    mediaId = -1L,
                    canFetchVideoSlice = false,
                    badge = if (photoUri != null) "📷 " else "",
                )
            } else {
                val savedClip = if (m.mediaId >= 0L) {
                    miningRepository.getSavedVideoClip(m.mediaId, m.sentence)
                        ?.takeIf { it.hasValidFiles(appCtx) }
                } else null
                val cueCtx = if (m.mediaId >= 0L) {
                    miningRepository.findVideoCueContext(m.mediaId, m.sentence, -1L)
                } else null
                val cachedPair = if (savedClip != null) {
                    savedClip.imageFile(appCtx) to savedClip.audioFile(appCtx)
                } else if (cueCtx != null) {
                    val settings = miningRepository.stremioSettingsFor(cueCtx.videoId, cueCtx.baseId)
                    VideoSliceService.getCachedSlice(appCtx, cueCtx.docId, cueCtx.cue, settings)
                } else null
                val badge = when {
                    cachedPair != null -> "🎬 "
                    cueCtx != null -> "🎬⏳ "
                    else -> ""
                }
                SentenceOption(
                    sentence = m.sentence,
                    sentenceWords = words,
                    photoUri = null,
                    screenshotFilePath = cachedPair?.first?.absolutePath,
                    audioFilePath = cachedPair?.second?.absolutePath,
                    mediaId = m.mediaId,
                    canFetchVideoSlice = cueCtx != null,
                    badge = badge,
                )
            }
        }
    }

    private fun buildSentenceDropdown() {
        if (sentenceOptions.isEmpty()) {
            binding.sentenceDropdownButton.visibility = View.GONE
            return
        }
        updateSentenceButtonText()
        binding.sentenceDropdownButton.setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
            sentenceOptions.forEachIndexed { i, opt ->
                popup.menu.add(0, i, i, "${opt.badge}${i + 1}: ${opt.sentence.take(28)}")
            }
            popup.setOnMenuItemClickListener { item ->
                sentenceIndex = item.itemId
                updateSentenceButtonText()
                refreshResolvedValues()
                true
            }
            popup.show()
        }
    }

    private fun updateSentenceButtonText() {
        val opt = sentenceOptions.getOrNull(sentenceIndex) ?: return
        binding.sentenceDropdownButton.text = "${opt.badge}Sentence ${sentenceIndex + 1}: ${opt.sentence.take(24)}"
    }

    private fun currentDraft(): CardDraft? {
        val d = detail ?: return null
        val opt = sentenceOptions.getOrNull(sentenceIndex)
        val extras = sentenceOptions.withIndex()
            .filter { it.index != sentenceIndex }
            .take(2)
            .map { (_, o) ->
                SentenceMediaSlot(
                    sentence = o.sentence,
                    photoUri = o.photoUri,
                    screenshotFilePath = o.screenshotFilePath,
                    audioFilePath = o.audioFilePath,
                    mediaId = o.mediaId,
                    canFetchVideoSlice = o.canFetchVideoSlice,
                )
            }
        return if (opt != null) {
            CardDraft.of(
                detail = d,
                sentence = opt.sentence,
                sentenceWords = opt.sentenceWords,
                screenshotFilePath = opt.screenshotFilePath,
                audioFilePath = opt.audioFilePath,
                mediaId = opt.mediaId,
                canFetchVideoSlice = opt.canFetchVideoSlice,
                explicitPhotoUri = opt.photoUri,
                kanjiDecompositionJson = kanjiDecompositionJson,
                extraSentences = extras,
            )
        } else {
            CardDraft.of(
                detail = d,
                sentence = "",
                sentenceWords = emptyList(),
                kanjiDecompositionJson = kanjiDecompositionJson,
            )
        }
    }

    private fun buildRows() {
        rowBindingByOrd.clear()
        binding.mappingRows.removeAllViews()
        val draft = currentDraft()
        for ((ord, name) in fieldNames.withIndex()) {
            val row = ItemCardMappingRowBinding.inflate(layoutInflater, binding.mappingRows, false)
            row.ankiFieldLabel.text = name
            val st = state.getOrPut(ord) { RowState() }
            applyLabel(row, st, draft)
            row.mappingDropdownButton.setOnClickListener { anchor -> showFieldMenu(anchor, row, st) }
            row.prefixInput.afterTextChanged { st.prefix = it.orEmpty() }
            row.suffixInput.afterTextChanged { st.suffix = it.orEmpty() }
            rowBindingByOrd[ord] = row
            binding.mappingRows.addView(row.root)
        }
    }

    private fun applyLabel(row: ItemCardMappingRowBinding, st: RowState, draft: CardDraft?) {
        row.mappingDropdownButton.text = st.label ?: getString(R.string.wizard_blank_custom)
        if (st.label == null) {
            row.composeRow.visibility = View.GONE
            return
        }
        row.composeRow.visibility = View.VISIBLE
        val field = ExportField.fromLabel(st.label)
        val slot = field?.mediaSlotIndex?.let { draft?.slot(it) }
        val previewLabel = when {
            field == ExportField.KANJI_DECOMPOSITION ->
                if (!draft?.kanjiDecompositionJson.isNullOrBlank()) "kanji tree ready" else "no kanji"
            field != null && field.isPhotoField -> when {
                slot == null -> getString(R.string.wizard_screenshot_none)
                !slot.screenshotFilePath.isNullOrBlank() || !slot.photoUri.isNullOrBlank() ->
                    getString(R.string.wizard_screenshot_ready)
                slot.canFetchVideoSlice -> getString(R.string.wizard_screenshot_will_fetch)
                else -> getString(R.string.wizard_screenshot_none)
            }
            field != null && field.isAudioField -> when {
                slot == null -> getString(R.string.wizard_audio_none)
                !slot.audioFilePath.isNullOrBlank() -> getString(R.string.wizard_audio_ready)
                slot.canFetchVideoSlice -> getString(R.string.wizard_audio_will_fetch)
                else -> getString(R.string.wizard_audio_none)
            }
            else -> resolved(st.label, draft)
        }
        row.resolvedValue.text = "{$previewLabel}"
    }

    private fun resolved(label: String?, draft: CardDraft?): String {
        val field = ExportField.fromLabel(label ?: return "")
        val values = draft?.let { DraftAdapter.resolve(it) } ?: emptyMap()
        return field?.let { values[it] }.orEmpty()
    }

    private fun refreshResolvedValues() {
        val draft = currentDraft()
        state.forEach { (ord, st) ->
            rowBindingByOrd[ord]?.let { row -> applyLabel(row, st, draft) }
        }
    }

    private fun showFieldMenu(anchor: View, row: ItemCardMappingRowBinding, st: RowState) {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        ExportField.labels.forEachIndexed { i, label -> popup.menu.add(0, i, i, label) }
        val blankId = ExportField.labels.size
        popup.menu.add(0, blankId, blankId, getString(R.string.wizard_blank_custom))
        popup.setOnMenuItemClickListener { item ->
            st.label = if (item.itemId == blankId) null else ExportField.labels[item.itemId]
            applyLabel(row, st, currentDraft())
            true
        }
        popup.show()
    }

    private fun finishToPreview(save: Boolean) {
        val draft = currentDraft() ?: run {
            Toast.makeText(this, R.string.wizard_no_sentence_available, Toast.LENGTH_LONG).show()
            return
        }
        val rows = JSONArray()
        for (ord in fieldNames.indices) {
            val st = state[ord] ?: RowState()
            rows.put(
                JSONObject().put("ord", ord).put("field", st.label ?: JSONObject.NULL)
                    .put("prefix", st.prefix).put("suffix", st.suffix),
            )
        }
        if (save) {
            val mappings = fieldNames.indices.map { CardTemplateMapping(it, state[it]?.label) }
            runCatching { miningRepository.saveCardTemplate(deckId, modelId, mappings) }
                .onFailure {
                    Toast.makeText(this, getString(R.string.wizard_template_save_failed, it.message), Toast.LENGTH_LONG).show()
                    return
                }
            if (intent.getBooleanExtra(WizardKeys.EXTRA_TEMPLATE_ONLY, false)) {
                setResult(Activity.RESULT_OK)
                finish()
                return
            }
        }
        previewLauncher.launch(
            Intent(this, CardPreviewActivity::class.java)
                .putExtra(WizardKeys.EXTRA_LANGUAGE_TAG, intent.getStringExtra(WizardKeys.EXTRA_LANGUAGE_TAG))
                .putExtra(WizardKeys.EXTRA_ITEM_TYPE, intent.getStringExtra(WizardKeys.EXTRA_ITEM_TYPE))
                .putExtra(WizardKeys.EXTRA_EXPRESSION, intent.getStringExtra(WizardKeys.EXTRA_EXPRESSION))
                .putExtra(WizardKeys.EXTRA_DECK_ID, deckId)
                .putExtra(WizardKeys.EXTRA_DECK_NAME, deckName)
                .putExtra(WizardKeys.EXTRA_MODEL_ID, modelId)
                .putExtra(WizardKeys.EXTRA_MODEL_NAME, modelName)
                .putExtra(WizardKeys.EXTRA_DRAFT_JSON, draft.toJson())
                .putExtra(WizardKeys.EXTRA_ROWS_JSON, rows.toString())
                .putExtra(WizardKeys.EXTRA_DUP_COUNT, dupCount),
        )
    }

    override fun onDestroy() {
        miningRepository.close()
        super.onDestroy()
    }
}

/** Screen 2: composed fields + attached media preview + rendered card preview + confirmed write. */
class CardPreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCardPreviewBinding
    private lateinit var ankiRepository: AnkiRepository
    private lateinit var miningRepository: MiningRepository
    private val ioExecutor = AppIo.io
    private var writing = false
    private var previewBitmap: Bitmap? = null
    private var mediaPlayer: MediaPlayer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCardPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ankiRepository = AnkiRepository(this)
        miningRepository = MiningRepository(this)

        val deckId = intent.getLongExtra(WizardKeys.EXTRA_DECK_ID, -1L)
        val deckName = intent.getStringExtra(WizardKeys.EXTRA_DECK_NAME).orEmpty()
        val modelId = intent.getLongExtra(WizardKeys.EXTRA_MODEL_ID, -1L)
        val draft = CardDraft.fromJson(intent.getStringExtra(WizardKeys.EXTRA_DRAFT_JSON).orEmpty())
        val rows = parseRows(intent.getStringExtra(WizardKeys.EXTRA_ROWS_JSON))
        val dupCount = intent.getIntExtra(WizardKeys.EXTRA_DUP_COUNT, 0)

        binding.screenTitle.setText(R.string.wizard_preview_title)
        binding.backButton.setOnClickListener { finish() }
        binding.cancelButton.setOnClickListener { finish() }

        val mappedPhotoSlots = mappedSlots(rows) { it.isPhotoField }
        val mappedAudioSlots = mappedSlots(rows) { it.isAudioField }
        val photoMapped = 0 in mappedPhotoSlots
        val audioMapped = 0 in mappedAudioSlots

        val warnings = mutableListOf<String>()
        if (dupCount > 0) warnings += getString(R.string.wizard_duplicate_warning, dupCount)
        if (photoMapped && draft != null && !draft.hasScreenshotSource) {
            warnings += getString(R.string.wizard_photo_unavailable)
        }
        if (audioMapped && draft != null && !draft.hasAudioSource) {
            warnings += getString(R.string.wizard_audio_unavailable)
        }
        if (warnings.isNotEmpty()) {
            binding.warningsText.text = warnings.joinToString("\n")
            binding.warningsText.visibility = View.VISIBLE
        }

        if (draft != null) {
            val anyPendingVideoFetch = (mappedPhotoSlots + mappedAudioSlots).any { idx ->
                val slot = draft.slot(idx) ?: return@any false
                slot.canFetchVideoSlice && (
                    (idx in mappedPhotoSlots && slot.screenshotFilePath.isNullOrBlank() && slot.photoUri.isNullOrBlank()) ||
                        (idx in mappedAudioSlots && slot.audioFilePath.isNullOrBlank())
                    )
            }
            bindMediaPreview(draft, photoMapped, audioMapped, anyPendingVideoFetch)
        }

        val resolved = draft?.let { DraftAdapter.resolve(it) } ?: emptyMap()
        val previewFields = composeFieldsForPreview(rows, resolved, draft)
        val fieldNames = ankiRepository.fieldNames(modelId)
        for (i in 0 until rows.length()) {
            val label = fieldNames.getOrNull(i)
                ?: rows.optJSONObject(i)?.let { "field " + it.getInt("ord") } ?: "field $i"
            addLabeledField(binding.fieldsContainer, label, previewFields.getOrElse(i) { "" })
        }

        ioExecutor.execute {
            val preview = ankiRepository.previewNewNote(modelId, previewFields)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (preview.isNullOrEmpty()) {
                    addLabeledField(binding.previewContainer, "", getString(R.string.wizard_preview_unavailable))
                } else {
                    preview.forEach { (cardName, qa) ->
                        addLabeledField(binding.previewContainer, cardName, qa["q"].orEmpty())
                        addLabeledField(binding.previewContainer, "→", qa["a"].orEmpty())
                    }
                }
            }
        }

        binding.confirmCreateButton.setOnClickListener {
            if (writing || draft == null) return@setOnClickListener
            writing = true
            stopAudioPreview()
            binding.confirmCreateButton.isEnabled = false
            val appCtx = applicationContext
            ioExecutor.execute {
                val outcome = runCatching {
                    val finalFields = composeFieldsWithImportedMedia(
                        appCtx = appCtx,
                        rows = rows,
                        resolved = resolved,
                        draft = draft,
                        mappedPhotoSlots = mappedPhotoSlots,
                        mappedAudioSlots = mappedAudioSlots,
                    )
                    ankiRepository.createNote(modelId, deckId, finalFields, setOf("ankibiki"))
                        ?.also { noteId ->
                            val readback = ankiRepository.readNoteFields(noteId)
                            require(readback != null) { "readback failed" }
                            val tag = LanguageTag.valueOf(draft.languageTag)
                            val type = ItemType.valueOf(draft.itemType)
                            miningRepository.updateExtractedItemAnkiMatch(
                                tag, type, draft.expression,
                                AnkiCardMatch(AnkiDroidAccountGateway.DEFAULT_ACCOUNT_ID, deckId, deckName, noteId),
                            )
                            AnkiMediaExporter.pruneStagingDir(appCtx)
                        } ?: error("AnkiDroid did not create the note")
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    outcome.fold(
                        onSuccess = {
                            Toast.makeText(this, R.string.wizard_created_linked, Toast.LENGTH_LONG).show()
                            setResult(Activity.RESULT_OK)
                            finish()
                        },
                        onFailure = { e ->
                            writing = false
                            binding.confirmCreateButton.isEnabled = true
                            binding.confirmCreateButton.setText(R.string.wizard_confirm_create)
                            Toast.makeText(this, getString(R.string.wizard_create_failed, e.message), Toast.LENGTH_LONG).show()
                        },
                    )
                }
            }
        }
    }

    private fun bindMediaPreview(
        draft: CardDraft,
        photoMapped: Boolean,
        audioMapped: Boolean,
        willFetchVideo: Boolean,
    ) {
        val showLocalScreenshot = photoMapped &&
            (!draft.screenshotFilePath.isNullOrBlank() || !draft.photoUri.isNullOrBlank())
        val showLocalAudio = audioMapped && !draft.audioFilePath.isNullOrBlank()
        if (!showLocalScreenshot && !showLocalAudio && !willFetchVideo) return

        binding.mediaPreviewSection.visibility = View.VISIBLE
        if (willFetchVideo) {
            binding.mediaPreviewNote.setText(R.string.wizard_media_will_fetch_note)
            binding.mediaPreviewNote.visibility = View.VISIBLE
        }
        if (showLocalScreenshot) {
            val appCtx = applicationContext
            ioExecutor.execute {
                val bmp = runCatching {
                    val path = draft.screenshotFilePath
                    if (!path.isNullOrBlank()) {
                        BitmapFactory.decodeFile(path)
                    } else {
                        val uri = Uri.parse(draft.photoUri)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        appCtx.contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, bounds)
                        }
                        val opts = BitmapFactory.Options().apply {
                            inSampleSize = AnkiMediaExporter.computeInSampleSize(bounds.outWidth, bounds.outHeight, 800)
                        }
                        appCtx.contentResolver.openInputStream(uri)?.use {
                            BitmapFactory.decodeStream(it, null, opts)
                        }
                    }
                }.getOrNull()
                runOnUiThread {
                    if (isFinishing || isDestroyed) {
                        bmp?.recycle()
                        return@runOnUiThread
                    }
                    if (bmp != null) {
                        previewBitmap?.recycle()
                        previewBitmap = bmp
                        binding.screenshotPreviewImage.setImageBitmap(bmp)
                        binding.screenshotPreviewImage.visibility = View.VISIBLE
                    }
                }
            }
        }
        if (showLocalAudio) {
            val audioFile = File(draft.audioFilePath!!)
            if (audioFile.isFile && audioFile.length() > 0L) {
                binding.audioPreviewButton.visibility = View.VISIBLE
                binding.audioPreviewButton.setOnClickListener {
                    if (mediaPlayer != null) {
                        stopAudioPreview()
                    } else {
                        startAudioPreview(audioFile)
                    }
                }
            }
        }
    }

    private fun startAudioPreview(audioFile: File) {
        stopAudioPreview()
        runCatching {
            val mp = MediaPlayer()
            mp.setDataSource(audioFile.absolutePath)
            mp.setOnCompletionListener { stopAudioPreview() }
            mp.setOnErrorListener { _, _, _ ->
                stopAudioPreview()
                true
            }
            mp.prepare()
            mp.start()
            mediaPlayer = mp
            binding.audioPreviewButton.setText(R.string.wizard_stop_audio_preview)
        }.onFailure {
            stopAudioPreview()
        }
    }

    private fun stopAudioPreview() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        if (::binding.isInitialized) {
            binding.audioPreviewButton.setText(R.string.wizard_play_audio_preview)
        }
    }

    private fun mappedSlots(rows: JSONArray, predicate: (ExportField) -> Boolean): Set<Int> {
        val out = linkedSetOf<Int>()
        for (i in 0 until rows.length()) {
            val o = rows.optJSONObject(i) ?: continue
            if (o.isNull("field")) continue
            val field = ExportField.fromLabel(o.optString("field")) ?: continue
            if (predicate(field)) {
                field.mediaSlotIndex?.let { out += it }
            }
        }
        return out
    }

    private fun parseRows(json: String?): JSONArray =
        runCatching { JSONArray(json ?: "[]") }.getOrDefault(JSONArray())

    private fun composeFieldsForPreview(
        rows: JSONArray,
        resolved: Map<ExportField, String>,
        draft: CardDraft?,
    ): List<String> =
        (0 until rows.length()).map { ord ->
            val o = rows.optJSONObject(ord) ?: return@map ""
            val label = if (o.isNull("field")) null else o.getString("field")
            val field = ExportField.fromLabel(label) ?: return@map ""
            val prefix = o.optString("prefix")
            val suffix = o.optString("suffix")
            val slotIdx = field.mediaSlotIndex
            val slot = slotIdx?.let { draft?.slot(it) }
            when {
                field == ExportField.KANJI_DECOMPOSITION ->
                    if (!draft?.kanjiDecompositionJson.isNullOrBlank()) {
                        DraftAdapter.compose("[kanji decomposition]", prefix, suffix)
                    } else ""
                field.isPhotoField -> if (slot?.hasScreenshotSource == true) {
                    DraftAdapter.compose("[screenshot ${(slotIdx ?: 0) + 1}]", prefix, suffix)
                } else ""
                field.isAudioField -> if (slot?.hasAudioSource == true) {
                    DraftAdapter.compose("[audio ${(slotIdx ?: 0) + 1}]", prefix, suffix)
                } else ""
                else -> DraftAdapter.compose(resolved[field].orEmpty(), prefix, suffix)
            }
        }

    /**
     * Resolves, stages (downscaled WebP for gallery photos; on-demand slice for video cues), and
     * imports mapped screenshot/audio files for slots 1–3 into AnkiDroid's `collection.media`.
     */
    private fun composeFieldsWithImportedMedia(
        appCtx: Context,
        rows: JSONArray,
        resolved: Map<ExportField, String>,
        draft: CardDraft,
        mappedPhotoSlots: Set<Int>,
        mappedAudioSlots: Set<Int>,
    ): List<String> {
        val importedImagesBySlot = mutableMapOf<Int, String>()
        val importedAudioBySlot = mutableMapOf<Int, String>()
        val allNeededSlots = (mappedPhotoSlots + mappedAudioSlots).sorted()

        for (slotIdx in allNeededSlots) {
            val slot = draft.slot(slotIdx) ?: continue
            val needPhoto = slotIdx in mappedPhotoSlots
            val needAudio = slotIdx in mappedAudioSlots

            var screenshotFile = slot.screenshotFilePath?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }
            var audioFile = slot.audioFilePath?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L }

            val needsVideoFetch = slot.mediaId >= 0L && slot.canFetchVideoSlice && (
                (needPhoto && screenshotFile == null && slot.photoUri.isNullOrBlank()) ||
                    (needAudio && audioFile == null)
                )
            if (needsVideoFetch) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        binding.confirmCreateButton.setText(R.string.wizard_fetching_media)
                    }
                }
                val cueCtx = miningRepository.findVideoCueContext(slot.mediaId, slot.sentence, -1L)
                if (cueCtx != null) {
                    val settings = miningRepository.stremioSettingsFor(cueCtx.videoId, cueCtx.baseId)
                    val sliceResult = runCatching {
                        VideoSliceService.sliceOrLoad(
                            context = appCtx,
                            repo = miningRepository,
                            prefs = StremioPrefs(appCtx),
                            ctx = cueCtx,
                            settings = settings,
                        )
                    }.getOrNull()
                    if (sliceResult != null) {
                        if (screenshotFile == null) screenshotFile = sliceResult.imageFile
                        if (audioFile == null) audioFile = sliceResult.audioFile
                    }
                }
            }

            if (needPhoto || needAudio) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        binding.confirmCreateButton.setText(R.string.wizard_importing_media)
                    }
                }
            }

            if (needPhoto) {
                val baseName = AnkiMediaExporter.preferredBaseName(
                    "ankibiki_img${slotIdx + 1}", draft.expression, slot.sentence,
                )
                val fileToImport = screenshotFile
                    ?: slot.photoUri?.let { AnkiMediaExporter.stagePhotoAsWebp(appCtx, it, baseName) }
                fileToImport?.let {
                    AnkiMediaExporter.importFileToAnki(
                        context = appCtx,
                        ankiRepository = ankiRepository,
                        file = it,
                        preferredName = baseName,
                        mediaKind = AnkiMediaExporter.MEDIA_KIND_IMAGE,
                    )
                }?.let { importedImagesBySlot[slotIdx] = it }
            }

            if (needAudio && audioFile != null) {
                val baseName = AnkiMediaExporter.preferredBaseName(
                    "ankibiki_aud${slotIdx + 1}", draft.expression, slot.sentence,
                )
                AnkiMediaExporter.importFileToAnki(
                    context = appCtx,
                    ankiRepository = ankiRepository,
                    file = audioFile,
                    preferredName = baseName,
                    mediaKind = AnkiMediaExporter.MEDIA_KIND_AUDIO,
                )?.let { importedAudioBySlot[slotIdx] = it }
            }
        }

        return (0 until rows.length()).map { i ->
            val o = rows.optJSONObject(i) ?: return@map ""
            val label = if (o.isNull("field")) null else o.getString("field")
            val field = ExportField.fromLabel(label) ?: return@map ""
            val prefix = o.optString("prefix")
            val suffix = o.optString("suffix")
            val slotIdx = field.mediaSlotIndex
            when {
                field.isPhotoField -> slotIdx?.let { importedImagesBySlot[it] }
                    ?.let { DraftAdapter.compose(it, prefix, suffix) }.orEmpty()
                field.isAudioField -> slotIdx?.let { importedAudioBySlot[it] }
                    ?.let { DraftAdapter.compose(it, prefix, suffix) }.orEmpty()
                else -> DraftAdapter.compose(resolved[field].orEmpty(), prefix, suffix)
            }
        }
    }

    private fun addLabeledField(container: ViewGroup, label: String, htmlValue: String) {
        val tv = TextView(this)
        tv.setTextIsSelectable(true)
        tv.textSize = 14f
        tv.setPadding(0, 6, 0, 6)
        val prefix = if (label.isNotEmpty()) "$label: " else ""
        tv.text = if (htmlValue.contains('<')) Html.fromHtml(prefix + htmlValue, Html.FROM_HTML_MODE_LEGACY)
        else "$prefix$htmlValue"
        container.addView(tv)
    }

    override fun onPause() {
        stopAudioPreview()
        super.onPause()
    }

    override fun onDestroy() {
        stopAudioPreview()
        previewBitmap?.recycle()
        previewBitmap = null
        miningRepository.close()
        super.onDestroy()
    }
}

/** tiny TextView watcher helper (kept local to the wizard). */
internal fun android.widget.EditText.afterTextChanged(fn: (String?) -> Unit) {
    addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) = fn(s?.toString())
    })
}
