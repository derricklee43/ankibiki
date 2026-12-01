package com.derricklee.ankidict

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.derricklee.ankidict.databinding.ActivityBulkAnkiExportBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Bulk Anki card creation screen launched from Folder View multi-select.
 *
 * Flow:
 *  1. Pick destination Deck & Note Type (pre-selecting last-used or "Mined Japanese"), view
 *     template status + pre-flight duplicate/media counts, optionally edit template mapping.
 *  2. Run episode-grouped video slicing + per-word card creation with live progress & cancel.
 *  3. Review summary (created / duplicate skipped / media-failed skipped / errors) and retry
 *     any failed/skipped words in one tap.
 */
class BulkAnkiExportActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBulkAnkiExportBinding
    private lateinit var miningRepository: MiningRepository
    private lateinit var ankiRepository: AnkiRepository

    private var folderName: String = ""
    private var activeItems: List<CanonicalItemKey> = emptyList()
    private var decks: List<AnkiRepository.AnkiDeckInfo> = emptyList()
    private var models: List<AnkiRepository.AnkiModelInfo> = emptyList()
    private var selectedDeckId: Long = -1L
    private var selectedModelId: Long = -1L
    private var currentPlan: BulkAnkiExportRunner.PreflightPlan? = null
    private var preflightGeneration: Int = 0
    private var isRunning: Boolean = false
    private var anyCreatedThisSession: Boolean = false
    private var cancelFlag = AtomicBoolean(false)

    private val templateEditLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (selectedDeckId > 0L && selectedModelId > 0L) {
            runPreflight()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBulkAnkiExportBinding.inflate(layoutInflater)
        setContentView(binding.root)

        miningRepository = MiningRepository(this)
        ankiRepository = AnkiRepository(this)

        folderName = intent.getStringExtra(EXTRA_FOLDER_NAME).orEmpty()
        activeItems = parseItemsJson(intent.getStringExtra(EXTRA_ITEMS_JSON))
        updateSubtitle()

        binding.backButton.setOnClickListener { handleCloseRequest() }
        binding.deckPickerButton.setOnClickListener { showDeckPicker() }
        binding.modelPickerButton.setOnClickListener { showModelPicker() }
        binding.editMappingButton.setOnClickListener { openTemplateEditor() }
        binding.skipDuplicatesCheckBox.setOnCheckedChangeListener { _, _ -> renderPreflightSummary() }
        binding.startBulkExportButton.setOnClickListener { startExport() }
        binding.cancelBulkExportButton.setOnClickListener {
            cancelFlag.set(true)
            binding.cancelBulkExportButton.isEnabled = false
            binding.progressPhaseText.setText(R.string.bulk_anki_cancelling)
        }
        binding.finishBulkButton.setOnClickListener { finishWithResult() }

        if (!ankiRepository.isAnkiDroidAvailable()) {
            binding.noAnkiDroidText.visibility = View.VISIBLE
            binding.deckPickerButton.isEnabled = false
            binding.modelPickerButton.isEnabled = false
            binding.editMappingButton.isEnabled = false
            binding.startBulkExportButton.isEnabled = false
            return
        }

        loadDecksAndModels()
    }

    override fun onDestroy() {
        cancelFlag.set(true)
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun updateSubtitle() {
        binding.bulkSubtitleText.text = getString(R.string.bulk_anki_subtitle, folderName, activeItems.size)
    }

    private fun handleCloseRequest() {
        if (isRunning) {
            cancelFlag.set(true)
            binding.cancelBulkExportButton.isEnabled = false
            binding.progressPhaseText.setText(R.string.bulk_anki_cancelling)
            return
        }
        finishWithResult()
    }

    private fun finishWithResult() {
        if (anyCreatedThisSession) {
            setResult(Activity.RESULT_OK)
        }
        finish()
    }

    private fun loadDecksAndModels() {
        AppIo.io.execute {
            val loadedDecks = runCatching { ankiRepository.listDecks() }.getOrDefault(emptyList())
            val loadedModels = runCatching { ankiRepository.listModels() }.getOrDefault(emptyList())
            val ankiCurrentModelId = runCatching { ankiRepository.currentModelId() }.getOrDefault(-1L)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                decks = loadedDecks
                models = loadedModels

                val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                val savedDeckId = prefs.getLong(KEY_LAST_DECK_ID, -1L)
                val savedModelId = prefs.getLong(KEY_LAST_MODEL_ID, -1L)

                selectedDeckId = loadedDecks.firstOrNull { it.deckId == savedDeckId }?.deckId
                    ?: loadedDecks.firstOrNull { it.name.equals("Mined Japanese", ignoreCase = true) }?.deckId
                    ?: loadedDecks.firstOrNull()?.deckId
                    ?: -1L

                selectedModelId = loadedModels.firstOrNull { it.modelId == savedModelId }?.modelId
                    ?: loadedModels.firstOrNull { it.name.equals("Mined Japanese", ignoreCase = true) }?.modelId
                    ?: loadedModels.firstOrNull { it.modelId == ankiCurrentModelId }?.modelId
                    ?: loadedModels.firstOrNull()?.modelId
                    ?: -1L

                updateDestinationLabels()
                if (selectedDeckId > 0L && selectedModelId > 0L) {
                    runPreflight()
                }
            }
        }
    }

    private fun updateDestinationLabels() {
        val deck = decks.firstOrNull { it.deckId == selectedDeckId }
        val model = models.firstOrNull { it.modelId == selectedModelId }
        binding.deckPickerButton.text = deck?.name ?: "—"
        binding.modelPickerButton.text = model?.name ?: "—"
        binding.editMappingButton.isEnabled = deck != null && model != null && activeItems.isNotEmpty()
    }

    private fun showDeckPicker() {
        if (decks.isEmpty()) return
        val names = decks.map { it.name }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.bulk_anki_deck_label)
            .setItems(names) { _, which ->
                selectedDeckId = decks[which].deckId
                updateDestinationLabels()
                runPreflight()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showModelPicker() {
        if (models.isEmpty()) return
        val names = models.map { "${it.name} (${it.fieldNames.size})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.bulk_anki_model_label)
            .setItems(names) { _, which ->
                selectedModelId = models[which].modelId
                updateDestinationLabels()
                runPreflight()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun openTemplateEditor() {
        val deck = decks.firstOrNull { it.deckId == selectedDeckId } ?: return
        val model = models.firstOrNull { it.modelId == selectedModelId } ?: return
        val sample = activeItems.firstOrNull() ?: return
        templateEditLauncher.launch(
            Intent(this, FieldMappingActivity::class.java)
                .putExtra(WizardKeys.EXTRA_LANGUAGE_TAG, sample.languageTag.name)
                .putExtra(WizardKeys.EXTRA_ITEM_TYPE, sample.itemType.name)
                .putExtra(WizardKeys.EXTRA_EXPRESSION, sample.expression)
                .putExtra(WizardKeys.EXTRA_DECK_ID, deck.deckId)
                .putExtra(WizardKeys.EXTRA_DECK_NAME, deck.name)
                .putExtra(WizardKeys.EXTRA_MODEL_ID, model.modelId)
                .putExtra(WizardKeys.EXTRA_MODEL_NAME, model.name)
                .putExtra(WizardKeys.EXTRA_TEMPLATE_ONLY, true),
        )
    }

    private fun runPreflight() {
        val deck = decks.firstOrNull { it.deckId == selectedDeckId } ?: return
        val model = models.firstOrNull { it.modelId == selectedModelId } ?: return
        val gen = ++preflightGeneration
        currentPlan = null
        binding.startBulkExportButton.isEnabled = false
        binding.preflightSummaryText.setText(R.string.bulk_anki_preflight_loading)
        binding.templateStatusText.text = ""

        val itemsSnapshot = activeItems
        val appCtx = applicationContext
        AppIo.io.execute {
            val plan = BulkAnkiExportRunner.buildPreflightPlan(
                context = appCtx,
                miningRepository = miningRepository,
                ankiRepository = ankiRepository,
                deckId = deck.deckId,
                deckName = deck.name,
                modelId = model.modelId,
                modelName = model.name,
                items = itemsSnapshot,
            )
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != preflightGeneration) return@runOnUiThread
                currentPlan = plan
                binding.templateStatusText.text = if (plan.mapping.isSavedTemplate) {
                    getString(R.string.bulk_anki_template_saved, plan.mapping.mappedCount)
                } else {
                    getString(R.string.bulk_anki_template_auto, plan.mapping.mappedCount)
                }
                renderPreflightSummary()
            }
        }
    }

    private fun renderPreflightSummary() {
        val plan = currentPlan ?: return
        val skipDupes = binding.skipDuplicatesCheckBox.isChecked
        val toCreate = plan.activeItems(skipDupes).size
        val dupesSkipped = if (skipDupes) plan.duplicateCount() else 0
        val pendingSlices = plan.pendingUniqueVideoSliceCount(skipDupes)

        binding.preflightSummaryText.text = getString(
            R.string.bulk_anki_preflight_summary,
            toCreate,
            dupesSkipped,
            pendingSlices,
        )
        binding.startBulkExportButton.text = getString(R.string.bulk_anki_start_button, toCreate)
        binding.startBulkExportButton.isEnabled = toCreate > 0 && plan.mapping.mappedCount > 0
    }

    private fun startExport() {
        val plan = currentPlan ?: return
        val skipDupes = binding.skipDuplicatesCheckBox.isChecked
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putLong(KEY_LAST_DECK_ID, plan.deckId)
            .putLong(KEY_LAST_MODEL_ID, plan.modelId)
            .apply()

        isRunning = true
        cancelFlag = AtomicBoolean(false)
        binding.configPanel.visibility = View.GONE
        binding.summaryPanel.visibility = View.GONE
        binding.progressPanel.visibility = View.VISIBLE
        binding.cancelBulkExportButton.isEnabled = true
        binding.bulkProgressBar.max = 100
        binding.bulkProgressBar.progress = 0
        binding.progressPhaseText.setText(R.string.bulk_anki_preflight_loading)
        binding.progressCurrentLabelText.text = ""
        binding.progressCountersText.text = ""

        val appCtx = applicationContext
        AppIo.media.execute {
            val summary = BulkAnkiExportRunner.execute(
                context = appCtx,
                miningRepository = miningRepository,
                ankiRepository = ankiRepository,
                plan = plan,
                skipDuplicates = skipDupes,
                cancelFlag = cancelFlag,
                onProgress = { progress ->
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val phaseText = when (progress.phase) {
                            BulkAnkiExportRunner.ProgressPhase.SLICING_MEDIA ->
                                getString(R.string.bulk_anki_phase_slicing, progress.current, progress.total)
                            BulkAnkiExportRunner.ProgressPhase.CREATING_CARDS ->
                                getString(R.string.bulk_anki_phase_creating, progress.current, progress.total)
                        }
                        binding.progressPhaseText.text = phaseText
                        binding.progressCurrentLabelText.text = progress.label
                        binding.bulkProgressBar.max = progress.total.coerceAtLeast(1)
                        binding.bulkProgressBar.progress = progress.current
                        binding.progressCountersText.text =
                            "作成: ${progress.createdSoFar} · スキップ: ${progress.skippedSoFar}"
                    }
                },
            )
            runOnUiThread {
                isRunning = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (summary.createdCount > 0) {
                    anyCreatedThisSession = true
                }
                showSummary(summary)
            }
        }
    }

    private fun showSummary(summary: BulkAnkiExportLogic.BatchSummary) {
        binding.configPanel.visibility = View.GONE
        binding.progressPanel.visibility = View.GONE
        binding.summaryPanel.visibility = View.VISIBLE

        binding.summaryHeadlineText.text = if (summary.cancelled) {
            getString(R.string.bulk_anki_cancelled_summary, summary.createdCount)
        } else {
            getString(
                R.string.bulk_anki_done_summary,
                summary.createdCount,
                summary.skippedDuplicateCount,
                summary.skippedMediaFailedCount,
                summary.failedCount,
            )
        }

        binding.summaryProblemsContainer.removeAllViews()
        for (problem in summary.problemOutcomes) {
            binding.summaryProblemsContainer.addView(
                TextView(this).apply {
                    text = "${problem.key.expression} — ${problem.detail}"
                    textSize = 14f
                    setPadding(0, 8, 0, 8)
                },
            )
        }

        val retryable = summary.retryableItems
        if (retryable.isNotEmpty()) {
            binding.retryFailedButton.visibility = View.VISIBLE
            binding.retryFailedButton.text = getString(R.string.bulk_anki_retry_failed, retryable.size)
            binding.retryFailedButton.setOnClickListener {
                activeItems = retryable
                updateSubtitle()
                binding.summaryPanel.visibility = View.GONE
                binding.configPanel.visibility = View.VISIBLE
                runPreflight()
            }
        } else {
            binding.retryFailedButton.visibility = View.GONE
        }
    }

    companion object {
        private const val EXTRA_FOLDER_NAME = "bulk_folder_name"
        private const val EXTRA_ITEMS_JSON = "bulk_items_json"
        private const val PREFS_NAME = "bulk_anki_export_prefs"
        private const val KEY_LAST_DECK_ID = "last_deck_id"
        private const val KEY_LAST_MODEL_ID = "last_model_id"

        fun newIntent(
            context: Context,
            folderName: String,
            items: List<CanonicalItemKey>,
        ): Intent = Intent(context, BulkAnkiExportActivity::class.java)
            .putExtra(EXTRA_FOLDER_NAME, folderName)
            .putExtra(EXTRA_ITEMS_JSON, serializeItemsJson(items))

        internal fun serializeItemsJson(items: List<CanonicalItemKey>): String = JSONArray().apply {
            items.forEach { k ->
                put(
                    JSONObject()
                        .put("lang", k.languageTag.name)
                        .put("type", k.itemType.name)
                        .put("expr", k.expression),
                )
            }
        }.toString()

        internal fun parseItemsJson(json: String?): List<CanonicalItemKey> = runCatching {
            val arr = JSONArray(json ?: "[]")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val lang = runCatching { LanguageTag.valueOf(o.getString("lang")) }.getOrNull() ?: return@mapNotNull null
                val type = runCatching { ItemType.valueOf(o.getString("type")) }.getOrNull() ?: return@mapNotNull null
                val expr = o.optString("expr").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CanonicalItemKey(lang, type, expr)
            }
        }.getOrDefault(emptyList())
    }
}
