package com.derricklee.ankidict

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.derricklee.ankidict.databinding.ActivityMainBinding

/**
 * Single-Activity host managing the persistent bottom navigation bar, global mining progress
 * banner, and three independent per-tab [TabHostFragment] back stacks (引き | 採掘 | 辞書).
 */
class MainActivity : AppCompatActivity(), AppNavigator {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var miningRepository: MiningRepository
    private lateinit var miningBannerController: MiningProgressBannerController
    private var lastObservedQueueFinishedSeq: Long = 0L

    private val navState = TabNavigationState(initialTab = NavTab.MINE)
    private var updatingBottomNavSelection = false
    private var imeVisible = false
    private var bottomNavHiddenByScreen = false

    private val masterBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val activeHost = hostFor(navState.currentTab)
            if (activeHost != null && activeHost.pop()) {
                syncBackHandling()
                return
            }
            val prevTab = navState.popPreviousTab()
            if (prevTab != null) {
                showTab(prevTab)
                syncBottomNavSelection(prevTab)
                syncBackHandling()
                return
            }
            isEnabled = false
            onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!isTaskRoot &&
            intent?.action == Intent.ACTION_MAIN &&
            intent?.hasCategory(Intent.CATEGORY_LAUNCHER) == true
        ) {
            finish()
            return
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepository = SettingsRepository(this)
        miningRepository = MiningRepository(this)
        runOneShotMaintenance()

        MiningJobQueue.recoverInterruptedIfNeeded(this)
        lastObservedQueueFinishedSeq = MiningJobQueue.snapshot().finishedSeq
        miningBannerController = MiningProgressBannerController(
            activity = this,
            binding = binding.miningProgressBanner,
            onSnapshot = ::onMiningQueueSnapshot,
        )

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, bottomInset)
            updateBottomNavVisibility()
            WindowInsetsCompat.CONSUMED
        }

        val initialQuery = intent?.getStringExtra(EXTRA_INITIAL_QUERY)?.takeIf { it.isNotBlank() }
        if (savedInstanceState != null) {
            val restoredCurrent = savedInstanceState.getString(STATE_CURRENT_TAB)
                ?.let { runCatching { NavTab.valueOf(it) }.getOrNull() }
                ?: NavTab.MINE
            val restoredHistory = savedInstanceState.getStringArrayList(STATE_TAB_HISTORY)
                .orEmpty()
                .mapNotNull { runCatching { NavTab.valueOf(it) }.getOrNull() }
            navState.restore(restoredCurrent, restoredHistory)
        } else if (initialQuery != null) {
            navState.restore(NavTab.LOOKUP, emptyList())
        }

        setupBottomNavigation()
        onBackPressedDispatcher.addCallback(this, masterBackCallback)

        showTab(navState.currentTab)
        syncBottomNavSelection(navState.currentTab)
        syncBackHandling()

        if (initialQuery != null) {
            intent.removeExtra(EXTRA_INITIAL_QUERY)
            hostFor(NavTab.LOOKUP)?.deliverLookupQuery(initialQuery)
        }

        if (settingsRepository.isFloatingBubbleEnabled() && Settings.canDrawOverlays(this)) {
            FloatingBubbleService.startOrStop(this, true)
            if (!AnkiAccessibilityService.isServiceEnabled(this)) {
                Toast.makeText(this, R.string.accessibility_permission_needed, Toast.LENGTH_LONG).show()
                runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_CURRENT_TAB, navState.currentTab.name)
        outState.putStringArrayList(
            STATE_TAB_HISTORY,
            ArrayList(navState.visitHistory.map { it.name }),
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val query = intent.getStringExtra(EXTRA_INITIAL_QUERY)?.takeIf { it.isNotBlank() } ?: return
        intent.removeExtra(EXTRA_INITIAL_QUERY)
        openAnkiLookup(query)
    }

    override fun onStart() {
        super.onStart()
        miningBannerController.start()
    }

    override fun onStop() {
        miningBannerController.stop()
        super.onStop()
    }

    override fun onDestroy() {
        // NEVER shutdown AppIo lanes here: they are process-lifetime singletons.
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    // ---- AppNavigator ----

    override fun push(fragment: Fragment) {
        val host = ensureHost(navState.currentTab)
        host.push(fragment)
        syncBackHandling()
    }

    override fun pop() {
        val activeHost = hostFor(navState.currentTab)
        if (activeHost != null && activeHost.pop()) {
            syncBackHandling()
        } else {
            onBackPressedDispatcher.onBackPressed()
        }
    }

    override fun openAnkiLookup(query: String) {
        if (navState.currentTab != NavTab.LOOKUP) {
            navState.selectTab(NavTab.LOOKUP)
            showTab(NavTab.LOOKUP)
            syncBottomNavSelection(NavTab.LOOKUP)
        }
        val lookupHost = ensureHost(NavTab.LOOKUP)
        lookupHost.deliverLookupQuery(query)
        syncBackHandling()
    }

    override fun selectTab(tab: NavTab) {
        when (navState.selectTab(tab)) {
            TabNavigationState.TapOutcome.SWITCHED -> {
                showTab(tab)
                syncBottomNavSelection(tab)
            }
            TabNavigationState.TapOutcome.POP_TO_ROOT -> {
                hostFor(tab)?.popToRoot()
            }
        }
        syncBackHandling()
    }

    override fun setBottomNavHiddenByScreen(hidden: Boolean) {
        if (bottomNavHiddenByScreen == hidden) return
        bottomNavHiddenByScreen = hidden
        updateBottomNavVisibility()
    }

    override fun syncBackHandling() {
        val activeCanPop = hostFor(navState.currentTab)?.canPop == true
        masterBackCallback.isEnabled = activeCanPop || navState.hasTabHistory
    }

    // ---- Internal Tab Host Management ----

    private fun setupBottomNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            val targetTab = NavTab.fromMenuItemId(item.itemId) ?: return@setOnItemSelectedListener false
            if (updatingBottomNavSelection) return@setOnItemSelectedListener true
            when (navState.selectTab(targetTab)) {
                TabNavigationState.TapOutcome.SWITCHED -> showTab(targetTab)
                TabNavigationState.TapOutcome.POP_TO_ROOT -> hostFor(targetTab)?.popToRoot()
            }
            syncBackHandling()
            true
        }
        binding.bottomNav.setOnItemReselectedListener { item ->
            val targetTab = NavTab.fromMenuItemId(item.itemId) ?: return@setOnItemReselectedListener
            hostFor(targetTab)?.popToRoot()
            syncBackHandling()
        }
    }

    private fun syncBottomNavSelection(tab: NavTab) {
        if (binding.bottomNav.selectedItemId == tab.menuItemId) return
        updatingBottomNavSelection = true
        try {
            binding.bottomNav.selectedItemId = tab.menuItemId
        } finally {
            updatingBottomNavSelection = false
        }
    }

    private fun hostFor(tab: NavTab): TabHostFragment? =
        supportFragmentManager.findFragmentByTag(tab.tag) as? TabHostFragment

    private fun ensureHost(tab: NavTab): TabHostFragment {
        hostFor(tab)?.let { return it }
        val created = TabHostFragment.newInstance(tab)
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .add(R.id.tabHostContainer, created, tab.tag)
            .commitNow()
        return created
    }

    private fun showTab(targetTab: NavTab) {
        hideKeyboard()
        bottomNavHiddenByScreen = false
        updateBottomNavVisibility()

        val tx = supportFragmentManager.beginTransaction().setReorderingAllowed(true)
        var targetHost = hostFor(targetTab)
        if (targetHost == null) {
            targetHost = TabHostFragment.newInstance(targetTab)
            tx.add(R.id.tabHostContainer, targetHost, targetTab.tag)
        }
        for (tab in NavTab.entries) {
            val host = hostFor(tab) ?: continue
            if (tab == targetTab) {
                tx.show(host).setMaxLifecycle(host, Lifecycle.State.RESUMED)
            } else {
                tx.hide(host).setMaxLifecycle(host, Lifecycle.State.STARTED)
            }
        }
        tx.show(targetHost).setMaxLifecycle(targetHost, Lifecycle.State.RESUMED)
        tx.commitNow()
    }

    private fun updateBottomNavVisibility() {
        val shouldHide = imeVisible || bottomNavHiddenByScreen
        binding.bottomNav.visibility = if (shouldHide) View.GONE else View.VISIBLE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        currentFocus?.windowToken?.let { token ->
            imm.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot) {
        val jobJustFinished = snapshot.finishedSeq != lastObservedQueueFinishedSeq
        if (jobJustFinished) {
            lastObservedQueueFinishedSeq = snapshot.finishedSeq
        }
        for (tab in NavTab.entries) {
            val observer = hostFor(tab)?.currentChild as? MiningQueueObserver ?: continue
            observer.onMiningQueueSnapshot(snapshot, jobJustFinished)
        }
    }

    private fun runOneShotMaintenance() {
        val maintPrefs = getSharedPreferences("maintenance", Context.MODE_PRIVATE)
        if (!maintPrefs.getBoolean("nameplate_backfill_v9", false)) {
            AppIo.io.execute {
                runCatching {
                    miningRepository.backfillNameplateClaims(
                        inlineLexicon = runCatching { GateLexiconProvider.lexicon(this) }.getOrNull(),
                    )
                }
                maintPrefs.edit().putBoolean("nameplate_backfill_v9", true).apply()
            }
        }
        if (!maintPrefs.getBoolean("strip_lrm_entities_v1", false)) {
            AppIo.io.execute {
                runCatching { miningRepository.cleanSubtitleBidiEntitiesFromCorpus() }
                maintPrefs.edit().putBoolean("strip_lrm_entities_v1", true).apply()
            }
        }
        if (!maintPrefs.getBoolean("sync_user_defs_to_user_words_v1", false)) {
            AppIo.io.execute {
                val migrated = runCatching { miningRepository.migrateUserDefinitionsToUserWords() }.getOrDefault(0)
                maintPrefs.edit().putBoolean("sync_user_defs_to_user_words_v1", true).apply()
                if (migrated > 0) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            (hostFor(NavTab.DICTIONARY)?.currentChild as? DictionaryFragment)?.refreshDictionaryTab()
                        }
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_INITIAL_QUERY = "extra_initial_query"
        private const val STATE_CURRENT_TAB = "state_current_tab"
        private const val STATE_TAB_HISTORY = "state_tab_history"

        fun newLookupIntent(context: Context, query: String): Intent =
            Intent(context, MainActivity::class.java).apply {
                putExtra(EXTRA_INITIAL_QUERY, query)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
    }
}
