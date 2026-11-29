package com.derricklee.ankidict

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.derricklee.ankidict.databinding.ActivitySentenceDetailBinding
import com.derricklee.ankidict.databinding.ItemSentenceChipBinding
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import java.io.File

/**
 * Single sentence view Fragment hosted inside a [TabHostFragment] back stack.
 */
class SentenceDetailFragment : Fragment() {

    private var _binding: ActivitySentenceDetailBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private val ioExecutor = AppIo.io

    private var photoId = -1L
    private var mediaId = -1L
    private var cueId = -1L
    private var sentence = ""
    private var languageTag = LanguageTag.JAPANESE
    private var focusExpression: String? = null
    private var focusItemType: ItemType = ItemType.WORD
    private var focusOccurrenceId: Long = -1L
    private var fromWordDetail: Boolean = false
    private var focusActionBusy = false
    private var editorBusy = false
    private var deleteBusy = false
    private var sliceBusy = false
    private var videoCueCtx: VideoCueContext? = null
    private var currentVideoImageFile: File? = null
    private var currentVideoAudioFile: File? = null
    private var currentVideoBitmap: Bitmap? = null
    private var savedVideoClip: SavedVideoClip? = null
    private var currentSliceOffsetMs: Int = 0
    private var currentSliceAudioTrack: Int? = null
    private var mediaPlayer: MediaPlayer? = null
    private val editorRows = mutableListOf<EditorRow>()
    private var runner: MiningPipelineRunner? = null

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    private class EditorRow(
        val originalType: ItemType?,
        val originalExpression: String?,
        val input: EditText,
        val view: View,
    )

    private val textEditorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val newSentence = result.data?.getStringExtra(TextEditorActivity.RESULT_TEXT)
            ?: return@registerForActivityResult
        val reprocessWords = result.data
            ?.getBooleanExtra(TextEditorActivity.RESULT_REPROCESS_WORDS, true) ?: true
        amendSentence(newSentence, reprocessWords)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val args = arguments
        photoId = args?.getLong(ARG_PHOTO_ID, -1L) ?: -1L
        mediaId = args?.getLong(ARG_MEDIA_ID, -1L) ?: -1L
        cueId = args?.getLong(ARG_CUE_ID, -1L) ?: -1L
        sentence = savedInstanceState?.getString(STATE_SENTENCE) ?: args?.getString(ARG_SENTENCE).orEmpty()
        languageTag = runCatching {
            LanguageTag.valueOf(args?.getString(ARG_LANGUAGE_TAG) ?: LanguageTag.JAPANESE.name)
        }.getOrDefault(LanguageTag.JAPANESE)
        focusExpression = args?.getString(ARG_FOCUS_EXPRESSION)?.takeIf { it.isNotBlank() }
        focusItemType = args?.getString(ARG_FOCUS_ITEM_TYPE)
            ?.let { runCatching { ItemType.valueOf(it) }.getOrNull() }
            ?: ItemType.WORD
        focusOccurrenceId = args?.getLong(ARG_FOCUS_OCCURRENCE_ID, -1L) ?: -1L
        fromWordDetail = args?.getBoolean(ARG_FROM_WORD_DETAIL, false) ?: false

        miningRepository = MiningRepository(requireContext())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivitySentenceDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.backButton.setOnClickListener { navigator?.pop() }
        setupFocusWordChrome()
        binding.sentenceText.text = sentence
        TextLocales.apply(binding.sentenceText, languageTag)
        loadProvenance()

        if (mediaId >= 0L) {
            binding.deleteSentenceButton.visibility = View.VISIBLE
            binding.deleteSentenceButton.setOnClickListener { confirmDeleteSentence() }
        }

        if (photoId >= 0L) {
            binding.amendSentenceButton.visibility = View.VISIBLE
            binding.amendSentenceButton.setOnClickListener {
                textEditorLauncher.launch(
                    TextEditorActivity.newSentenceIntent(
                        context = requireContext(),
                        sentence = sentence,
                        confirmTitle = getString(R.string.amend_sentence_dialog_title),
                    ),
                )
            }
        }
        if (photoId >= 0L || mediaId >= 0L) {
            binding.wordEditorAddButton.setOnClickListener { addEditorRow(null, null, "") }
            binding.wordEditorCancelButton.setOnClickListener { closeEditor() }
            binding.wordEditorSaveButton.setOnClickListener { saveEditor() }
        }

        binding.loadVideoMediaButton.setOnClickListener { fetchVideoSlice(forceRefresh = false) }
        binding.playVideoAudioButton.setOnClickListener { toggleVideoAudio() }
        binding.saveVideoClipButton.setOnClickListener { toggleSaveVideoClip() }
        binding.adjustVideoMediaButton.setOnClickListener { showVideoAdjustDialog() }
        binding.contextLinesButton.setOnClickListener { openSentenceContext() }

