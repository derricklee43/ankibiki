package com.derricklee.ankidict

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.format.DateFormat
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityStremioConsoleBinding
import com.derricklee.ankidict.databinding.ItemStremioTokenRowBinding
import com.derricklee.ankidict.databinding.PopupSettingsBinding

/**
 * Stremio Mining Console Fragment hosted inside a [TabHostFragment] back stack.
 * Uses [MainActivity]'s global mining progress banner instead of a local duplicate.
 */
class StremioConsoleFragment : Fragment() {

    private var _binding: ActivityStremioConsoleBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var prefs: StremioPrefs
    private lateinit var client: StremioClient
    private val rows = ArrayList<StremioLibraryItem>()
    private lateinit var adapter: ConsoleAdapter
    private lateinit var recentClipsAdapter: VideoClipThumbnailAdapter
    @Volatile private var syncing = false
    @Volatile private var linkDialogCancelled = false
    private var linkDialog: AlertDialog? = null

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        miningRepository = MiningRepository(ctx)
        prefs = StremioPrefs(ctx)
        client = StremioClient(UrlStremioTransport())
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityStremioConsoleBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        adapter = ConsoleAdapter()
        binding.consoleList.layoutManager = GridLayoutManager(ctx, LIBRARY_GRID_COLUMNS)
        binding.consoleList.adapter = adapter

        recentClipsAdapter = VideoClipThumbnailAdapter { clip ->
            navigator?.push(
                SentenceDetailFragment.newInstance(
                    photoId = -1L,
                    sentence = clip.sentence,
                    languageTag = clip.languageTag,
                    mediaId = clip.mediaId,
                ),
            )
        }
        binding.recentClipsRecyclerView.layoutManager = GridLayoutManager(ctx, RECENT_CLIPS_LIMIT)
        binding.recentClipsRecyclerView.adapter = recentClipsAdapter
        binding.seeAllClipsButton.setOnClickListener {
            navigator?.push(VideoClipLibraryFragment())
        }

        binding.backButton.setOnClickListener { navigator?.pop() }
        binding.settingsButton.setOnClickListener { showSettingsMenu() }

        AppIo.io.execute {
            val cached = miningRepository.loadStremioLibrary()
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                rows.clear()
                rows.addAll(cached)
                adapter.notifyDataSetChanged()
            }
        }
        startSync()
    }

    override fun onResume() {
        super.onResume()
        loadRecentClips()
    }

    override fun onDestroyView() {
        linkDialogCancelled = true
        linkDialog?.dismiss()
        linkDialog = null
        _binding = null
        super.onDestroyView()
    }

    override fun onDestroy() {
        if (::miningRepository.isInitialized) miningRepository.close()
        super.onDestroy()
    }

    private fun loadRecentClips() {
        val appCtx = context?.applicationContext ?: return
        AppIo.io.execute {
            val clips = miningRepository.getSavedVideoClipsFiltered()
                .filter { it.hasValidFiles(appCtx) }
                .take(RECENT_CLIPS_LIMIT)
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                recentClipsAdapter.submitList(clips)
                b.emptyRecentClipsText.visibility = if (clips.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun statusSummary(): String {
        val ctx = context ?: return ""
        val auth = prefs.authKey != null
        return buildString {
            append(if (auth) "Stremio: linked" else "Stremio: not linked")
            when {
                syncing -> append("\nsyncing…")
                prefs.lastSyncAt > 0 -> {
                    append("\nlast sync ")
                    append(DateFormat.getTimeFormat(ctx).format(prefs.lastSyncAt))
                }
            }
        }
    }

    private fun showSettingsMenu() {
        val ctx = context ?: return
        val b = _binding ?: return
        val popupBinding = PopupSettingsBinding.inflate(layoutInflater)
        var popup: PopupWindow? = null

        val statusView = TextView(ctx).apply {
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
        popup.showAsDropDown(b.settingsButton)
    }

    private fun startSync() {
        if (syncing) return
        syncing = true
        val existing = prefs.authKey
        if (existing != null) {
            fetchAndStore(existing)
            return
        }
        AppIo.io.execute {
            val created = runCatching { client.linkCreate() }
                .getOrElse { e ->
                    doneOnUiThread("link create failed: ${e.message?.take(140)}")
                    return@execute
                }
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                showLinkDialog(created.first, created.second)
            }
        }
    }

    private fun showLinkDialog(code: String, link: String) {
        val ctx = context ?: return
        linkDialogCancelled = false
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Link Stremio account ($code)")
            .setMessage(
                "Open this in a browser signed into your Stremio account " +
                    "(it redirects to stremio.com/login?code=$code):\n\n$link\n\n" +
                    "Or scan the QR at the qrcode URL shown in logcat. This screen " +
                    "keeps polling; you can also approve later and hit 同期 again.",
            )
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
            activity?.runOnUiThread {
                if (linkDialog === dialog && dialog.isShowing) dialog.dismiss()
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
                val log: (String) -> Unit = { m -> Log.i("StremioSync", m) }
                val library = client.fetchLibrary(authKey, log)
                val addons = client.fetchAddonCollection(authKey, log)
                val now = System.currentTimeMillis()
                if (library.isNotEmpty()) {
                    miningRepository.replaceStremioLibrary(library, now)
                } else {
                    Log.w("StremioSync", "library returned 0 rows; keeping previous cache")
                }
                if (addons.isNotEmpty()) {
                    miningRepository.replaceStremioAddons(addons, now)
                } else {
                    Log.w("StremioSync", "addons returned 0 rows; keeping previous cache")
                }
                for (item in library) {
                    miningRepository.saveStremioWatchSnapshot(item.baseId, item.state, now)
                }
                prefs.lastSyncAt = now
                val fresh = miningRepository.loadStremioLibrary()
                activity?.runOnUiThread {
                    syncing = false
                    if (!isAdded || _binding == null) return@runOnUiThread
                    rows.clear()
                    rows.addAll(fresh)
                    adapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                doneOnUiThread("sync failed: ${e.message?.take(140)}")
            }
        }
    }

    private fun doneOnUiThread(message: String) {
        activity?.runOnUiThread {
            syncing = false
            val ctx = context ?: return@runOnUiThread
            if (!isAdded || _binding == null) return@runOnUiThread
            Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun promptRdToken() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "Real-Debrid API token (account page → Info → API key)"
            setText(prefs.rdToken.orEmpty())
        }
        AlertDialog.Builder(ctx)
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

    private fun promptJimakuKey() {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "Jimaku API key (jimaku.cc → account page → API key)"
            setText(prefs.jimakuKey.orEmpty())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(ctx)
            .setTitle("Jimaku key")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                prefs.jimakuKey = input.text.toString().trim().takeIf { it.isNotEmpty() }
            }
            .setNegativeButton("Clear") { _, _ ->
                prefs.jimakuKey = null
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
                val appCtx = holder.itemView.context.applicationContext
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
                navigator?.push(
                    StremioEpisodesFragment.newInstance(
                        baseId = item.baseId,
                        mediaType = item.type,
                        showName = item.name,
                    ),
                )
            }
        }

        private fun fmtOffset(raw: Long): String {
            val seconds = if (raw > 100_000) raw / 1000 else raw
            return "%d:%02d".format(seconds / 60, seconds % 60)
        }
    }

    companion object {
        private const val RECENT_CLIPS_LIMIT = 3
        private const val LIBRARY_GRID_COLUMNS = 3
    }
}
