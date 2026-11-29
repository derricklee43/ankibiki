package com.derricklee.ankidict

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityStremioConsoleBinding
import com.derricklee.ankidict.databinding.ItemStremioTokenRowBinding
import com.derricklee.ankidict.databinding.PopupSettingsBinding

/**
 * Stremio Mining Console entry screen (design §3): mirrors the cloud library locally.
 * AUTH first run: link flow shows the code; the user approves in any signed-in Stremio
 * client (S0-A). No device polling spam: sync happens only on button press.
 */
class StremioConsoleActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStremioConsoleBinding
    private lateinit var miningRepository: MiningRepository
    private lateinit var prefs: StremioPrefs
    private lateinit var client: StremioClient
    private var rows = ArrayList<StremioLibraryItem>()
    private lateinit var adapter: ConsoleAdapter
    private lateinit var recentClipsAdapter: VideoClipThumbnailAdapter
    private lateinit var miningBannerController: MiningProgressBannerController
    @Volatile private var syncing = false
    @Volatile private var linkDialogCancelled = false
    private var linkDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStremioConsoleBinding.inflate(layoutInflater)
        setContentView(binding.root)
        val baseLeft = binding.root.paddingLeft
        val baseTop = binding.root.paddingTop
        val baseRight = binding.root.paddingRight
        val baseBottom = binding.root.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val i = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            v.setPadding(baseLeft + i.left, baseTop + i.top, baseRight + i.right, baseBottom + i.bottom)
            insets
        }
        miningRepository = MiningRepository(this)
        prefs = StremioPrefs(this)
        client = StremioClient(UrlStremioTransport())

        adapter = ConsoleAdapter()
        binding.consoleList.layoutManager = GridLayoutManager(this, LIBRARY_GRID_COLUMNS)
        binding.consoleList.adapter = adapter

        recentClipsAdapter = VideoClipThumbnailAdapter { clip ->
            startActivity(
                SentenceDetailActivity.newIntent(
                    context = this,
                    photoId = -1L,
                    sentence = clip.sentence,
                    languageTag = clip.languageTag,
                    mediaId = clip.mediaId,
                ),
            )
        }
        binding.recentClipsRecyclerView.layoutManager = GridLayoutManager(this, RECENT_CLIPS_LIMIT)
        binding.recentClipsRecyclerView.adapter = recentClipsAdapter
        binding.seeAllClipsButton.setOnClickListener {
            startActivity(Intent(this, VideoClipLibraryActivity::class.java))
        }

        binding.backButton.setOnClickListener { finish() }
        binding.settingsButton.setOnClickListener { showSettingsMenu() }
        MiningJobQueue.recoverInterruptedIfNeeded(this)
        miningBannerController = MiningProgressBannerController(
            activity = this,
            binding = binding.miningProgressBanner,
        )
        AppIo.io.execute {
            val cached = miningRepository.loadStremioLibrary()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                rows.clear(); rows.addAll(cached); adapter.notifyDataSetChanged()
            }
        }
        startSync()
    }

    override fun onStart() {
        super.onStart()
        miningBannerController.start()
    }

    override fun onStop() {
        miningBannerController.stop()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        loadRecentClips()
    }

    override fun onDestroy() {
        miningRepository.close()
        super.onDestroy()
    }

    private fun loadRecentClips() {
        val appCtx = applicationContext
        AppIo.io.execute {
            val clips = miningRepository.getSavedVideoClipsFiltered()
                .filter { it.hasValidFiles(appCtx) }
                .take(RECENT_CLIPS_LIMIT)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                recentClipsAdapter.submitList(clips)
                binding.emptyRecentClipsText.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun statusSummary(): String {
        val auth = prefs.authKey != null
        return buildString {
            append(if (auth) "Stremio: linked" else "Stremio: not linked")
            when {
                syncing -> append("\nsyncing…")
                prefs.lastSyncAt > 0 -> {
                    append("\nlast sync ")
                    append(android.text.format.DateFormat.getTimeFormat(this@StremioConsoleActivity)
                        .format(prefs.lastSyncAt))
                }
            }
        }
    }

    private fun showSettingsMenu() {
        val popupBinding = PopupSettingsBinding.inflate(layoutInflater)
        var popup: PopupWindow? = null

        val statusView = TextView(this).apply {
            text = statusSummary()
            textSize = 13f
            setTextColor(0xFF444444.toInt())
            setPadding(0, 4, 0, 12)
        }
        popupBinding.togglesContainer.addView(statusView)

        fun addTokenRow(labelRes: Int, token: String?, onUpdate: () -> Unit) {
            val row = ItemStremioTokenRowBinding.inflate(layoutInflater, popupBinding.togglesContainer, true)
            row.tokenNameText.setText(labelRes)
            row.tokenValueText.text = token?.let { StremioPrefs.mask(it) }
                ?: getString(R.string.stremio_token_unset)
            row.tokenUpdateButton.setOnClickListener {
                popup?.dismiss()
                onUpdate()
            }
        }

        addTokenRow(R.string.stremio_rd_token, prefs.rdToken) { promptRdToken() }
        addTokenRow(R.string.stremio_jimaku_key, prefs.jimakuKey) { promptJimakuKey() }

        popup = PopupWindow(
            popupBinding.root,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply { isOutsideTouchable = true }
        popup.showAsDropDown(binding.settingsButton)
    }

    private fun startSync() {
        if (syncing) return
        syncing = true
        val existing = prefs.authKey
        if (existing != null) {
            fetchAndStore(existing)
            return
        }
        // link flow first: network off-main, dialog ON main (AlertDialog cannot be
        // created on a worker thread -- the v1 crash "Can't create handler inside
        // thread" was exactly this; user-reported 2026-11-23)
        AppIo.io.execute {
            val created = runCatching { client.linkCreate() }
                .getOrElse { e ->
                    doneOnUiThread("link create failed: ${e.message?.take(140)}")
                    return@execute
                }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                showLinkDialog(created.first, created.second)
            }
        }
    }

    private fun showLinkDialog(code: String, link: String) {
        linkDialogCancelled = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("Link Stremio account ($code)")
            .setMessage("Open this in a browser signed into your Stremio account " +
                "(it redirects to stremio.com/login?code=$code):\n\n$link\n\n" +
                "Or scan the QR at the qrcode URL shown in logcat. This screen " +
                "keeps polling; you can also approve later and hit 同期 again.")
            .setOnCancelListener { linkDialogCancelled = true }
            .create()
        linkDialog = dialog
        dialog.show()
        AppIo.io.execute {
            var confirmed: String? = null
            for (i in 0 until 40) {
                Thread.sleep(3_000)
                confirmed = client.linkPoll(code)
                if (confirmed != null || linkDialogCancelled) break
            }
            val key = confirmed
            runOnUiThread {
                if (linkDialog === dialog && dialog.isShowing()) dialog.dismiss()
            }
            linkDialog = null
            if (key != null) {
                prefs.authKey = key
                fetchAndStore(key)
            } else {
                doneOnUiThread("link cancelled/unconfirmed")
            }
        }
    }

    private fun fetchAndStore(authKey: String) {
        AppIo.io.execute {
            try {
                val log: (String) -> Unit = { m -> android.util.Log.i("StremioSync", m) }
                val library = client.fetchLibrary(authKey, log)
                val addons = client.fetchAddonCollection(authKey, log)
                val now = System.currentTimeMillis()
                // A transient empty/200-with-no-rows response must never
                // destructively downgrade a working cache (real bug class found
                // 2026-11-23: replace = DELETE-all+insert; empty result on
                // hiccup wiped addons -> "no meta addon cached" after a sync
                // that had previously worked). Keep the last good snapshot.
                if (library.isNotEmpty()) {
                    miningRepository.replaceStremioLibrary(library, now)
                } else {
                    android.util.Log.w("StremioSync",
                        "library returned 0 rows; keeping previous cache")
                }
                if (addons.isNotEmpty()) {
                    miningRepository.replaceStremioAddons(addons, now)
                } else {
                    android.util.Log.w("StremioSync",
                        "addons returned 0 rows; keeping previous cache")
                }
                for (item in library) {
                    miningRepository.saveStremioWatchSnapshot(item.baseId, item.state, now)
                }
                prefs.lastSyncAt = now
                val fresh = miningRepository.loadStremioLibrary()
                runOnUiThread {
                    syncing = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    rows.clear(); rows.addAll(fresh)
                    adapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                doneOnUiThread("sync failed: ${e.message?.take(140)}")
            }
        }
    }

    private fun doneOnUiThread(message: String) {
        runOnUiThread {
            syncing = false
            if (isFinishing || isDestroyed) return@runOnUiThread
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun promptRdToken() {
        val input = EditText(this).apply {
            hint = "Real-Debrid API token (account page → Info → API key)"
            setText(prefs.rdToken.orEmpty())
        }
        AlertDialog.Builder(this)
            .setTitle("Real-Debrid token")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.rdToken = input.text.toString().trim().takeIf { it.isNotEmpty() }
            }
            .setNegativeButton("Clear") { _, _ ->
                prefs.rdToken = null
            }
            .show()
    }

    /** Jimaku builtin-source key (spikes/007). Same prefs custody as rdToken:
     *  prefs live outside the sqlite file, hence outside every bundle contract;
     *  only masked presence is ever displayed or logged. */
    private fun promptJimakuKey() {
        val input = EditText(this).apply {
            hint = "Jimaku API key (jimaku.cc → account page → API key)"
            setText(prefs.jimakuKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("Jimaku key")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.jimakuKey = input.text.toString().trim().takeIf { it.isNotEmpty() }
            }
            .setNegativeButton("Clear") { _, _ ->
                prefs.jimakuKey = null
                // clearing the secret must also drop cached entry ids? No: cache
                // holds NO secrets (entry ids are public), it survives key changes.
            }
            .show()
    }

    private inner class ConsoleAdapter : RecyclerView.Adapter<ConsoleAdapter.VH>() {
        private val mainHandler = Handler(Looper.getMainLooper())

        inner class VH(row: View) : RecyclerView.ViewHolder(row) {
            val poster: ImageView = row.findViewById(R.id.posterImage)
            val title: TextView = row.findViewById(R.id.stremioRowTitle)
            val meta: TextView = row.findViewById(R.id.stremioRowMeta)
            var boundBaseId: String = ""
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_stremio_library_row, parent, false),
        )

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = rows[position]
            holder.boundBaseId = item.baseId
            holder.title.text = item.name
            val state = item.state
            val epTag = state?.videoId?.let { AddonResources.regexEpisodeRef(it) }
                ?.let { "S${it.season}E${it.episode}" }
            val resume = if (state != null && state.timeOffset > 1) fmtOffset(state.timeOffset) else null
            holder.meta.text = listOfNotNull(epTag ?: item.type, resume).joinToString(" · ")

            val cached = StremioPosterCache.getMemoryCached(item.baseId)
            if (cached != null) {
                holder.poster.setImageBitmap(cached)
            } else {
                holder.poster.setImageDrawable(null)
                val appCtx = applicationContext
                val baseId = item.baseId
                val posterUrl = item.poster
                AppIo.thumbnails.execute {
                    val bmp = StremioPosterCache.loadOrDownload(appCtx, baseId, posterUrl)
                    mainHandler.post {
                        if (holder.boundBaseId == baseId) {
                            holder.poster.setImageBitmap(bmp)
                        }
                    }
                }
            }

            holder.itemView.setOnClickListener {
                startActivity(Intent(this@StremioConsoleActivity, StremioEpisodesActivity::class.java).apply {
                    putExtra("base_id", item.baseId)
                    putExtra("type", item.type)
                    putExtra("name", item.name)
                })
            }
        }

        private fun fmtOffset(raw: Long): String {
            // S0-A pins the unit; heuristic: treat > 100_000 as ms (web) else seconds.
            val seconds = if (raw > 100_000) raw / 1000 else raw
            return "%d:%02d".format(seconds / 60, seconds % 60)
        }
    }

    companion object {
        private const val RECENT_CLIPS_LIMIT = 3
        private const val LIBRARY_GRID_COLUMNS = 3
    }
}