        loadPhoto()
        loadVideoMediaState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_SENTENCE, sentence)
    }

    override fun onResume() {
        super.onResume()
        loadParsedWords()
        loadFocusWordState()
        _binding?.let { b ->
            UndoUi.maybeShow(b.root, miningRepository) {
                loadParsedWords()
                loadFocusWordState()
            }
        }
    }

    override fun onPause() {
        stopVideoAudio()
        super.onPause()
    }

    override fun onStop() {
        stopVideoAudio()
        super.onStop()
    }

    override fun onDestroyView() {
        stopVideoAudio()
        currentVideoBitmap?.recycle()
        currentVideoBitmap = null
        editorRows.clear()
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        stopVideoAudio()
        currentVideoBitmap?.recycle()
        currentVideoBitmap = null
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun setupFocusWordChrome() {
        val expr = focusExpression ?: return
        val density = resources.displayMetrics.density
        val surfaceHigh = MaterialColors.getColor(
            binding.focusWordActionBar,
            com.google.android.material.R.attr.colorSurfaceContainerHigh,
            0xFFF0E6E9.toInt(),
        )
        binding.focusWordActionBar.setBackgroundColor(surfaceHigh)
        binding.focusWordActionBar.elevation = 10f * density
        binding.focusWordBottomBorder.visibility = View.VISIBLE
        binding.focusWordHeaderRow.setPaddingRelative(
            0,
            (20 * density).toInt(),
            0,
            (16 * density).toInt(),
        )

        binding.focusWordTitle.visibility = View.VISIBLE
        binding.focusWordTitle.text = expr
        TextLocales.apply(binding.focusWordTitle, languageTag)
        binding.focusWordTitle.setOnClickListener {
            if (fromWordDetail) {
                navigator?.pop()
            } else {
                navigator?.push(
                    WordGrammarDetailFragment.newInstance(
                        occurrenceId = focusOccurrenceId,
                        languageTag = languageTag,
                        itemType = focusItemType,
                        expression = expr,
                    ),
                )
            }
        }

        binding.focusWordDivider.visibility = View.VISIBLE
        binding.focusWordButtonsRow.visibility = View.VISIBLE
        binding.focusMarkSeenButton.visibility =
            if (focusOccurrenceId >= 0L) View.VISIBLE else View.GONE

        binding.focusMarkSeenButton.setOnClickListener {
            if (focusActionBusy || focusOccurrenceId < 0L) return@setOnClickListener
            setFocusActionsEnabled(false)
            ioExecutor.execute {
                miningRepository.markOccurrenceSeen(focusOccurrenceId)
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(ctx, R.string.occurrence_marked_seen_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }
        binding.focusHideButton.setOnClickListener {
            if (focusActionBusy) return@setOnClickListener
            setFocusActionsEnabled(false)
            ioExecutor.execute {
                miningRepository.hideItem(languageTag, focusItemType, expr)
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(ctx, R.string.item_hidden_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }
        binding.focusArchiveButton.setOnClickListener {
            if (focusActionBusy) return@setOnClickListener
            setFocusActionsEnabled(false)
            ioExecutor.execute {
                miningRepository.archiveItem(languageTag, focusItemType, expr)
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    Toast.makeText(ctx, R.string.item_archived_toast, Toast.LENGTH_SHORT).show()
                    navigator?.pop()
                }
            }
        }
        binding.focusFolderButton.setOnClickListener {
            if (!focusActionBusy) showFocusFolderPicker(expr)
        }
        binding.focusWordButtonsRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            alignFocusTitleWithFirstButton()
        }
    }

    private fun alignFocusTitleWithFirstButton() {
        val b = _binding ?: return
        val density = resources.displayMetrics.density
        val backBtn = b.backButton
        val dividerLeft = b.focusWordDivider.left.takeIf { it > 0 } ?: (16 * density).toInt()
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

        val row = b.focusWordButtonsRow
        val title = b.focusWordTitle
        if (row.visibility != View.VISIBLE) {
            if (title.paddingStart != minTitleStart) {
                title.setPaddingRelative(minTitleStart, title.paddingTop, title.paddingEnd, title.paddingBottom)
            }
            return
        }
        val firstBtn = (0 until row.childCount)
            .map { row.getChildAt(it) }
            .firstOrNull { it.visibility == View.VISIBLE && it is TextView && it.width > 0 } as? TextView
            ?: return
        val textWidth = firstBtn.paint.measureText(firstBtn.text.toString())
        val textLeft = (firstBtn.left + (firstBtn.width - textWidth) / 2f).toInt()
        val targetTitleStart = textLeft.coerceAtLeast(minTitleStart)
        if (title.paddingStart != targetTitleStart) {
            title.setPaddingRelative(targetTitleStart, title.paddingTop, title.paddingEnd, title.paddingBottom)
        }
    }

    private fun setFocusActionsEnabled(enabled: Boolean) {
        focusActionBusy = !enabled
        val b = _binding ?: return
        b.focusMarkSeenButton.isEnabled = enabled
        b.focusHideButton.isEnabled = enabled
        b.focusArchiveButton.isEnabled = enabled
        b.focusFolderButton.isEnabled = enabled
    }

    private fun loadFocusWordState() {
        val expr = focusExpression ?: return
        ioExecutor.execute {
            val hasItem = miningRepository.hasExtractedItem(languageTag, focusItemType, expr)
            val occState = if (focusOccurrenceId >= 0L) {
                runCatching {
                    miningRepository.readableDatabase.rawQuery(
                        "SELECT state FROM item_occurrences WHERE id = ?",
                        arrayOf(focusOccurrenceId.toString()),
                    ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
                }.getOrNull()
            } else {
                null
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                val showOccAck = focusOccurrenceId >= 0L && occState != null
                b.focusMarkSeenButton.visibility = if (showOccAck) View.VISIBLE else View.GONE
                if (showOccAck) {
                    val isUnseen = occState == OccurrenceState.UNSEEN.name
                    b.focusMarkSeenButton.isEnabled = isUnseen && !focusActionBusy
                    b.focusMarkSeenButton.alpha = if (isUnseen) 1.0f else 0.45f
                }
                b.focusHideButton.visibility = if (hasItem) View.VISIBLE else View.GONE
                b.focusArchiveButton.visibility = if (hasItem) View.VISIBLE else View.GONE
                b.focusFolderButton.visibility = if (hasItem) View.VISIBLE else View.GONE
                val showButtonsRow = showOccAck || hasItem
                b.focusWordDivider.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
                b.focusWordButtonsRow.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
                b.focusWordActionBar.visibility = View.VISIBLE
                b.focusWordButtonsRow.post { alignFocusTitleWithFirstButton() }
            }
        }
    }

    private fun showFocusFolderPicker(expr: String) {
        ioExecutor.execute {
            val folders = miningRepository.listWordFolders()
            val labels = (listOf(getString(R.string.folder_none)) + folders.map { it.name }).toTypedArray()
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.folder_pick_title)
                    .setItems(labels) { _, which ->
                        val chosen = if (which == 0) null else folders[which - 1]
                        setFocusActionsEnabled(false)
                        ioExecutor.execute {
                            miningRepository.moveItemToFolder(
                                languageTag, focusItemType, expr, chosen?.id,
                            )
                            activity?.runOnUiThread {
                                setFocusActionsEnabled(true)
                                val c = context ?: return@runOnUiThread
                                if (!isAdded || _binding == null) return@runOnUiThread
                                val msg = chosen?.name ?: getString(R.string.folder_none)
                                Toast.makeText(c, msg, Toast.LENGTH_SHORT).show()
                                if (chosen != null && chosen.skipInbox && focusOccurrenceId >= 0L && !fromWordDetail) {
                                    navigator?.pop()
                                } else {
                                    loadFocusWordState()
                                    loadParsedWords()
                                }
                            }
                        }
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
                    .show()
            }
        }
    }

    private fun amendSentence(newSentence: String, reprocessWords: Boolean) {
        val oldSentence = sentence
        val trimmed = newSentence.trim()
        if (trimmed.isEmpty() || photoId < 0L) return
        ioExecutor.execute {
            val summary = pipelineRunner().reprocessAmendedSentence(
                photoId = photoId,
                oldSentence = oldSentence,
                newSentence = trimmed,
                reprocessWords = reprocessWords,
            )
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                sentence = trimmed
                b.sentenceText.text = trimmed
                val message = if (summary.wordsReprocessed) {
                    getString(
                        R.string.reprocess_sentence_toast,
                        summary.keptCandidates, summary.addedCandidates, summary.removedCandidates,
                    ) + if (summary.mergedDuplicates > 0) {
                        getString(R.string.reprocess_sentence_merged_note, summary.mergedDuplicates)
                    } else {
                        ""
                    }
                } else {
                    getString(R.string.text_saved_toast)
                }
                Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                loadParsedWords()
                UndoUi.maybeShow(b.root, miningRepository) { loadParsedWords() }
            }
        }
    }

    private fun loadParsedWords() {
        if (photoId < 0L && mediaId < 0L) return
        ioExecutor.execute {
            val candidates = if (photoId >= 0L) {
                miningRepository.getSentenceCandidates(photoId, sentence)
            } else {
                miningRepository.getSentenceCandidatesForMedia(mediaId, sentence)
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                b.wordChipGroup.removeAllViews()
                val surfaceColor = resolveThemeColor(com.google.android.material.R.attr.colorSurface)
                val surfaceDimColor = resolveThemeColor(com.google.android.material.R.attr.colorSurfaceDim)
                val onSurfaceVariantColor = resolveThemeColor(com.google.android.material.R.attr.colorOnSurfaceVariant)
                val secondaryContainerColor = resolveThemeColor(com.google.android.material.R.attr.colorSecondaryContainer)
                val onSecondaryContainerColor = resolveThemeColor(com.google.android.material.R.attr.colorOnSecondaryContainer)
                val outlineVariantColor = resolveThemeColor(com.google.android.material.R.attr.colorOutlineVariant)
                val primaryColor = resolvePrimaryColor()
                val density = resources.displayMetrics.density

                val orderedCandidates = if (focusExpression != null) {
                    candidates.sortedByDescending {
                        it.expression == focusExpression && it.itemType == focusItemType
                    }
                } else {
                    candidates
                }

                for (candidate in orderedCandidates) {
                    val chipBinding = ItemSentenceChipBinding.inflate(
                        layoutInflater, b.wordChipGroup, false,
                    )
                    val chip: Chip = chipBinding.root
                    chip.text = candidate.expression
                    when (candidate.visibility) {
                        ItemVisibility.ACTIVE -> {
                            chip.chipBackgroundColor = ColorStateList.valueOf(secondaryContainerColor)
                            chip.setTextColor(onSecondaryContainerColor)
                            chip.chipStrokeWidth = 0f
                            chip.elevation = 4f
                        }
                        ItemVisibility.HIDDEN -> {
                            chip.chipBackgroundColor = ColorStateList.valueOf(surfaceColor)
                            chip.setTextColor(onSurfaceVariantColor)
                            chip.chipStrokeColor = ColorStateList.valueOf(outlineVariantColor)
                            chip.chipStrokeWidth = 1f * density
                        }
                        ItemVisibility.ARCHIVED -> {
                            chip.chipBackgroundColor = ColorStateList.valueOf(surfaceDimColor)
                            chip.setTextColor(onSurfaceVariantColor)
                            chip.chipStrokeColor = ColorStateList.valueOf(outlineVariantColor)
                            chip.chipStrokeWidth = 1f * density
                            chip.alpha = 0.45f
                        }
                    }
                    val isFocused = candidate.expression == focusExpression &&
                        candidate.itemType == focusItemType
                    if (isFocused) {
                        chip.chipStrokeColor = ColorStateList.valueOf(primaryColor)
                        chip.chipStrokeWidth = 2f * density
                    }
                    chip.setOnClickListener {
                        if (isFocused && fromWordDetail) {
                            navigator?.pop()
                        } else {
                            navigator?.push(
                                WordGrammarDetailFragment.newInstance(
                                    occurrenceId = candidate.occurrenceId,
                                    languageTag = languageTag,
                                    itemType = candidate.itemType,
                                    expression = candidate.expression,
                                ),
                            )
                        }
                    }
                    b.wordChipGroup.addView(chip)
                }

                val editorChipBinding = ItemSentenceChipBinding.inflate(
                    layoutInflater, b.wordChipGroup, false,
                )
                val editorChip: Chip = editorChipBinding.root
                editorChip.text = getString(R.string.word_editor_edit)
                val primary = resolvePrimaryColor()
                editorChip.setTextColor(primary)
                editorChip.chipStrokeColor = ColorStateList.valueOf(primary)
                editorChip.setOnClickListener { if (!editorBusy) openEditor() }
                b.wordChipGroup.addView(editorChip)
            }
        }
    }

    // ---- word editor ----

    private fun openEditor() {
        if (editorBusy) return
        editorBusy = true
        ioExecutor.execute {
            val candidates = if (photoId >= 0L) {
                miningRepository.getSentenceCandidates(photoId, sentence)
            } else {
                miningRepository.getSentenceCandidatesForMedia(mediaId, sentence)
            }
            activity?.runOnUiThread {
                editorBusy = false
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                b.wordEditorRows.removeAllViews()
                editorRows.clear()
                for (candidate in candidates) {
                    addEditorRow(candidate.itemType, candidate.expression, candidate.expression)
                }
                b.wordChipGroup.visibility = View.GONE
                b.wordEditorContainer.visibility = View.VISIBLE
            }
        }
    }

    private fun addEditorRow(type: ItemType?, originalExpression: String?, initialText: String) {
        val ctx = context ?: return
        val b = _binding ?: return
        val rowInput = EditText(ctx).apply {
            setText(initialText)
            hint = getString(R.string.word_editor_add_hint)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val rowView = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6, 0, 6)
        }
        val deleteButton = MaterialButton(
            ctx, null,
            com.google.android.material.R.style.Widget_Material3_Button_TextButton,
        ).apply {
            text = getString(R.string.word_editor_delete)
            setOnClickListener {
                val row = editorRows.firstOrNull { it.view === rowView } ?: return@setOnClickListener
                editorRows.remove(row)
                _binding?.wordEditorRows?.removeView(rowView)
            }
        }
        rowView.addView(rowInput)
        rowView.addView(deleteButton)
        b.wordEditorRows.addView(rowView)
        editorRows.add(EditorRow(type, originalExpression, rowInput, rowView))
    }

    private fun closeEditor() {
        val b = _binding ?: return
        b.wordEditorContainer.visibility = View.GONE
        b.wordChipGroup.visibility = View.VISIBLE
        b.wordEditorRows.removeAllViews()
        editorRows.clear()
    }

    private fun saveEditor() {
        if (editorBusy) return
        editorBusy = true
        val rows = editorRows.map {
            MiningPipelineRunner.WordEditorRow(it.originalType, it.originalExpression, it.input.text.toString())
        }
        ioExecutor.execute {
            val result = runCatching {
                if (photoId >= 0L) {
                    pipelineRunner().saveSentenceWords(photoId, sentence, rows)
                } else {
                    pipelineRunner().saveSentenceWordsForMedia(mediaId, languageTag, sentence, rows)
                }
            }
            activity?.runOnUiThread {
                editorBusy = false
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                result.fold(
                    onSuccess = { changes ->
                        closeEditor()
                        Toast.makeText(ctx, getString(R.string.word_editor_saved, changes), Toast.LENGTH_SHORT).show()
                        loadParsedWords()
                        UndoUi.maybeShow(b.root, miningRepository) { loadParsedWords() }
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            ctx,
                            getString(R.string.wizard_create_failed, error.message ?: "?"),
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                )
            }
        }
    }

    private fun loadProvenance() {
        if (mediaId < 0L) return
        ioExecutor.execute {
            val pro = runCatching { miningRepository.getSentenceProvenance(mediaId) }.getOrNull()
            val line = pro?.let {
                VideoSourceLabel.display(it.seriesName, it.episodeLabel, it.episodeTitle)
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                if (line != null) {
                    b.provenanceLine.text = line
                    b.provenanceLine.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun confirmDeleteSentence() {
        val ctx = context ?: return
        if (deleteBusy || mediaId < 0L) return
        AlertDialog.Builder(ctx)
            .setTitle(R.string.sentence_delete_confirm_title)
            .setMessage(getString(R.string.sentence_delete_confirm_message, sentence.take(80)))
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.word_editor_delete) { _, _ -> deleteSentence() }
            .show()
    }

    private fun deleteSentence() {
        if (deleteBusy || mediaId < 0L) return
        deleteBusy = true
        ioExecutor.execute {
            val result = runCatching { pipelineRunner().deleteSentence(mediaId, sentence) }
            activity?.runOnUiThread {
                deleteBusy = false
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                result.fold(
                    onSuccess = {
                        Toast.makeText(ctx, R.string.sentence_deleted, Toast.LENGTH_SHORT).show()
                        navigator?.pop()
                    },
                    onFailure = { error ->
                        Toast.makeText(
                            ctx,
                            getString(R.string.wizard_create_failed, error.message ?: "?"),
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                )
            }
        }
    }

    private fun pipelineRunner(): MiningPipelineRunner = runner ?: MiningPipelineRunner.createDefault(
        context = requireContext().applicationContext,
        miningRepository = miningRepository,
        dictionaryRepository = DictionaryRepository(requireContext().applicationContext),
        shinjitaiRepository = ShinjitaiRepository(requireContext().applicationContext),
        hskRepository = HskRepository(requireContext().applicationContext),
    ).also { runner = it }

    private fun loadPhoto() {
        if (photoId < 0L) return
        val appCtx = context?.applicationContext ?: return
        ioExecutor.execute {
            val photo = miningRepository.getPhoto(photoId)
            val bitmap = photo?.let {
                runCatching {
                    PhotoThumbnailCache.decodeFullResolutionOriented(appCtx, it.contentUri)
                }.getOrNull()
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || photo == null) return@runOnUiThread
                if (bitmap != null) {
                    b.photoImage.setImageBitmap(bitmap)
                    b.photoImage.visibility = View.VISIBLE
                    b.photoImage.setOnClickListener {
                        navigator?.push(
                            PhotoDetailFragment.newInstance(
                                mediaStoreId = photo.mediaStoreId,
                                contentUri = photo.contentUri,
                                dateAdded = photo.dateAdded,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun resolvePrimaryColor(): Int =
        resolveThemeColor(com.google.android.material.R.attr.colorPrimary)

    private fun resolveThemeColor(attr: Int): Int {
        val ctx = requireContext()
        val tv = TypedValue()
        ctx.theme.resolveAttribute(attr, tv, true)
        return if (tv.resourceId != 0) {
            ContextCompat.getColor(ctx, tv.resourceId)
        } else {
            tv.data
        }
    }

    // ---- Video screenshot + audio preview, permanent save & adjust ----

    private fun loadVideoMediaState() {
        if (photoId >= 0L || mediaId < 0L) return
        val appCtx = context?.applicationContext ?: return
        ioExecutor.execute {
            val saved = miningRepository.getSavedVideoClip(mediaId, sentence)
                ?.takeIf { it.hasValidFiles(appCtx) }
            val ctx = miningRepository.findVideoCueContext(mediaId, sentence, cueId)
            val settings = ctx?.let { miningRepository.stremioSettingsFor(it.videoId, it.baseId) }
            val mediaPair: Pair<File, File>? = if (saved != null) {
                saved.imageFile(appCtx) to saved.audioFile(appCtx)
            } else if (ctx != null && settings != null) {
                VideoSliceService.getCachedSlice(appCtx, ctx.docId, ctx.cue, settings)
            } else {
                null
            }
            val bmp = mediaPair?.first?.let { runCatching { BitmapFactory.decodeFile(it.absolutePath) }.getOrNull() }
            activity?.runOnUiThread {
                val b = _binding
                if (!isAdded || b == null) {
                    bmp?.recycle()
                    return@runOnUiThread
                }
                videoCueCtx = ctx
                savedVideoClip = saved
                currentSliceOffsetMs = saved?.offsetMs ?: settings?.offsetMs ?: 0
                currentSliceAudioTrack = saved?.audioTrack ?: settings?.audioTrack
                b.contextLinesButton.visibility = if (ctx != null) View.VISIBLE else View.GONE
                if (saved == null && ctx == null) {
                    bmp?.recycle()
                    return@runOnUiThread
                }
                b.videoMediaControls.visibility = View.VISIBLE
                if (mediaPair != null && bmp != null) {
                    applyVideoSliceVisuals(
                        bmp = bmp,
                        imageFile = mediaPair.first,
                        audioFile = mediaPair.second,
                        isSaved = saved != null,
                        canAdjust = ctx != null,
                    )
                } else {
                    bmp?.recycle()
                    b.loadVideoMediaButton.visibility = View.VISIBLE
                    b.playVideoAudioButton.visibility = View.GONE
                    b.saveVideoClipButton.visibility = View.GONE
                    b.adjustVideoMediaButton.visibility = View.GONE
                }
            }
        }
    }

    private fun openSentenceContext() {
        val ctx = videoCueCtx ?: return
        val b = _binding ?: return
        navigator?.push(
            SentenceContextFragment.newInstance(
                mediaId = mediaId,
                docId = ctx.docId,
                videoId = ctx.videoId,
                baseId = ctx.baseId,
                sentence = sentence,
                languageTag = languageTag,
                cueId = cueId,
                provenanceLabel = b.provenanceLine.text?.toString().orEmpty(),
            ),
        )
    }

    private fun fetchVideoSlice(forceRefresh: Boolean) {
        val ctx = videoCueCtx ?: return
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        if (sliceBusy) return
        sliceBusy = true
        stopVideoAudio()
        b.loadVideoMediaButton.isEnabled = false
        b.playVideoAudioButton.isEnabled = false
        b.saveVideoClipButton.isEnabled = false
        b.adjustVideoMediaButton.isEnabled = false
        b.videoMediaStatusText.visibility = View.VISIBLE
        b.videoMediaStatusText.text = getString(R.string.video_slice_load)

        val wasSaved = savedVideoClip != null
        val provenance = b.provenanceLine.text?.toString().orEmpty()
        AppIo.media.execute {
            val result = runCatching {
                val repo = MiningRepository(appCtx)
                try {
                    val settings = repo.stremioSettingsFor(ctx.videoId, ctx.baseId)
                    val res = VideoSliceService.sliceOrLoad(
                        context = appCtx,
                        repo = repo,
                        prefs = StremioPrefs(appCtx),
                        ctx = ctx,
                        settings = settings,
                        forceRefresh = forceRefresh,
                        onStatus = { status ->
                            activity?.runOnUiThread {
                                if (isAdded) {
                                    _binding?.videoMediaStatusText?.text = status
                                }
                            }
                        },
                    )
                    val updatedSaved = if (wasSaved) {
                        repo.saveVideoClip(
                            context = appCtx,
                            mediaId = mediaId,
                            sentence = sentence,
                            docId = ctx.docId,
                            videoId = ctx.videoId,
                            startMs = ctx.cue.startMs,
                            endMs = ctx.cue.endMs,
                            offsetMs = settings.offsetMs,
                            audioTrack = settings.audioTrack,
                            languageTag = languageTag,
                            provenanceLabel = provenance,
                            srcImage = res.imageFile,
                            srcAudio = res.audioFile,
                        )
                    } else {
                        null
                    }
                    val imgFile = updatedSaved?.imageFile(appCtx) ?: res.imageFile
                    val audFile = updatedSaved?.audioFile(appCtx) ?: res.audioFile
                    val bmp = BitmapFactory.decodeFile(imgFile.absolutePath)
                        ?: throw IllegalStateException("could not decode extracted WebP")
                    Triple(Pair(imgFile, audFile), Pair(settings, updatedSaved), bmp)
                } finally {
                    repo.close()
                }
            }
            activity?.runOnUiThread {
                sliceBusy = false
                val curBinding = _binding
                if (!isAdded || curBinding == null) {
                    result.getOrNull()?.third?.recycle()
                    return@runOnUiThread
                }
                curBinding.loadVideoMediaButton.isEnabled = true
                curBinding.playVideoAudioButton.isEnabled = true
                curBinding.saveVideoClipButton.isEnabled = true
                curBinding.adjustVideoMediaButton.isEnabled = true
                result.fold(
                    onSuccess = { (files, meta, bmp) ->
                        val (settings, updatedSaved) = meta
                        currentSliceOffsetMs = settings.offsetMs
                        currentSliceAudioTrack = settings.audioTrack
                        if (updatedSaved != null) savedVideoClip = updatedSaved
                        applyVideoSliceVisuals(
                            bmp = bmp,
                            imageFile = files.first,
                            audioFile = files.second,
                            isSaved = savedVideoClip != null,
                            canAdjust = true,
                        )
                        curBinding.videoMediaStatusText.visibility = View.GONE
                    },
                    onFailure = { err ->
                        curBinding.videoMediaStatusText.visibility = View.VISIBLE
                        curBinding.videoMediaStatusText.text =
                            getString(R.string.video_slice_failed, err.message ?: err.javaClass.simpleName)
                    },
                )
            }
        }
    }

    private fun applyVideoSliceVisuals(
        bmp: Bitmap,
        imageFile: File,
        audioFile: File,
        isSaved: Boolean,
        canAdjust: Boolean,
    ) {
        val b = _binding ?: return
        currentVideoBitmap?.recycle()
        currentVideoBitmap = bmp
        currentVideoImageFile = imageFile
        currentVideoAudioFile = audioFile
        b.photoImage.setImageBitmap(bmp)
        b.photoImage.isClickable = false
        b.photoImage.isFocusable = false
        b.photoImage.setOnClickListener(null)
        b.photoImage.visibility = View.VISIBLE
        b.loadVideoMediaButton.visibility = View.GONE
        b.playVideoAudioButton.visibility = View.VISIBLE
        b.playVideoAudioButton.text = getString(R.string.video_slice_play)
        b.saveVideoClipButton.visibility = View.VISIBLE
        b.saveVideoClipButton.text = getString(
            if (isSaved) R.string.video_slice_saved else R.string.video_slice_save,
        )
        b.adjustVideoMediaButton.visibility = if (canAdjust) View.VISIBLE else View.GONE
    }

    private fun toggleSaveVideoClip() {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        if (sliceBusy || mediaId < 0L) return
        val existing = savedVideoClip
        b.saveVideoClipButton.isEnabled = false
        if (existing != null) {
            stopVideoAudio()
            val ctx = videoCueCtx
            ioExecutor.execute {
                val removed = runCatching {
                    miningRepository.deleteSavedVideoClip(appCtx, mediaId, sentence)
                }.getOrDefault(false)
                val fallbackCache = ctx?.let {
                    val settings = miningRepository.stremioSettingsFor(it.videoId, it.baseId)
                    VideoSliceService.getCachedSlice(appCtx, it.docId, it.cue, settings)
                }
                activity?.runOnUiThread {
                    val cur = _binding ?: return@runOnUiThread
                    val uiCtx = context ?: return@runOnUiThread
                    if (!isAdded) return@runOnUiThread
                    cur.saveVideoClipButton.isEnabled = true
                    if (removed) {
                        savedVideoClip = null
                        Toast.makeText(uiCtx, R.string.video_slice_unsaved_toast, Toast.LENGTH_SHORT).show()
                        if (fallbackCache != null) {
                            currentVideoImageFile = fallbackCache.first
                            currentVideoAudioFile = fallbackCache.second
                            cur.saveVideoClipButton.text = getString(R.string.video_slice_save)
                        } else {
                            currentVideoImageFile = null
                            currentVideoAudioFile = null
                            currentVideoBitmap?.recycle()
                            currentVideoBitmap = null
                            cur.photoImage.setImageDrawable(null)
                            cur.photoImage.visibility = View.GONE
                            cur.playVideoAudioButton.visibility = View.GONE
                            cur.saveVideoClipButton.visibility = View.GONE
                            cur.adjustVideoMediaButton.visibility = View.GONE
                            cur.loadVideoMediaButton.visibility =
                                if (ctx != null) View.VISIBLE else View.GONE
                        }
                    }
                }
            }
            return
        }

        val imgFile = currentVideoImageFile ?: run {
            b.saveVideoClipButton.isEnabled = true
            return
        }
        val audFile = currentVideoAudioFile ?: run {
            b.saveVideoClipButton.isEnabled = true
            return
        }
        val ctx = videoCueCtx
        val provenance = b.provenanceLine.text?.toString().orEmpty()
        val offsetMs = currentSliceOffsetMs
        val audioTrack = currentSliceAudioTrack
        ioExecutor.execute {
            val savedResult = runCatching {
                miningRepository.saveVideoClip(
                    context = appCtx,
                    mediaId = mediaId,
                    sentence = sentence,
                    docId = ctx?.docId ?: 0L,
                    videoId = ctx?.videoId.orEmpty(),
                    startMs = ctx?.cue?.startMs ?: 0L,
                    endMs = ctx?.cue?.endMs ?: 0L,
                    offsetMs = offsetMs,
                    audioTrack = audioTrack,
                    languageTag = languageTag,
                    provenanceLabel = provenance,
                    srcImage = imgFile,
                    srcAudio = audFile,
                )
            }
            activity?.runOnUiThread {
                val cur = _binding ?: return@runOnUiThread
                val uiCtx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                cur.saveVideoClipButton.isEnabled = true
                savedResult.fold(
                    onSuccess = { clip ->
                        savedVideoClip = clip
                        currentVideoImageFile = clip.imageFile(appCtx)
                        currentVideoAudioFile = clip.audioFile(appCtx)
                        cur.saveVideoClipButton.text = getString(R.string.video_slice_saved)
                        Toast.makeText(uiCtx, R.string.video_slice_saved_toast, Toast.LENGTH_SHORT).show()
                    },
                    onFailure = { err ->
                        Toast.makeText(
                            uiCtx,
                            getString(R.string.video_slice_failed, err.message ?: err.javaClass.simpleName),
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
            }
        }
    }

    private fun toggleVideoAudio() {
        val mp = mediaPlayer
        if (mp != null && mp.isPlaying) {
            stopVideoAudio()
            return
        }
        val audioFile = currentVideoAudioFile ?: return
        stopVideoAudio()
        runCatching {
            val fresh = MediaPlayer().apply {
                setDataSource(audioFile.absolutePath)
                setOnCompletionListener {
                    activity?.runOnUiThread {
                        if (isAdded) {
                            _binding?.playVideoAudioButton?.text = getString(R.string.video_slice_play)
                        }
                    }
                    stopVideoAudio()
                }
                prepare()
                start()
            }
            mediaPlayer = fresh
            _binding?.playVideoAudioButton?.text = getString(R.string.video_slice_stop)
        }.onFailure { err ->
            stopVideoAudio()
            context?.let {
                Toast.makeText(it, getString(R.string.video_slice_failed, err.message ?: "?"), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun stopVideoAudio() {
        runCatching { mediaPlayer?.stop() }
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
        if (isAdded) {
            _binding?.playVideoAudioButton?.text = getString(R.string.video_slice_play)
        }
    }

    private fun showVideoAdjustDialog() {
        val ctx = videoCueCtx ?: return
        val uiCtx = context ?: return
        if (sliceBusy) return
        val current = miningRepository.stremioSettingsFor(ctx.videoId, ctx.baseId)
        val container = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 8)
        }
        val offsetInput = EditText(uiCtx).apply {
            hint = getString(R.string.video_slice_offset_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(current.offsetMs.toString())
        }
        container.addView(offsetInput)

        val nudgeRow = LinearLayout(uiCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 8)
        }
        for (delta in listOf(-1000, -500, 500, 1000)) {
            nudgeRow.addView(
                MaterialButton(uiCtx, null, com.google.android.material.R.style.Widget_Material3_Button_TextButton).apply {
                    text = if (delta > 0) "+${delta / 1000.0}s" else "${delta / 1000.0}s"
                    textSize = 12f
                    minWidth = 0
                    setPadding(12, 4, 12, 4)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        val cur = offsetInput.text.toString().toIntOrNull() ?: 0
                        offsetInput.setText((cur + delta).toString())
                    }
                },
            )
        }
        container.addView(nudgeRow)

        val tracks = VideoSliceService.probedTracksFor(ctx.docId)
        val radioGroup = RadioGroup(uiCtx)
        val trackByBtn = HashMap<Int, Int?>()
        val autoId = View.generateViewId()
        trackByBtn[autoId] = null
        radioGroup.addView(RadioButton(uiCtx).apply {
            id = autoId
            text = "Auto (${current.subtitleLang})"
            textSize = 13f
        })
        var checkedId = autoId
        for (t in tracks) {
            val btnId = View.generateViewId()
            trackByBtn[btnId] = t.trackIndex
            radioGroup.addView(RadioButton(uiCtx).apply {
                id = btnId
                text = t.displayLabel()
                textSize = 13f
            })
            if (current.audioTrack == t.trackIndex) checkedId = btnId
        }
        radioGroup.check(checkedId)
        if (tracks.isNotEmpty()) {
            container.addView(TextView(uiCtx).apply {
                text = "音声トラック"
                textSize = 12f
                setPadding(0, 8, 0, 4)
            })
            container.addView(radioGroup)
        }

        AlertDialog.Builder(uiCtx)
            .setTitle(R.string.video_slice_adjust_title)
            .setView(container)
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.video_slice_apply_reslice) { _, _ ->
                val newOffset = offsetInput.text.toString().toIntOrNull() ?: 0
                val newTrack = if (tracks.isNotEmpty()) trackByBtn[radioGroup.checkedRadioButtonId] else current.audioTrack
                miningRepository.saveStremioSettings(
                    current.copy(scopeKey = ctx.videoId, audioTrack = newTrack, offsetMs = newOffset),
                    System.currentTimeMillis(),
                )
                fetchVideoSlice(forceRefresh = true)
            }
            .show()
    }

    companion object {
        private const val ARG_PHOTO_ID = "arg_photo_id"
        private const val ARG_SENTENCE = "arg_sentence"
        private const val ARG_LANGUAGE_TAG = "arg_language_tag"
        private const val ARG_MEDIA_ID = "arg_media_id"
        private const val ARG_CUE_ID = "arg_cue_id"
        private const val ARG_FOCUS_EXPRESSION = "arg_focus_expression"
        private const val ARG_FOCUS_ITEM_TYPE = "arg_focus_item_type"
        private const val ARG_FOCUS_OCCURRENCE_ID = "arg_focus_occurrence_id"
        private const val ARG_FROM_WORD_DETAIL = "arg_from_word_detail"
        private const val STATE_SENTENCE = "state_sentence"

        fun newInstance(
            photoId: Long,
            sentence: String,
            languageTag: LanguageTag,
            mediaId: Long = -1L,
            cueId: Long = -1L,
            focusExpression: String? = null,
            focusItemType: ItemType = ItemType.WORD,
            focusOccurrenceId: Long = -1L,
            fromWordDetail: Boolean = false,
        ): SentenceDetailFragment = SentenceDetailFragment().apply {
            arguments = Bundle().apply {
                putLong(ARG_PHOTO_ID, photoId)
                putString(ARG_SENTENCE, sentence)
                putString(ARG_LANGUAGE_TAG, languageTag.name)
                putLong(ARG_MEDIA_ID, mediaId)
                putLong(ARG_CUE_ID, cueId)
                if (!focusExpression.isNullOrBlank()) {
                    putString(ARG_FOCUS_EXPRESSION, focusExpression)
                    putString(ARG_FOCUS_ITEM_TYPE, focusItemType.name)
                    putLong(ARG_FOCUS_OCCURRENCE_ID, focusOccurrenceId)
                    putBoolean(ARG_FROM_WORD_DETAIL, fromWordDetail)
                }
            }
        }
    }
}
