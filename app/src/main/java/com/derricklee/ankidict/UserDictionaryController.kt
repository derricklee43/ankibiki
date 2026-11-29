package com.derricklee.ankidict

import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton

/**
 * Shared UI controller for the User Dictionary list + add/edit/delete/reparse modal,
 * hosted both inside `MainActivity`'s 辞書 -> ユーザー事典 sub-tab and `UserDictionaryActivity`.
 */
class UserDictionaryController(
    private val activity: AppCompatActivity,
    private val miningRepository: MiningRepository,
    private val listContainer: LinearLayout,
    private val addButton: View,
    private val statusView: TextView,
    private val undoAnchor: View,
    private val onCorpusChanged: () -> Unit = {},
) {
    private val ioExecutor = AppIo.io
    private var busy = false
    private var lastEntries: List<UserWord> = emptyList()
    private var filterQuery: String = ""

    fun loadEntries() {
        ioExecutor.execute {
            val entries = miningRepository.userWordEntries(LanguageTag.JAPANESE)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                lastEntries = entries
                renderEntries()
            }
        }
    }

    fun setFilterQuery(query: String) {
        filterQuery = query.trim()
        renderEntries()
    }

    private fun renderEntries() {
        listContainer.removeAllViews()
        val shown = if (filterQuery.isEmpty()) {
            lastEntries
        } else {
            val q = filterQuery.lowercase()
            lastEntries.filter { entry ->
                entry.expression.lowercase().contains(q) ||
                    entry.readingKana.orEmpty().lowercase().contains(q) ||
                    entry.meaning.lowercase().contains(q) ||
                    ItemSearch.matches(entry.expression, entry.readingKana.orEmpty(), filterQuery)
            }
        }
        if (shown.isEmpty()) {
            listContainer.addView(TextView(activity).apply {
                text = activity.getString(
                    if (lastEntries.isEmpty()) R.string.user_dictionary_empty else R.string.no_extracted_items,
                )
                textSize = 14f
                setPadding(8, 24, 8, 24)
            })
            return
        }
        for (entry in shown) {
            listContainer.addView(buildRow(entry))
        }
    }

    private fun buildRow(entry: UserWord): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 14, 8, 14)
            isClickable = true
            isFocusable = true
        }
        row.setBackgroundResource(android.R.drawable.list_selector_background)
        val rowText = StringBuilder(entry.expression)
        if (!entry.readingKana.isNullOrBlank()) rowText.append("（").append(entry.readingKana).append("）")
        rowText.append("  —  ").append(entry.meaning.ifBlank { "—" })
        row.addView(TextView(activity).apply {
            textSize = 15f
            text = rowText.toString()
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        row.setOnClickListener {
            activity.startActivity(
                WordGrammarDetailActivity.newIntent(
                    context = activity,
                    occurrenceId = -1L,
                    languageTag = LanguageTag.JAPANESE,
                    itemType = ItemType.WORD,
                    expression = entry.expression,
                ),
            )
        }
        return row
    }

    private fun confirmDelete(entry: UserWord) {
        if (busy) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.user_word_delete_title)
            .setMessage(activity.getString(R.string.user_word_delete_message) + "\n\n" + entry.expression)
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.word_editor_delete) { _, _ ->
                busy = true
                ioExecutor.execute {
                    val removed = miningRepository.deleteUserWord(LanguageTag.JAPANESE, entry.expression)
                    activity.runOnUiThread {
                        busy = false
                        if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                        if (removed) {
                            Toast.makeText(activity, R.string.user_word_saved, Toast.LENGTH_SHORT).show()
                            loadEntries()
                            onCorpusChanged()
                            UndoUi.maybeShow(undoAnchor, miningRepository) {
                                loadEntries()
                                onCorpusChanged()
                            }
                        }
                    }
                }
            }
            .show()
    }

    /** Add (existing == null) or edit; re-tapping a row prefills (row -> dialog). */
    fun showEntryDialog(existing: UserWord? = null) {
        if (busy) return
        val expressionInput = EditText(activity).apply {
            hint = activity.getString(R.string.user_word_expression_hint)
            setText(existing?.expression.orEmpty())
            isSingleLine = true
            isEnabled = existing == null
        }
        val readingInput = EditText(activity).apply {
            hint = activity.getString(R.string.user_word_reading_hint)
            setText(existing?.readingKana.orEmpty())
            isSingleLine = true
        }
        val meaningInput = EditText(activity).apply {
            hint = activity.getString(R.string.user_word_meaning_hint)
            setText(existing?.meaning.orEmpty())
            isSingleLine = true
        }
        val notesInput = EditText(activity).apply {
            hint = activity.getString(R.string.user_word_notes_hint)
            setText(existing?.notes.orEmpty())
            isSingleLine = true
        }
        // R1a: shown on both create and edit; R2a: default checked on create, unchecked on edit.
        val reparseCheckBox = CheckBox(activity).apply {
            text = activity.getString(R.string.user_word_reparse_checkbox)
            isChecked = existing == null
            setPadding(0, 12, 0, 4)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 8)
            addView(expressionInput)
            addView(readingInput)
            addView(meaningInput)
            addView(notesInput)
            addView(reparseCheckBox)
        }
        val builder = AlertDialog.Builder(activity)
            .setTitle(if (existing == null) R.string.user_word_add else R.string.definition_edit_title)
            .setView(container)
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.btn_save_text) { _, _ ->
                val expr = expressionInput.text.toString().trim()
                if (expr.isEmpty()) return@setPositiveButton
                val reading = readingInput.text.toString().trim().ifEmpty { null }
                val meaning = meaningInput.text.toString().trim()
                val notes = notesInput.text.toString().trim().ifEmpty { null }
                val shouldReparse = reparseCheckBox.isChecked
                busy = true
                addButton.isEnabled = false
                if (!shouldReparse) {
                    ioExecutor.execute {
                        miningRepository.upsertUserWord(
                            LanguageTag.JAPANESE,
                            expr,
                            reading,
                            meaning,
                            notes,
                        )
                        activity.runOnUiThread {
                            busy = false
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            addButton.isEnabled = true
                            Toast.makeText(activity, R.string.user_word_saved, Toast.LENGTH_SHORT).show()
                            loadEntries()
                            onCorpusChanged()
                        }
                    }
                } else {
                    statusView.visibility = View.VISIBLE
                    val appCtx = activity.applicationContext
                    AppIo.pipeline.execute {
                        val result = runCatching {
                            MiningPipelineHolder.of(appCtx).saveUserWord(
                                languageTag = LanguageTag.JAPANESE,
                                expression = expr,
                                readingKana = reading,
                                meaning = meaning,
                                notes = notes,
                                reparseMatches = true,
                            )
                        }
                        activity.runOnUiThread {
                            busy = false
                            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                            addButton.isEnabled = true
                            statusView.visibility = View.GONE
                            val summary = result.getOrNull()
                            val msg = when {
                                summary == null -> activity.getString(R.string.user_word_reparse_failed)
                                summary.matchedSentences == 0 -> activity.getString(R.string.user_word_reparse_none)
                                summary.changedSentences == 0 -> activity.getString(
                                    R.string.user_word_reparse_unchanged,
                                    summary.matchedSentences,
                                )
                                else -> activity.getString(
                                    R.string.user_word_reparse_done,
                                    summary.changedSentences,
                                    summary.addedOccurrences,
                                    summary.removedOccurrences,
                                )
                            }
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            loadEntries()
                            onCorpusChanged()
                            if (summary != null && summary.hasCorpusChanges) {
                                UndoUi.maybeShow(undoAnchor, miningRepository) {
                                    loadEntries()
                                    onCorpusChanged()
                                }
                            }
                        }
                    }
                }
            }
        if (existing != null) {
            builder.setNeutralButton(R.string.word_editor_delete) { _, _ ->
                confirmDelete(existing)
            }
        }
        builder.show()
    }
}
