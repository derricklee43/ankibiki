package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TabNavigationStateTest {

    @Test
    fun defaultsToMiningTabWithEmptyHistory() {
        val state = TabNavigationState()
        assertEquals(NavTab.MINE, state.currentTab)
        assertFalse(state.hasTabHistory)
        assertNull(state.popPreviousTab())
    }

    @Test
    fun switchingTabsRecordsHistoryAndPopsInReverseOrder() {
        val state = TabNavigationState(initialTab = NavTab.MINE)

        assertEquals(TabNavigationState.TapOutcome.SWITCHED, state.selectTab(NavTab.LOOKUP))
        assertEquals(NavTab.LOOKUP, state.currentTab)
        assertTrue(state.hasTabHistory)

        assertEquals(TabNavigationState.TapOutcome.SWITCHED, state.selectTab(NavTab.DICTIONARY))
        assertEquals(NavTab.DICTIONARY, state.currentTab)
        assertEquals(listOf(NavTab.MINE, NavTab.LOOKUP), state.visitHistory)

        assertEquals(NavTab.LOOKUP, state.popPreviousTab())
        assertEquals(NavTab.LOOKUP, state.currentTab)

        assertEquals(NavTab.MINE, state.popPreviousTab())
        assertEquals(NavTab.MINE, state.currentTab)
        assertFalse(state.hasTabHistory)

        assertNull(state.popPreviousTab())
    }

    @Test
    fun retappingCurrentTabRequestsPopToRootWithoutMutatingHistory() {
        val state = TabNavigationState(initialTab = NavTab.MINE)
        state.selectTab(NavTab.LOOKUP)

        assertEquals(TabNavigationState.TapOutcome.POP_TO_ROOT, state.selectTab(NavTab.LOOKUP))
        assertEquals(NavTab.LOOKUP, state.currentTab)
        assertEquals(listOf(NavTab.MINE), state.visitHistory)
    }

    @Test
    fun historyIsBoundedAndRestorable() {
        val state = TabNavigationState(initialTab = NavTab.MINE, maxHistory = 3)
        state.selectTab(NavTab.LOOKUP)
        state.selectTab(NavTab.DICTIONARY)
        state.selectTab(NavTab.MINE)
        state.selectTab(NavTab.LOOKUP)

        assertEquals(listOf(NavTab.LOOKUP, NavTab.DICTIONARY, NavTab.MINE), state.visitHistory)

        val restored = TabNavigationState()
        restored.restore(state.currentTab, state.visitHistory)
        assertEquals(NavTab.LOOKUP, restored.currentTab)
        assertEquals(listOf(NavTab.LOOKUP, NavTab.DICTIONARY, NavTab.MINE), restored.visitHistory)
    }
}
