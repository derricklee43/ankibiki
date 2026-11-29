package com.derricklee.ankidict

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager

/**
 * Per-tab Fragment back-stack host inside [MainActivity].
 *
 * Each of the three primary tabs ([NavTab.LOOKUP], [NavTab.MINE], [NavTab.DICTIONARY]) owns one
 * [TabHostFragment]. [MainActivity] switches between them via `show`/`hide` + `setMaxLifecycle`
 * so each tab retains its view hierarchy, scroll position, and full child back stack without
 * clearing or flickering on tab change.
 */
class TabHostFragment : Fragment() {

    val tab: NavTab
        get() = arguments?.getString(ARG_TAB)
            ?.let { runCatching { NavTab.valueOf(it) }.getOrNull() }
            ?: NavTab.MINE

    private var pendingLookupQuery: String? = null

    val canPop: Boolean
        get() = isAdded && childFragmentManager.backStackEntryCount > 0

    val currentChild: Fragment?
        get() = if (isAdded) childFragmentManager.findFragmentById(R.id.tabFragmentContainer) else null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tab_host, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        childFragmentManager.addOnBackStackChangedListener {
            (activity as? AppNavigator)?.syncBackHandling()
        }
        if (childFragmentManager.findFragmentById(R.id.tabFragmentContainer) == null) {
            val root = createRootFragment(tab)
            childFragmentManager.beginTransaction()
                .setReorderingAllowed(true)
                .replace(R.id.tabFragmentContainer, root)
                .commitNow()
        }
        pendingLookupQuery?.let { q ->
            pendingLookupQuery = null
            deliverLookupQuery(q)
        }
        (activity as? AppNavigator)?.syncBackHandling()
    }

    fun push(fragment: Fragment) {
        if (!isAdded) return
        childFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(R.id.tabFragmentContainer, fragment)
            .addToBackStack(null)
            .commit()
    }

    fun pop(): Boolean {
        if (!canPop) return false
        childFragmentManager.popBackStack()
        return true
    }

    fun popToRoot(): Boolean {
        if (!canPop) return false
        childFragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        return true
    }

    fun deliverLookupQuery(query: String) {
        if (!isAdded) {
            pendingLookupQuery = query
            return
        }
        if (canPop) {
            childFragmentManager.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        }
        val root = childFragmentManager.findFragmentById(R.id.tabFragmentContainer) as? LookupFragment
        if (root != null) {
            root.setLookupQuery(query)
        } else {
            pendingLookupQuery = query
        }
    }

    private fun createRootFragment(navTab: NavTab): Fragment = when (navTab) {
        NavTab.LOOKUP -> LookupFragment()
        NavTab.MINE -> MiningDashboardFragment()
        NavTab.DICTIONARY -> DictionaryFragment()
    }

    companion object {
        private const val ARG_TAB = "arg_tab"

        fun newInstance(tab: NavTab): TabHostFragment = TabHostFragment().apply {
            arguments = Bundle().apply { putString(ARG_TAB, tab.name) }
        }
    }
}
