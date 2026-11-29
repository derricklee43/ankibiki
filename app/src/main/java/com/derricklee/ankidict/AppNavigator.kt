package com.derricklee.ankidict

import androidx.fragment.app.Fragment

/**
 * Primary bottom-navigation tabs hosted by [MainActivity].
 */
enum class NavTab(val menuItemId: Int, val tag: String) {
    LOOKUP(R.id.nav_lookup, "tab_lookup"),
    MINE(R.id.nav_mine, "tab_mine"),
    DICTIONARY(R.id.nav_dictionary, "tab_dictionary");

    companion object {
        fun fromMenuItemId(id: Int): NavTab? = entries.firstOrNull { it.menuItemId == id }
    }
}

/**
 * Pure, JVM-testable state machine for chronological tab-visit history and pop-to-root behavior.
 *
 * Each tab keeps its own independent Fragment back stack inside its [TabHostFragment].
 * Switching tabs never clears any tab's local stack; swiping back pops the active tab's stack
 * first, and when at that tab's root, pops [TabNavigationState] to return to the previous tab.
 */
class TabNavigationState(
    initialTab: NavTab = NavTab.MINE,
    private val maxHistory: Int = 20,
) {
    enum class TapOutcome { SWITCHED, POP_TO_ROOT }

    var currentTab: NavTab = initialTab
        private set

    private val history = ArrayDeque<NavTab>()

    val visitHistory: List<NavTab> get() = history.toList()
    val hasTabHistory: Boolean get() = history.isNotEmpty()

    fun selectTab(target: NavTab): TapOutcome {
        if (target == currentTab) return TapOutcome.POP_TO_ROOT
        if (history.size >= maxHistory) history.removeFirst()
        history.addLast(currentTab)
        currentTab = target
        return TapOutcome.SWITCHED
    }

    fun popPreviousTab(): NavTab? {
        val previous = history.removeLastOrNull() ?: return null
        currentTab = previous
        return previous
    }

    fun restore(current: NavTab, savedHistory: List<NavTab>) {
        currentTab = current
        history.clear()
        savedHistory.takeLast(maxHistory).forEach { history.addLast(it) }
    }
}

/**
 * Host navigation contract implemented by [MainActivity] and used by all hosted Fragments.
 */
interface AppNavigator {
    fun push(fragment: Fragment)
    fun pop()
    fun openAnkiLookup(query: String)
    fun selectTab(tab: NavTab)
    fun setBottomNavHiddenByScreen(hidden: Boolean)
    fun syncBackHandling()
}

/**
 * Implemented by hosted Fragments that react to live [MiningJobQueue] updates (e.g. disabling the
 * scan button while a photo scan is queued, or refreshing dashboards when a job completes).
 */
interface MiningQueueObserver {
    fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot, jobJustFinished: Boolean)
}
