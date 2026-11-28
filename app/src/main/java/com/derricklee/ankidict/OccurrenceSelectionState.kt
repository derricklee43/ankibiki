package com.derricklee.ankidict

/**
 * Pure-Kotlin multiselect state for the occurrences list in [ExtractedListActivity].
 *
 * Selection is keyed by `occurrenceId` so individual occurrences of the same word can be
 * toggled independently for occurrence-level actions (`既読`, `削除`), while item-level
 * batch actions (`非表示`, `アーカイブ`, `再表示`, `フォルダ`) project the selected rows
 * onto deduplicated [CanonicalItemKey]s in display order.
 */
class OccurrenceSelectionState {

    var isSelectionMode: Boolean = false
        private set

    private val selected = LinkedHashSet<Long>()

    val selectedIds: Set<Long>
        get() = selected.toSet()

    val selectedCount: Int
        get() = selected.size

    fun enter(initialOccurrenceId: Long? = null) {
        isSelectionMode = true
        if (initialOccurrenceId != null) {
            selected.add(initialOccurrenceId)
        }
    }

    fun exit() {
        isSelectionMode = false
        selected.clear()
    }

    fun toggle(occurrenceId: Long) {
        if (!isSelectionMode) {
            isSelectionMode = true
            selected.add(occurrenceId)
            return
        }
        if (!selected.remove(occurrenceId)) {
            selected.add(occurrenceId)
        }
    }

    /** True iff [visibleIds] is non-empty and every visible row is currently selected. */
    fun allVisibleSelected(visibleIds: Collection<Long>): Boolean =
        visibleIds.isNotEmpty() && visibleIds.all { it in selected }

    /**
     * Toggles selection over the currently visible (post-search, post-filter) rows:
     * - If all visible rows are selected, unselects those visible rows.
     * - Otherwise selects every visible row.
     */
    fun toggleSelectAll(visibleIds: Collection<Long>) {
        if (!isSelectionMode) isSelectionMode = true
        if (visibleIds.isEmpty()) return
        if (allVisibleSelected(visibleIds)) {
            selected.removeAll(visibleIds.toSet())
        } else {
            selected.addAll(visibleIds)
        }
    }

    /** Prunes selected ids that are no longer present in the loaded dataset. */
    fun retainValid(validIds: Collection<Long>) {
        if (selected.isEmpty()) return
        selected.retainAll(validIds.toSet())
    }

    fun selectedRows(allRows: List<ExtractedOccurrenceRow>): List<ExtractedOccurrenceRow> =
        if (selected.isEmpty()) emptyList() else allRows.filter { it.occurrenceId in selected }

    fun selectedOccurrenceIds(allRows: List<ExtractedOccurrenceRow>): List<Long> =
        selectedRows(allRows).map { it.occurrenceId }

    fun selectedCanonicalKeys(allRows: List<ExtractedOccurrenceRow>): List<CanonicalItemKey> =
        selectedRows(allRows).map { it.canonicalKey() }.distinct()
}
