package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OccurrenceSelectionStateTest {

    private fun row(id: Long, expr: String, type: ItemType = ItemType.WORD) = ExtractedOccurrenceRow(
        occurrenceId = id,
        languageTag = LanguageTag.JAPANESE,
        itemType = type,
        expression = expr,
        deckName = null,
        occurrenceCount = 1,
        levelBadge = null,
        corpusRank = null,
        createdAt = id * 100L,
    )

    @Test
    fun enter_withInitialId_entersSelectionModeAndSelectsRow() {
        val state = OccurrenceSelectionState()
        assertFalse(state.isSelectionMode)
        state.enter(10L)
        assertTrue(state.isSelectionMode)
        assertEquals(setOf(10L), state.selectedIds)
        assertEquals(1, state.selectedCount)
    }

    @Test
    fun enter_withoutInitialId_entersModeWithZeroSelected() {
        val state = OccurrenceSelectionState()
        state.enter()
        assertTrue(state.isSelectionMode)
        assertEquals(0, state.selectedCount)
    }

    @Test
    fun toggle_addsAndRemovesIds_exitClearsState() {
        val state = OccurrenceSelectionState()
        state.toggle(1L)
        assertTrue(state.isSelectionMode)
        assertEquals(setOf(1L), state.selectedIds)

        state.toggle(2L)
        assertEquals(setOf(1L, 2L), state.selectedIds)

        state.toggle(1L)
        assertEquals(setOf(2L), state.selectedIds)

        state.exit()
        assertFalse(state.isSelectionMode)
        assertEquals(emptySet<Long>(), state.selectedIds)
    }

    @Test
    fun toggleSelectAll_operatesOnVisibleSubset() {
        val state = OccurrenceSelectionState()
        state.enter(1L)

        // Search narrows visible rows to [2, 3]
        assertFalse(state.allVisibleSelected(listOf(2L, 3L)))
        state.toggleSelectAll(listOf(2L, 3L))
        assertTrue(state.allVisibleSelected(listOf(2L, 3L)))
        assertEquals(setOf(1L, 2L, 3L), state.selectedIds)

        // Toggling again unselects visible [2, 3], leaving off-filter [1] intact
        state.toggleSelectAll(listOf(2L, 3L))
        assertFalse(state.allVisibleSelected(listOf(2L, 3L)))
        assertEquals(setOf(1L), state.selectedIds)
    }

    @Test
    fun allVisibleSelected_isFalseWhenVisibleEmpty() {
        val state = OccurrenceSelectionState()
        state.enter(1L)
        assertFalse(state.allVisibleSelected(emptyList()))
    }

    @Test
    fun retainValid_prunesIdsAbsentFromReloadedRows() {
        val state = OccurrenceSelectionState()
        state.enter(1L)
        state.toggle(2L)
        state.toggle(3L)

        state.retainValid(listOf(2L, 4L))
        assertEquals(setOf(2L), state.selectedIds)
    }

    @Test
    fun selectedCanonicalKeys_deduplicatesMultipleOccurrencesOfSameWord() {
        val rows = listOf(
            row(10L, "海賊"),
            row(11L, "冒険"),
            row(12L, "海賊"),
            row(13L, "仲間"),
        )
        val state = OccurrenceSelectionState()
        state.enter(10L)
        state.toggle(11L)
        state.toggle(12L)

        assertEquals(listOf(10L, 11L, 12L), state.selectedOccurrenceIds(rows))
        assertEquals(
            listOf(
                CanonicalItemKey(LanguageTag.JAPANESE, ItemType.WORD, "海賊"),
                CanonicalItemKey(LanguageTag.JAPANESE, ItemType.WORD, "冒険"),
            ),
            state.selectedCanonicalKeys(rows),
        )
    }
}
