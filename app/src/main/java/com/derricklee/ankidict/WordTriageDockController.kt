package com.derricklee.ankidict

import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import com.derricklee.ankidict.databinding.ViewWordTriageDockBinding

/**
 * In-memory session store for `かな` / `意味` reveal state and last-loaded dock preview values so
 * navigating between Sentence View and Definition View keeps reveal state AND avoids a collapsed
 * Frame 1 flicker before SQLite finishes loading.
 */
internal object WordRevealSessionState {
    data class Key(
        val languageTag: LanguageTag,
        val itemType: ItemType,
        val expression: String,
    )

    data class WordDockPreview(
        val kana: String?,
        val meaning: String?,
        val hasCorpusActions: Boolean,
    )

    private val kanaRevealedKeys = mutableSetOf<Key>()
    private val meaningRevealedKeys = mutableSetOf<Key>()
    private val previews = mutableMapOf<Key, WordDockPreview>()

    fun isKanaRevealed(key: Key): Boolean = key in kanaRevealedKeys
    fun isMeaningRevealed(key: Key): Boolean = key in meaningRevealedKeys
    fun revealKana(key: Key) { kanaRevealedKeys.add(key) }
    fun revealMeaning(key: Key) { meaningRevealedKeys.add(key) }
    fun rememberPreview(key: Key, kana: String?, meaning: String?, hasCorpusActions: Boolean) {
        previews[key] = WordDockPreview(kana = kana, meaning = meaning, hasCorpusActions = hasCorpusActions)
    }
    fun getPreview(key: Key): WordDockPreview? = previews[key]
    fun clearForTests() {
        kanaRevealedKeys.clear()
        meaningRevealedKeys.clear()
        previews.clear()
    }
}

/**
 * Shared controller for the bottom elevated word dock (`view_word_triage_dock.xml`) used by both
 * [SentenceDetailFragment] and [WordGrammarDetailFragment].
 *
 * Keeps reveal chip styling, alignment against the leftmost action button, and cross-view reveal
 * state 100% consistent between Sentence View and Definition View.
 */
