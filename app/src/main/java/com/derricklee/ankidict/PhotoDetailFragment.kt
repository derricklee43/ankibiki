package com.derricklee.ankidict

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.derricklee.ankidict.databinding.ActivityPhotoDetailBinding
import com.google.android.material.button.MaterialButton

/**
 * Swipeable photo detail + OCR inspection Fragment hosted inside a [TabHostFragment] back stack.
 */
class PhotoDetailFragment : Fragment() {

    private var _binding: ActivityPhotoDetailBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var dictionaryRepository: DictionaryRepository
    private lateinit var shinjitaiRepository: ShinjitaiRepository
    private lateinit var hskRepository: HskRepository
    private lateinit var miningPipelineRunner: MiningPipelineRunner
    private lateinit var pagerAdapter: PhotoPageAdapter

    private val ioExecutor = AppIo.pipeline

    private var photoIds: MutableList<Long> = mutableListOf()
    private var currentIndex: Int = 0
    private var fallbackContentUri: String = ""
    private var fallbackDateAdded: Long = 0L

    private var lastLoadedText: String = ""
    private var lastLoadedPhotoUri: String = ""
    private var pendingEditMediaId: Long = -1L
    private var loadingText = true
    private var operationInProgress = false
    private var textLoadGeneration = 0L
    private var rescanDialog: AlertDialog? = null
    private var tearingDown = false
    private var lastLoadedDocument: OcrDocument? = null
    private var lastLoadedRows: List<ExtractionStatus.SentenceRows> = emptyList()
    private var lastLoadedTag: LanguageTag = LanguageTag.JAPANESE
    private var lastDerivedStale = false
    private var rawOcrVisible = false

    private var currentIsGold = false
    private var currentFlagColor: String? = null
    private val flagDotViews = LinkedHashMap<String, View>()

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    private val textEditorLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val amendedText = result.data?.getStringExtra(TextEditorActivity.RESULT_TEXT)
                ?: return@registerForActivityResult
            val reprocessWords = result.data
                ?.getBooleanExtra(TextEditorActivity.RESULT_REPROCESS_WORDS, true) ?: true
            if (pendingEditMediaId >= 0L) {
                if (!reprocessWords) {
                    saveAmendedPhotoText(pendingEditMediaId, amendedText, reprocessWords = false)
                } else {
                    showReprocessPreview(pendingEditMediaId, amendedText) {
                        saveAmendedPhotoText(pendingEditMediaId, amendedText, reprocessWords = true)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        miningRepository = MiningRepository(ctx)
        dictionaryRepository = DictionaryRepository(ctx)
        shinjitaiRepository = ShinjitaiRepository(ctx)
        hskRepository = HskRepository(ctx)
        miningPipelineRunner = MiningPipelineRunner.createDefault(
            context = ctx,
            miningRepository = miningRepository,
            dictionaryRepository = dictionaryRepository,
            shinjitaiRepository = shinjitaiRepository,
            hskRepository = hskRepository,
        )

        val args = arguments
        val initialMediaId = args?.getLong(ARG_MEDIA_STORE_ID, -1L) ?: -1L
        fallbackContentUri = args?.getString(ARG_CONTENT_URI).orEmpty()
        fallbackDateAdded = args?.getLong(ARG_DATE_ADDED, 0L) ?: 0L
        val passedIds = args?.getLongArray(ARG_PHOTO_IDS)?.toList().orEmpty()
        photoIds = if (passedIds.isNotEmpty()) {
            passedIds.toMutableList()
        } else if (initialMediaId != -1L) {
            mutableListOf(initialMediaId)
        } else {
            mutableListOf()
        }
        currentIndex = savedInstanceState?.getInt(STATE_CURRENT_INDEX)
            ?: photoIds.indexOf(initialMediaId).coerceAtLeast(0)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        tearingDown = false
        _binding = ActivityPhotoDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.backButton.setOnClickListener { navigator?.pop() }

        binding.markGoldButton.setOnClickListener {
            val mediaId = currentMediaStoreId() ?: return@setOnClickListener
            if (operationInProgress || loadingText) return@setOnClickListener
            val newValue = !currentIsGold
            operationInProgress = true
            updateActionAvailability()
            ioExecutor.execute {
                var failure: Exception? = null
                try {
                    miningRepository.setPhotoIsGold(mediaId, newValue)
                } catch (e: Exception) {
                    failure = e
                }
                activity?.runOnUiThread {
                    operationInProgress = false
                    val b = _binding ?: return@runOnUiThread
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded) return@runOnUiThread
                    if (failure != null) {
                        currentIsGold = !newValue
                        Toast.makeText(ctx, failure!!.message.orEmpty(), Toast.LENGTH_SHORT).show()
                    } else {
                        currentIsGold = newValue
                        Toast.makeText(
                            ctx,
                            getString(if (newValue) R.string.gold_marked_toast else R.string.gold_unmarked_toast),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    renderGoldButton()
                    updateActionAvailability()
                    UndoUi.maybeShow(b.root, miningRepository) { renderGoldButton() }
                }
            }
        }
        renderGoldButton()
        buildFlagRow()
        renderFlagRow()

        pagerAdapter = PhotoPageAdapter()
        binding.photoPager.adapter = pagerAdapter
        binding.photoPager.registerOnPageChangeCallback(
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    currentIndex = position
                    updateCounterAndLoadExtractedText(position)
                }
            },
        )
        if (photoIds.isNotEmpty()) {
            binding.photoPager.setCurrentItem(currentIndex, false)
            updateCounterAndLoadExtractedText(currentIndex)
        }

        updateActionAvailability()
        binding.refreshThumbnailButton.setOnClickListener {
            if (loadingText || operationInProgress) return@setOnClickListener
            val mediaId = currentMediaStoreId() ?: return@setOnClickListener
            operationInProgress = true
            updateActionAvailability()
            ioExecutor.execute {
                try {
                    val photo = miningRepository.getPhoto(mediaId)
                    val candidate = PhotoCandidate(
                        mediaStoreId = mediaId,
                        contentUri = photo?.contentUri?.takeIf { it.isNotBlank() } ?: fallbackContentUri,
                        dateAdded = photo?.dateAdded ?: fallbackDateAdded,
                    )
                    activity?.runOnUiThread {
                        if (!isAdded || _binding == null) return@runOnUiThread
                        if (photo?.modifiedByUserFlag == true) {
                            confirmRescan(candidate)
                        } else {
                            runRescan(candidate)
                        }
                    }
                } catch (error: Exception) {
                    reportOperationFailure(error)
                }
            }
        }

        binding.editTextButton.setOnClickListener {
            val ctx = context ?: return@setOnClickListener
            if (loadingText || operationInProgress) return@setOnClickListener
            val mediaId = currentMediaStoreId() ?: return@setOnClickListener
            pendingEditMediaId = mediaId
            textEditorLauncher.launch(
                TextEditorActivity.newPhotoTextIntent(
                    context = ctx,
                    extractedText = lastLoadedText,
                    contentUri = lastLoadedPhotoUri,
                    confirmTitle = getString(R.string.reprocess_dialog_title),
                ),
            )
        }

        binding.toggleRawOcrButton.setOnClickListener {
            rawOcrVisible = !rawOcrVisible
            applyRawOcrVisibility()
        }
        binding.staleWordsChip.setOnClickListener {
            if (loadingText || operationInProgress) return@setOnClickListener
            val mediaId = currentMediaStoreId() ?: return@setOnClickListener
            showReprocessPreview(mediaId, lastLoadedText) {
                saveAmendedPhotoText(mediaId, lastLoadedText, reprocessWords = true)
            }
        }

        binding.deletePhotoButton.setOnClickListener {
            if (loadingText || operationInProgress) return@setOnClickListener
            val mediaId = currentMediaStoreId() ?: return@setOnClickListener
            operationInProgress = true
            updateActionAvailability()
            ioExecutor.execute {
                try {
                    val photo = miningRepository.getPhoto(mediaId)
                    val resolvedUri = photo?.contentUri?.takeIf { it.isNotBlank() } ?: fallbackContentUri
                    val resolvedDate = photo?.dateAdded ?: fallbackDateAdded
                    miningRepository.markPhotoDeleted(
                        mediaStoreId = mediaId,
                        contentUri = resolvedUri,
                        dateAdded = resolvedDate,
                    )
                    activity?.runOnUiThread {
                        val ctx = context ?: return@runOnUiThread
                        if (!isAdded || _binding == null) return@runOnUiThread
                        Toast.makeText(ctx, R.string.photo_excluded_toast, Toast.LENGTH_SHORT).show()
                        navigator?.pop()
                    }
                } catch (error: Exception) {
                    reportOperationFailure(error)
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_CURRENT_INDEX, currentIndex)
    }

    override fun onDestroyView() {
        tearingDown = true
        rescanDialog?.dismiss()
        rescanDialog = null
        flagDotViews.clear()
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        tearingDown = true
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun updateActionAvailability() {
        val b = _binding ?: return
        val enabled = !loadingText && !operationInProgress && currentMediaStoreId() != null
        b.editTextButton.isEnabled = enabled
        b.deletePhotoButton.isEnabled = enabled
        b.refreshThumbnailButton.isEnabled = enabled
        b.markGoldButton.isEnabled = !operationInProgress && currentMediaStoreId() != null
        b.photoPager.isUserInputEnabled = enabled
    }

    private fun dpFlag(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun flagDotDrawable(color: Int, selected: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpFlag(14).toFloat()
            setColor(color)
            if (selected) setStroke(dpFlag(3), 0xFF202124.toInt()) else setStroke(dpFlag(1), 0x40000000)
        }

    private fun buildFlagRow() {
        val b = _binding ?: return
        val ctx = context ?: return
        val row = b.flagChipRow
        row.removeAllViews()
        flagDotViews.clear()
        row.addView(TextView(ctx).apply {
            text = getString(R.string.photo_flag_label)
            textSize = 13f
            setPadding(0, 0, dpFlag(6), 0)
        })
        for (entry in PhotoFlagPalette.entries) {
            val color = entry.argb
            val dot = View(ctx).apply {
                background = flagDotDrawable(color, selected = false)
                contentDescription = entry.labelJa
            }
            val lp = LinearLayout.LayoutParams(dpFlag(28), dpFlag(28))
            lp.marginStart = dpFlag(5); lp.marginEnd = dpFlag(5)
            dot.layoutParams = lp
            dot.setOnClickListener { setPhotoFlagTo(entry.key) }
            row.addView(dot)
            flagDotViews[entry.key] = dot
        }
        val clear = TextView(ctx).apply {
            text = getString(R.string.photo_flag_clear)
            textSize = 13f
            setTextColor(0xFF1565C0.toInt())
            setPadding(dpFlag(10), dpFlag(4), dpFlag(10), dpFlag(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpFlag(12).toFloat()
                setStroke(dpFlag(1), 0x66000000)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dpFlag(8) }
            setOnClickListener { setPhotoFlagTo(null) }
        }
        row.addView(clear)
    }

    private fun renderFlagRow() {
        val b = _binding ?: return
        val stored = currentFlagColor
        for ((key, view) in flagDotViews) {
            val color = PhotoFlagPalette.resolveColor(key) ?: continue
            view.background = flagDotDrawable(color, selected = key.equals(stored, ignoreCase = true))
        }
        b.flagChipRow.contentDescription =
            if (stored == null) getString(R.string.photo_flag_label)
            else getString(R.string.photo_flag_label) + " " + PhotoFlagPalette.displayName(stored)
    }

    private fun setPhotoFlagTo(color: String?) {
        val mediaId = currentMediaStoreId() ?: return
        if (operationInProgress || loadingText) return
        val previous = currentFlagColor
        if (previous != null && previous.equals(color, ignoreCase = true)) return
        if (previous == null && color == null) return
        operationInProgress = true
        currentFlagColor = color
        renderFlagRow()
        ioExecutor.execute {
            var failure: Exception? = null
            try {
                miningRepository.setPhotoFlag(mediaId, color)
            } catch (e: Exception) {
                failure = e
            }
            activity?.runOnUiThread {
                operationInProgress = false
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                if (failure != null) {
                    currentFlagColor = previous
                    Toast.makeText(ctx, failure!!.message.orEmpty(), Toast.LENGTH_SHORT).show()
                }
                renderFlagRow()
            }
        }
    }

    private fun renderGoldButton() {
        val b = _binding ?: return
        val ctx = context ?: return
        b.refreshThumbnailButton.visibility = if (currentIsGold) View.GONE else View.VISIBLE
        b.staleWordsChip.visibility =
            if (lastLoadedText.isNotBlank() && lastDerivedStale) View.VISIBLE else View.GONE
        val gold = ContextCompat.getColor(ctx, R.color.gold)
        val tv = TypedValue()
        ctx.theme.resolveAttribute(com.google.android.material.R.attr.colorSurface, tv, true)
        val surfaceColor = if (tv.resourceId != 0) {
            ContextCompat.getColor(ctx, tv.resourceId)
        } else {
            tv.data
        }
        b.markGoldButton.apply {
            strokeColor = ColorStateList.valueOf(gold)
            if (currentIsGold) {
                backgroundTintList = ColorStateList.valueOf(gold)
                setTextColor(surfaceColor)
                setText(R.string.btn_gold_marked)
            } else {
                backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
                setTextColor(gold)
                setText(R.string.btn_mark_gold)
            }
        }
    }

    private fun confirmRescan(candidate: PhotoCandidate) {
        val ctx = context ?: return
        if (!isAdded || _binding == null || tearingDown) return
        rescanDialog = PhotoRescanDialog.create(ctx) { decision ->
            rescanDialog = null
            if (!isAdded || _binding == null || tearingDown) return@create
            if (decision == PhotoRescanDecision.CANCEL) {
                operationInProgress = false
                updateActionAvailability()
            } else {
                runRescan(candidate, decision)
            }
        }.also { it.show() }
    }

    private fun runRescan(candidate: PhotoCandidate, decision: PhotoRescanDecision? = null) {
        val appCtx = context?.applicationContext ?: return
        ioExecutor.execute {
            try {
                val result = miningPipelineRunner.rescanPhoto(candidate, decision)
                if (result == PhotoRescanResult.CONFIRMATION_REQUIRED) {
                    activity?.runOnUiThread {
                        if (isAdded && _binding != null) confirmRescan(candidate)
                    }
                    return@execute
                }
                if (result == PhotoRescanResult.COMPLETED || result == PhotoRescanResult.SKIPPED) {
                    checkNotNull(
                        PhotoThumbnailCache.refreshThumbnail(
                            appCtx, candidate.mediaStoreId, candidate.contentUri,
                        ),
                    ) { appCtx.getString(R.string.photo_thumbnail_refresh_failed) }
                }
                activity?.runOnUiThread {
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded || _binding == null) return@runOnUiThread
                    operationInProgress = false
                    if (result == PhotoRescanResult.COMPLETED || result == PhotoRescanResult.SKIPPED) {
                        val targetIndex = photoIds.indexOf(candidate.mediaStoreId)
                        if (targetIndex >= 0) pagerAdapter.notifyItemChanged(targetIndex)
                        if (result == PhotoRescanResult.COMPLETED && currentMediaStoreId() == candidate.mediaStoreId) {
                            updateCounterAndLoadExtractedText(currentIndex)
                        }
                        val message = if (result == PhotoRescanResult.SKIPPED) {
                            R.string.thumbnail_refreshed_toast
                        } else {
                            R.string.photo_rescanned_toast
                        }
                        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                    }
                    updateActionAvailability()
                }
            } catch (error: Exception) {
                reportOperationFailure(error, candidate.mediaStoreId)
            }
        }
    }

    private fun reportOperationFailure(error: Exception, reloadMediaId: Long? = null) {
        activity?.runOnUiThread {
            val ctx = context ?: return@runOnUiThread
            if (!isAdded || _binding == null || tearingDown) return@runOnUiThread
            operationInProgress = false
            if (reloadMediaId != null && currentMediaStoreId() == reloadMediaId) {
                updateCounterAndLoadExtractedText(currentIndex)
            }
            updateActionAvailability()
            Toast.makeText(
                ctx,
                getString(R.string.scan_failed_toast, error.localizedMessage ?: error.javaClass.simpleName),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun currentMediaStoreId(): Long? = photoIds.getOrNull(currentIndex)

    private fun updateCounterAndLoadExtractedText(position: Int) {
        val b = _binding ?: return
        val appCtx = context?.applicationContext ?: return
        val total = photoIds.size
        val shownId = photoIds.getOrNull(position)
        b.photoCounterText.text = when {
            shownId == null -> ""
            total > 1 -> "${position + 1} / $total · #${shownId}"
            else -> "#${shownId}"
        }
        val mediaId = shownId ?: return
        val generation = ++textLoadGeneration
        loadingText = true
        lastLoadedText = ""
        lastLoadedPhotoUri = ""
        lastLoadedDocument = null
        lastLoadedRows = emptyList()
        lastDerivedStale = false
        b.extractedTextDisplay.text = ""
        bindTransparencyViews()
        updateActionAvailability()
        ioExecutor.execute {
            try {
                val photo = miningRepository.getPhoto(mediaId)
                val text = photo?.extractedText.orEmpty()
                val rows = miningRepository.getOccurrenceSentenceRows(mediaId)
                val document = OcrDocument.fromJsonString(photo?.ocrBlocksJson)
                val derivedStale = miningPipelineRunner.derivedWordsStale(
                    tag = photo?.languageTag ?: LanguageTag.NA,
                    text = text,
                    rowSentences = rows.map { it.sentence }.toSet(),
                )
                val claims = miningRepository.nameplateClaims(mediaId)
                val inlineRemainders = HashMap<Long, String>()
                if (claims.any { it.contextSentence.isNotEmpty() }) {
                    val lex = runCatching { GateLexiconProvider.lexicon(appCtx) }.getOrNull()
                    if (lex != null) {
                        for (cl in claims) if (cl.contextSentence.isNotEmpty()) {
                            NameplateInlineRule.suggestions(cl.contextSentence, lex)
                                .firstOrNull { it.plate == cl.text }
                                ?.let { inlineRemainders[cl.id] = it.remainder }
                        }
                    }
                }
                val resolvedUri = photo?.contentUri?.takeIf { it.isNotBlank() } ?: fallbackContentUri
                activity?.runOnUiThread {
                    val cur = _binding ?: return@runOnUiThread
                    if (!isAdded || generation != textLoadGeneration ||
                        currentMediaStoreId() != mediaId
                    ) return@runOnUiThread
                    lastLoadedText = text
                    lastLoadedPhotoUri = resolvedUri
                    lastLoadedRows = rows
                    lastLoadedDocument = document
                    lastLoadedTag = photo?.languageTag?.takeIf { it != LanguageTag.NA } ?: LanguageTag.JAPANESE
                    TextLocales.apply(cur.extractedTextDisplay, lastLoadedTag)
                    lastDerivedStale = derivedStale
                    currentIsGold = photo?.isGold == true
                    currentFlagColor = photo?.flagColor
                    renderGoldButton()
                    renderFlagRow()
                    cur.extractedTextDisplay.text =
                        text.ifBlank { getString(R.string.no_extracted_text) }
                    renderSentenceLinks(mediaId, text, rows)
                    renderNameplateClaims(mediaId, claims, inlineRemainders)
                    bindTransparencyViews()
                    loadingText = false
                    updateActionAvailability()
                }
            } catch (error: Exception) {
                activity?.runOnUiThread {
                    if (!isAdded || _binding == null || generation != textLoadGeneration) return@runOnUiThread
                    loadingText = false
                    reportOperationFailure(error)
                }
            }
        }
    }

    private fun renderSentenceLinks(
        mediaId: Long,
        text: String,
        rows: List<ExtractionStatus.SentenceRows>,
    ) {
        val b = _binding ?: return
        val ctx = context ?: return
        val container = b.sentencesLinksContainer
        container.removeAllViews()
        val sentences = rows.map { it.sentence }.ifEmpty {
            text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }.distinct()
        if (sentences.isEmpty()) {
            container.visibility = View.GONE
            return
        }
        container.visibility = View.VISIBLE
        for (sentence in sentences) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 2, 0, 2)
            }
            val label = TextView(ctx).apply {
                this.text = sentence
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            }
            TextLocales.apply(label, lastLoadedTag)
            val openBtn = ImageButton(ctx).apply {
                setImageResource(R.drawable.ic_arrow_forward)
                contentDescription = getString(R.string.view_single_sentence)
                val tv = TypedValue()
                ctx.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
                setBackgroundResource(tv.resourceId)
                val sizePx = (36 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                setOnClickListener {
                    navigator?.push(
                        SentenceDetailFragment.newInstance(
                            photoId = mediaId,
                            sentence = sentence,
                            languageTag = lastLoadedTag,
                        ),
                    )
                }
            }
            row.addView(label)
            row.addView(openBtn)
            container.addView(row)
        }
    }

    private fun renderNameplateClaims(
        mediaId: Long,
        claims: List<MiningRepository.NameplateClaim>,
        inlineRemainders: Map<Long, String>,
    ) {
        val b = _binding ?: return
        val ctx = context ?: return
        val rows = b.nameplateClaimsRows
        rows.removeAllViews()
        b.nameplateClaimsSection.visibility = if (claims.isEmpty()) View.GONE else View.VISIBLE
        for (claim in claims) {
            val inline = claim.contextSentence.isNotEmpty()
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(ctx).apply {
                text = if (!inline) claim.text else buildString {
                    append("「").append(claim.contextSentence).append("」から\n")
                    append("「").append(claim.text).append("」をカット")
                    inlineRemainders[claim.id]?.let { append(" → 「").append(it).append("」") }
                }
                if (!inline) typeface = Typeface.MONOSPACE
                textSize = if (inline) 12f else 14f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            })
            when (claim.verdict) {
                null -> {
                    row.addView(MaterialButton(ctx).apply {
                        text = getString(R.string.nameplate_correct_btn)
                        textSize = 12f
                        setInsetTop(0); setInsetBottom(0)
                        minWidth = 0; minimumWidth = 0
                        setOnClickListener { onNameplateVerdict(mediaId, claim, true) }
                    })
                    row.addView(MaterialButton(ctx).apply {
                        text = getString(R.string.nameplate_incorrect_btn)
                        textSize = 12f
                        setInsetTop(0); setInsetBottom(0)
                        minWidth = 0; minimumWidth = 0
                        setOnClickListener { onNameplateVerdict(mediaId, claim, false) }
                    })
                }
                "correct" -> row.addView(TextView(ctx).apply {
                    text = getString(
                        if (inline) R.string.nameplate_status_cut else R.string.nameplate_status_hidden,
                    )
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(ctx, android.R.color.holo_green_dark))
                })
                else -> row.addView(TextView(ctx).apply {
                    text = getString(R.string.nameplate_status_kept)
                    textSize = 12f
                })
            }
            rows.addView(row)
        }
    }

    private fun onNameplateVerdict(
        mediaId: Long,
        claim: MiningRepository.NameplateClaim,
        correct: Boolean,
    ) {
        val appCtx = context?.applicationContext ?: return
        if (operationInProgress || loadingText) return
        operationInProgress = true
        updateActionAvailability()
        ioExecutor.execute {
            var failure: Exception? = null
            try {
                NameplateRuling.apply(appCtx, miningRepository, miningPipelineRunner, mediaId, claim, correct)
            } catch (e: Exception) {
                failure = e
            }
            activity?.runOnUiThread {
                operationInProgress = false
                val b = _binding ?: return@runOnUiThread
                val ctx = context ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                if (failure != null) {
                    Toast.makeText(ctx, failure!!.message.orEmpty(), Toast.LENGTH_SHORT).show()
                    updateActionAvailability()
                    return@runOnUiThread
                }
                Toast.makeText(
                    ctx,
                    getString(if (correct) R.string.nameplate_hidden_toast else R.string.nameplate_kept_toast),
                    Toast.LENGTH_SHORT,
                ).show()
                if (currentMediaStoreId() == mediaId) updateCounterAndLoadExtractedText(currentIndex)
                updateActionAvailability()
                UndoUi.maybeShow(b.root, miningRepository) {
                    if (currentMediaStoreId() == mediaId) updateCounterAndLoadExtractedText(currentIndex)
                }
            }
        }
    }

    private fun saveAmendedPhotoText(mediaId: Long, amendedText: String, reprocessWords: Boolean) {
        operationInProgress = true
        updateActionAvailability()
        ioExecutor.execute {
            try {
                val summary = miningPipelineRunner.reprocessPhotoText(
                    mediaStoreId = mediaId,
                    amendedText = amendedText,
                    reprocessWords = reprocessWords,
                )
                activity?.runOnUiThread {
                    val b = _binding ?: return@runOnUiThread
                    val ctx = context ?: return@runOnUiThread
                    if (!isAdded) return@runOnUiThread
                    operationInProgress = false
                    if (currentMediaStoreId() == mediaId) updateCounterAndLoadExtractedText(currentIndex)
                    updateActionAvailability()
                    val message = if (summary.wordsReprocessed) {
                        getString(
                            R.string.reprocess_photo_toast,
                            summary.keptSentences, summary.addedSentences, summary.removedSentences,
                        ) + if (summary.removedSentences > 0) getString(R.string.reprocess_photo_removed_note) else ""
                    } else {
                        getString(R.string.text_saved_toast)
                    }
                    Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
                    UndoUi.maybeShow(b.root, miningRepository) {
                        if (currentMediaStoreId() == mediaId) updateCounterAndLoadExtractedText(currentIndex)
                    }
                }
            } catch (error: Exception) {
                reportOperationFailure(error, mediaId)
            }
        }
    }

    private fun bindTransparencyViews() {
        val b = _binding ?: return
        TextLocales.apply(b.rawOcrText, lastLoadedTag)
        val document = lastLoadedDocument
        val providerLabel = ExtractionStatus.describeProvider(document)
        b.ocrSourceText.text = getString(
            R.string.ocr_source_prefix,
            if (providerLabel.isEmpty()) getString(R.string.ocr_source_unknown) else providerLabel,
        ) + document?.note?.let { " — $it" }.orEmpty()
        val raw = document?.fullText.orEmpty()
        b.rawOcrText.text = raw +
            if (raw.isNotEmpty() && raw == lastLoadedText) " " + getString(R.string.raw_ocr_same_as_display) else ""
        applyRawOcrVisibility()
        b.staleWordsChip.visibility =
            if (lastLoadedText.isNotBlank() && lastDerivedStale) View.VISIBLE else View.GONE
    }

    private fun applyRawOcrVisibility() {
        val b = _binding ?: return
        b.toggleRawOcrButton.visibility = if (lastLoadedDocument != null) View.VISIBLE else View.GONE
        b.rawOcrText.visibility = if (rawOcrVisible && lastLoadedDocument != null) View.VISIBLE else View.GONE
        b.toggleRawOcrButton.setText(
            if (rawOcrVisible) R.string.btn_hide_raw_ocr else R.string.btn_show_raw_ocr,
        )
    }

    private fun showReprocessPreview(mediaId: Long, newText: String, onConfirm: () -> Unit) {
        operationInProgress = true
        updateActionAvailability()
        ioExecutor.execute {
            val rows = runCatching { miningRepository.getOccurrenceSentenceRows(mediaId) }
                .getOrDefault(emptyList())
            val preview = ExtractionStatus.preview(newText.lines(), rows)
            activity?.runOnUiThread {
                val ctx = context ?: return@runOnUiThread
                if (!isAdded || _binding == null) return@runOnUiThread
                operationInProgress = false
                updateActionAvailability()
                var message = getString(
                    R.string.reprocess_preview_message,
                    preview.keptSentences, preview.addedSentences, preview.removedSentences,
                )
                if (preview.triagedRowsInRemoved > 0) {
                    message += getString(R.string.reprocess_preview_triaged_note, preview.triagedRowsInRemoved)
                }
                if (preview.editedSentencesInRemoved > 0) {
                    message += getString(R.string.reprocess_preview_edited_note, preview.editedSentencesInRemoved)
                }
                if (preview.triagedRowsInRemoved == 0 && preview.editedSentencesInRemoved == 0) {
                    message += getString(R.string.reprocess_preview_none_lost)
                }
                AlertDialog.Builder(ctx)
                    .setTitle(R.string.reprocess_preview_title)
                    .setMessage(message)
                    .setNegativeButton(R.string.btn_cancel) { dialog, _ -> dialog.dismiss() }
                    .setPositiveButton(R.string.btn_reprocess_and_save) { _, _ -> onConfirm() }
                    .show()
            }
        }
    }

    private inner class PhotoPageAdapter : RecyclerView.Adapter<PhotoPageAdapter.PageHolder>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val imageView = ZoomableImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            return PageHolder(imageView)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            holder.bind(photoIds[position])
        }

        override fun getItemCount(): Int = photoIds.size

        inner class PageHolder(
            private val imageView: ZoomableImageView,
        ) : RecyclerView.ViewHolder(imageView) {
            private var boundId: Long = -1L

            fun bind(mediaId: Long) {
                boundId = mediaId
                imageView.resetZoom()
                imageView.setImageDrawable(null)
                val appCtx = imageView.context.applicationContext
                ioExecutor.execute {
                    val photo = miningRepository.getPhoto(mediaId)
                    val resolvedUri = photo?.contentUri?.takeIf { it.isNotBlank() } ?: fallbackContentUri
                    val bitmap = if (resolvedUri.isNotBlank()) {
                        PhotoThumbnailCache.decodeFullResolutionOriented(appCtx, resolvedUri)
                    } else {
                        null
                    }
                    activity?.runOnUiThread {
                        if (!isAdded || _binding == null || boundId != mediaId) return@runOnUiThread
                        if (bitmap != null) {
                            imageView.setImageBitmap(bitmap)
                        } else if (resolvedUri.isNotBlank()) {
                            runCatching { imageView.setImageURI(Uri.parse(resolvedUri)) }
                        }
                    }
                }
            }
        }
    }

    companion object {
        private const val ARG_MEDIA_STORE_ID = "arg_media_store_id"
        private const val ARG_CONTENT_URI = "arg_content_uri"
        private const val ARG_DATE_ADDED = "arg_date_added"
        private const val ARG_PHOTO_IDS = "arg_photo_ids"
        private const val STATE_CURRENT_INDEX = "state_current_index"

        fun newInstance(
            mediaStoreId: Long,
            contentUri: String,
            dateAdded: Long,
            photoIds: LongArray? = null,
        ): PhotoDetailFragment = PhotoDetailFragment().apply {
            arguments = Bundle().apply {
                putLong(ARG_MEDIA_STORE_ID, mediaStoreId)
                putString(ARG_CONTENT_URI, contentUri)
                putLong(ARG_DATE_ADDED, dateAdded)
                if (photoIds != null && photoIds.isNotEmpty()) {
                    putLongArray(ARG_PHOTO_IDS, photoIds)
                }
            }
        }
    }
}