internal class WordTriageDockController(
    private val binding: ViewWordTriageDockBinding,
    private val backButton: View,
    private val titleView: TextView,
    private val languageTag: LanguageTag,
    private val itemType: ItemType,
    private val expression: String,
    private val alwaysShowMeaningSlot: Boolean,
    private val onOpenDetail: (() -> Unit)? = null,
    private val onEditMeaning: (() -> Unit)? = null,
    private val onMarkSeen: () -> Unit,
    private val onHide: () -> Unit,
    private val onArchive: () -> Unit,
    private val onFolder: () -> Unit,
) {
    private val key = WordRevealSessionState.Key(languageTag, itemType, expression)
    private var currentKana: String? = null
    private var currentMeaning: String? = null
    private var showButtonsRow: Boolean = false
    private var preDrawAlignmentPending = true
    private var preDrawSkipCount = 0

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        if (!preDrawAlignmentPending) return@OnPreDrawListener true
        val row = binding.wordDockButtonsRow
        val buttonsReady = row.visibility != View.VISIBLE || (0 until row.childCount).any { idx ->
            val child = row.getChildAt(idx)
            child.visibility == View.VISIBLE && child is TextView && child.width > 0
        }
        if (!buttonsReady) return@OnPreDrawListener true
        preDrawAlignmentPending = false
        val changed = alignHeaderAndReveal()
        if (changed && preDrawSkipCount < 2) {
            preDrawSkipCount++
            binding.root.requestLayout()
            false
        } else {
            true
        }
    }

    init {
        if (onOpenDetail != null) {
            val ctx = binding.root.context
            val tv = TypedValue()
            if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
                binding.wordRevealSection.setBackgroundResource(tv.resourceId)
            }
            binding.wordRevealSection.isClickable = true
            binding.wordRevealSection.isFocusable = true
            binding.wordRevealSection.setOnClickListener { onOpenDetail.invoke() }
            binding.openDetailChevron.visibility = View.VISIBLE
            binding.kanaValueText.setTextIsSelectable(false)
            binding.meaningValueText.setTextIsSelectable(false)
        } else {
            binding.wordRevealSection.background = null
            binding.wordRevealSection.isClickable = false
            binding.wordRevealSection.isFocusable = false
            binding.wordRevealSection.setOnClickListener(null)
            binding.openDetailChevron.visibility = View.GONE
            binding.kanaValueText.setTextIsSelectable(true)
            binding.meaningValueText.setTextIsSelectable(true)
        }

        binding.meaningEditChip.visibility = if (onEditMeaning != null) View.VISIBLE else View.GONE
        binding.meaningEditChip.setOnClickListener { onEditMeaning?.invoke() }

        binding.kanaRevealChip.setOnClickListener {
            WordRevealSessionState.revealKana(key)
            renderRevealViews()
        }
        binding.meaningRevealChip.setOnClickListener {
            WordRevealSessionState.revealMeaning(key)
            renderRevealViews()
        }

        binding.dockMarkSeenButton.setOnClickListener { onMarkSeen() }
        binding.dockHideButton.setOnClickListener { onHide() }
        binding.dockArchiveButton.setOnClickListener { onArchive() }
        binding.dockFolderButton.setOnClickListener { onFolder() }

        binding.wordDockButtonsRow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            alignHeaderAndReveal()
        }
        binding.root.viewTreeObserver.addOnPreDrawListener(preDrawListener)
        binding.root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                preDrawAlignmentPending = true
                preDrawSkipCount = 0
            }

            override fun onViewDetachedFromWindow(v: View) {
                if (v.viewTreeObserver.isAlive) {
                    v.viewTreeObserver.removeOnPreDrawListener(preDrawListener)
                }
            }
        })
    }

    /**
     * Synchronously populates the dock from the in-memory preview cache (or initial visibility
     * defaults) during `onViewCreated` so Frame 1 renders at its final height without popping in.
     */
    fun seedFromCache(
        showMarkSeen: Boolean,
        defaultShowCorpusActions: Boolean,
        markSeenEnabled: Boolean = true,
        markSeenAlpha: Float = 1.0f,
    ) {
        val cached = WordRevealSessionState.getPreview(key)
        applyState(
            kana = cached?.kana,
            meaning = cached?.meaning,
            showMarkSeen = showMarkSeen,
            markSeenEnabled = markSeenEnabled,
            markSeenAlpha = markSeenAlpha,
            showCorpusActions = cached?.hasCorpusActions ?: defaultShowCorpusActions,
            persistPreview = false,
        )
    }

    fun bindState(
        kana: String?,
        meaning: String?,
        showMarkSeen: Boolean,
        markSeenEnabled: Boolean,
        markSeenAlpha: Float,
        showCorpusActions: Boolean,
    ) {
        applyState(
            kana = kana,
            meaning = meaning,
            showMarkSeen = showMarkSeen,
            markSeenEnabled = markSeenEnabled,
            markSeenAlpha = markSeenAlpha,
            showCorpusActions = showCorpusActions,
            persistPreview = true,
        )
    }

    private fun applyState(
        kana: String?,
        meaning: String?,
        showMarkSeen: Boolean,
        markSeenEnabled: Boolean,
        markSeenAlpha: Float,
        showCorpusActions: Boolean,
        persistPreview: Boolean,
    ) {
        currentKana = kana
        currentMeaning = meaning
        if (persistPreview) {
            WordRevealSessionState.rememberPreview(key, kana, meaning, showCorpusActions)
        }

        binding.dockMarkSeenButton.visibility = if (showMarkSeen) View.VISIBLE else View.GONE
        if (showMarkSeen) {
            binding.dockMarkSeenButton.isEnabled = markSeenEnabled
            binding.dockMarkSeenButton.alpha = markSeenAlpha
        }
        binding.dockHideButton.visibility = if (showCorpusActions) View.VISIBLE else View.GONE
        binding.dockArchiveButton.visibility = if (showCorpusActions) View.VISIBLE else View.GONE
        binding.dockFolderButton.visibility = if (showCorpusActions) View.VISIBLE else View.GONE

        showButtonsRow = showMarkSeen || showCorpusActions
        binding.wordDockButtonsRow.visibility = if (showButtonsRow) View.VISIBLE else View.GONE
        renderRevealViews()
        preDrawAlignmentPending = true
        preDrawSkipCount = 0
        binding.wordDockButtonsRow.post { alignHeaderAndReveal() }
    }

    fun markKanaRevealed() {
        WordRevealSessionState.revealKana(key)
        renderRevealViews()
    }

    fun markMeaningRevealed() {
        WordRevealSessionState.revealMeaning(key)
        renderRevealViews()
    }

    fun setActionsEnabled(enabled: Boolean) {
        binding.dockMarkSeenButton.isEnabled = enabled
        binding.dockHideButton.isEnabled = enabled
        binding.dockArchiveButton.isEnabled = enabled
        binding.dockFolderButton.isEnabled = enabled
    }

    fun renderRevealViews() {
        val density = binding.root.resources.displayMetrics.density
        val kanaText = currentKana?.trim()?.takeIf { it.isNotEmpty() && it != "—" }
        val meaningText = currentMeaning?.trim()?.takeIf { it.isNotEmpty() && it != "—" }
        val showMeaningSlot = alwaysShowMeaningSlot || meaningText != null
        val anyReveal = kanaText != null || showMeaningSlot

        binding.wordRevealSection.visibility = if (anyReveal) View.VISIBLE else View.GONE
        binding.wordDockDivider.visibility = if (anyReveal && showButtonsRow) View.VISIBLE else View.GONE
        binding.root.visibility = if (anyReveal || showButtonsRow) View.VISIBLE else View.GONE

        if (kanaText == null) {
            binding.kanaRevealChip.visibility = View.GONE
            binding.kanaValueText.visibility = View.GONE
        } else if (WordRevealSessionState.isKanaRevealed(key)) {
            binding.kanaRevealChip.visibility = View.GONE
            binding.kanaValueText.visibility = View.VISIBLE
            binding.kanaValueText.text = kanaText
            TextLocales.apply(binding.kanaValueText, languageTag)
        } else {
            binding.kanaRevealChip.visibility = View.VISIBLE
            binding.kanaValueText.visibility = View.GONE
        }

        val meaningChipLp = binding.meaningRevealChip.layoutParams as? ViewGroup.MarginLayoutParams
        val targetChipTop = if (kanaText != null) (14 * density).toInt() else 0
        if (meaningChipLp != null && meaningChipLp.topMargin != targetChipTop) {
            meaningChipLp.topMargin = targetChipTop
            binding.meaningRevealChip.layoutParams = meaningChipLp
        }
        val meaningRowLp = binding.meaningRevealedRow.layoutParams as? ViewGroup.MarginLayoutParams
        val targetRowTop = if (kanaText != null) (10 * density).toInt() else 0
        if (meaningRowLp != null && meaningRowLp.topMargin != targetRowTop) {
            meaningRowLp.topMargin = targetRowTop
            binding.meaningRevealedRow.layoutParams = meaningRowLp
        }

        if (!showMeaningSlot) {
            binding.meaningRevealChip.visibility = View.GONE
            binding.meaningRevealedRow.visibility = View.GONE
        } else if (WordRevealSessionState.isMeaningRevealed(key)) {
            binding.meaningRevealChip.visibility = View.GONE
            binding.meaningRevealedRow.visibility = View.VISIBLE
            binding.meaningValueText.text = meaningText ?: "—"
            binding.meaningEditChip.visibility = if (onEditMeaning != null) View.VISIBLE else View.GONE
        } else {
            binding.meaningRevealChip.visibility = View.VISIBLE
            binding.meaningRevealedRow.visibility = View.GONE
        }
    }

    fun alignHeaderAndReveal(): Boolean {
        var changed = false
        val density = binding.root.resources.displayMetrics.density
        val dividerLeft = binding.wordDockDivider.left.takeIf { it > 0 } ?: (16 * density).toInt()
        val drawableBox = (backButton.width - backButton.paddingStart - backButton.paddingEnd)
            .takeIf { it > 0 } ?: (32 * density).toInt()
        val arrowInset = backButton.paddingStart + (drawableBox * 4f / 24f).toInt()
        val backLp = backButton.layoutParams as? ViewGroup.MarginLayoutParams
        val targetBackMargin = (dividerLeft - arrowInset).coerceAtLeast(0)
        if (backLp != null && backLp.marginStart != targetBackMargin) {
            backLp.marginStart = targetBackMargin
            backButton.layoutParams = backLp
            changed = true
        }
        val arrowVisualRight = dividerLeft + (drawableBox * 16f / 24f).toInt()
        val minTitleStart = arrowVisualRight + (10 * density).toInt()

        val row = binding.wordDockButtonsRow
        val revealSection = binding.wordRevealSection
        if (row.visibility != View.VISIBLE) {
            if (titleView.paddingStart != minTitleStart) {
                titleView.setPaddingRelative(minTitleStart, titleView.paddingTop, titleView.paddingEnd, titleView.paddingBottom)
                changed = true
            }
            if (revealSection.paddingStart != dividerLeft) {
                revealSection.setPaddingRelative(dividerLeft, revealSection.paddingTop, revealSection.paddingEnd, revealSection.paddingBottom)
                changed = true
            }
            return changed
        }
        val firstBtn = (0 until row.childCount)
            .map { row.getChildAt(it) }
            .firstOrNull { it.visibility == View.VISIBLE && it is TextView && it.width > 0 } as? TextView
            ?: return changed
        val textWidth = firstBtn.paint.measureText(firstBtn.text.toString())
        val btnTextLeft = (firstBtn.left + (firstBtn.width - textWidth) / 2f).toInt()
        val targetTitleStart = btnTextLeft.coerceAtLeast(minTitleStart)
        val targetRevealStart = btnTextLeft.coerceAtLeast(dividerLeft)
        if (titleView.paddingStart != targetTitleStart) {
            titleView.setPaddingRelative(targetTitleStart, titleView.paddingTop, titleView.paddingEnd, titleView.paddingBottom)
            changed = true
        }
        if (revealSection.paddingStart != targetRevealStart) {
            revealSection.setPaddingRelative(targetRevealStart, revealSection.paddingTop, revealSection.paddingEnd, revealSection.paddingBottom)
            changed = true
        }
        return changed
    }
}
