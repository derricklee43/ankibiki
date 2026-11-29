package com.derricklee.ankidict

import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.derricklee.ankidict.databinding.ActivityStremioEpisodesBinding
import java.util.Locale

/**
 * Stremio show episodes Fragment hosted inside a [TabHostFragment] back stack.
 * Receives live queue updates from [MainActivity]'s global banner via [MiningQueueObserver].
 */
class StremioEpisodesFragment : Fragment(), MiningQueueObserver {

    private data class EpisodeRow(
        val episode: MetaEpisode,
        val watchedHint: Boolean,
        var selected: Boolean,
        val ledger: StremioLedgerRow?,
        val isResumeSlot: Boolean,
    )

    private var _binding: ActivityStremioEpisodesBinding? = null
    private val binding get() = _binding!!

    private lateinit var miningRepository: MiningRepository
    private lateinit var prefs: StremioPrefs
    private val rows = ArrayList<EpisodeRow>()
    private lateinit var adapter: EpisodeAdapter
    private var baseId = ""
    private var mediaType = "series"
    private var showName = ""
    private var latestQueueSnapshot: MiningQueueSnapshot = MiningQueueSnapshot()
    @Volatile private var deleting = false
    @Volatile private var probing = false

    private val navigator: AppNavigator? get() = activity as? AppNavigator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ctx = requireContext()
        miningRepository = MiningPipelineHolder.repositoryOf(ctx)
        prefs = StremioPrefs(ctx)
        val args = arguments
        baseId = args?.getString(ARG_BASE_ID).orEmpty()
        mediaType = args?.getString(ARG_TYPE) ?: "series"
        showName = args?.getString(ARG_NAME).orEmpty()
        latestQueueSnapshot = MiningJobQueue.snapshot()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = ActivityStremioEpisodesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        binding.showTitle.text = showName

        adapter = EpisodeAdapter()
        binding.episodeList.layoutManager = LinearLayoutManager(requireContext())
        binding.episodeList.adapter = adapter
        binding.gearButton.setOnClickListener { showSettings(scopeKey = baseId) }
        binding.extractButton.setOnClickListener { extractSelected() }
        binding.deleteButton.setOnClickListener { confirmDeleteSelected() }

        loadEpisodes()
    }

    override fun onResume() {
        super.onResume()
        val snap = MiningJobQueue.snapshot()
        latestQueueSnapshot = snap
        if (rows.isNotEmpty()) refreshLedgerOnly()
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    override fun onMiningQueueSnapshot(snapshot: MiningQueueSnapshot, jobJustFinished: Boolean) {
        val prev = latestQueueSnapshot
        latestQueueSnapshot = snapshot
        if (!isAdded || _binding == null) return
        if (jobJustFinished) {
            refreshLedgerOnly()
            return
        }
        if (rows.isEmpty()) return
        for (i in rows.indices) {
            val videoId = rows[i].episode.episodeId
            val before = prev.pendingJobForEpisode(videoId)
            val after = snapshot.pendingJobForEpisode(videoId)
            if (before != after) {
                adapter.notifyItemChanged(i)
            }
        }
    }

    private fun refreshLedgerOnly() {
        val appCtx = context?.applicationContext ?: return
        AppIo.io.execute {
            val ledgerByEpisode = runCatching {
                MiningPipelineHolder.repositoryOf(appCtx).loadStremioLedgerByEpisode()
            }.getOrNull() ?: return@execute
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                for (i in rows.indices) {
                    val cur = rows[i]
                    val fresh = ledgerByEpisode[cur.episode.episodeId]
                    if (fresh != cur.ledger) {
                        rows[i] = cur.copy(ledger = fresh)
                    }
                }
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun loadEpisodes() {
        AppIo.io.execute {
            val addons = miningRepository.loadStremioAddons()
            val metaAddon = addons.firstMetaAddon()
            val library = miningRepository.loadStremioLibrary()
                .firstOrNull { it.baseId == baseId }
            val episodes = runCatching {
                metaAddon?.let {
                    AddonResources(UrlStremioTransport()).metaEpisodes(it, mediaType, baseId)
                } ?: emptyList()
            }.onFailure { e ->
                activity?.runOnUiThread {
                    if (isAdded) {
                        _binding?.statusLine?.text = "meta fetch failed: ${e.message?.take(120)}"
                    }
                }
            }.getOrDefault(emptyList())
            val bitfield = WatchedBitfield.decode(
                library?.state?.watchedBlob, episodes.map { it.episodeId },
            )
            val ledgerByEpisode = miningRepository.loadStremioLedgerByEpisode()
            val resumeVideoId = library?.state?.videoId
            val built = episodes.map { ep ->
                val ledger = ledgerByEpisode[ep.episodeId]
                val watched = bitfield.getVideo(ep.episodeId)
                EpisodeRow(
                    episode = ep,
                    watchedHint = watched,
                    selected = false,
                    ledger = ledger,
                    isResumeSlot = resumeVideoId == ep.episodeId,
                )
            }
            activity?.runOnUiThread {
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                rows.clear()
                rows.addAll(built)
                adapter.notifyDataSetChanged()
                b.statusLine.text = when {
                    metaAddon == null -> "no meta addon cached — Refresh the console first"
                    built.isEmpty() -> "no episodes found (S0-C kill branch: check addon)"
                    else -> "${built.count { it.watchedHint }}/${built.size} watched"
                }
            }
        }
    }

    private fun showSettings(scopeKey: String) {
        val ctx = context ?: return
        val current = miningRepository.readStremioSettings(scopeKey)
            ?: miningRepository.stremioSettingsFor(scopeKey, scopeKey)
        val langInput = EditText(ctx).apply {
            hint = "subtitle language code (jpn/eng/...)"
            setText(current.subtitleLang)
        }
        val patternInput = EditText(ctx).apply {
            hint = "release-name pattern (e.g. group name; blank = first)"
            setText(current.subtitlePattern.orEmpty())
        }
        val pinInput = EditText(ctx).apply {
            hint = "exact subtitle filename pin (blank = none)"
            setText(current.subtitlePin.orEmpty())
        }
        val offsetInput = EditText(ctx).apply {
            hint = "offset ms (stored for media phase; no effect on text)"
            setText(current.offsetMs.toString())
        }
        val audioTrackSummary = TextView(ctx).apply {
            text = "Audio track: ${current.audioTrack?.let { "#$it" } ?: "auto (${current.subtitleLang})"}"
            textSize = 13f
            setPadding(8, 12, 8, 4)
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(langInput); addView(patternInput); addView(pinInput); addView(offsetInput)
            addView(audioTrackSummary)
        }
        val builder = AlertDialog.Builder(ctx)
            .setTitle("Settings for $scopeKey")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                miningRepository.saveStremioSettings(
                    StremioSettingsRow(
                        scopeKey = scopeKey,
                        subtitleLang = langInput.text.toString().trim().ifEmpty { "jpn" },
                        subtitlePattern = patternInput.text.toString().trim().takeIf { it.isNotEmpty() },
                        subtitlePin = pinInput.text.toString().trim().takeIf { it.isNotEmpty() },
                        audioTrack = current.audioTrack,
                        offsetMs = offsetInput.text.toString().toIntOrNull() ?: 0,
                    ),
                    System.currentTimeMillis(),
                )
                Toast.makeText(ctx, "settings saved", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
        if (scopeKey != baseId) {
            builder.setNeutralButton("Probe & Test Slice") { _, _ ->
                runMediaProbeAndSlice(scopeKey)
            }
        }
        val dialog = builder.create()
        if (scopeKey != baseId) {
            val row = rows.firstOrNull { it.episode.episodeId == scopeKey }
            if (row?.ledger != null) {
                container.addView(Button(ctx).apply {
                    text = getString(R.string.stremio_delete_episode_button)
                    setTextColor(0xFFB00020.toInt())
                    setOnClickListener {
                        dialog.dismiss()
                        confirmDeleteEpisodes(listOf(row.episode))
                    }
                })
            }
        }
        dialog.show()
    }

    private fun runMediaProbeAndSlice(videoId: String) {
        val ctx = context ?: return
        if (probing) {
            Toast.makeText(ctx, "media probe busy — wait a moment", Toast.LENGTH_SHORT).show()
            return
        }
        probing = true
        _binding?.statusLine?.text = "Stage 3 probe & slice: resolving stream for $videoId…"
        val appCtx = ctx.applicationContext
        AppIo.media.execute {
            val result = runCatching {
                val repo = MiningRepository(appCtx)
                try {
                    val settings = repo.stremioSettingsFor(videoId, baseId)
                    val ledger = repo.loadStremioLedgerByEpisode()[videoId]
                    val docId = ledger?.docId ?: -1L
                    val (storedHash, storedIdx) = if (docId > 0L) repo.loadStremioDocIdentity(docId) else (null to null)

                    val cues = if (docId > 0L) repo.loadStremioCues(docId) else emptyList()
                    val cue = cues.drop(cues.size / 4).firstOrNull { it.endMs - it.startMs in 800L..6000L }
                        ?: cues.firstOrNull()
                        ?: SubtitleCue(120_000L, 123_000L, "(unmined episode — 02:00 test window)")

                    val videoCtx = VideoCueContext(
                        docId = docId,
                        videoId = videoId,
                        baseId = baseId,
                        metaType = mediaType,
                        infoHash = storedHash,
                        fileIdx = storedIdx,
                        cue = cue,
                    )
                    val res = VideoSliceService.sliceOrLoad(
                        context = appCtx,
                        repo = repo,
                        prefs = StremioPrefs(appCtx),
                        ctx = videoCtx,
                        settings = settings,
                        forceRefresh = true,
                        onStatus = { status ->
                            activity?.runOnUiThread {
                                if (isAdded) _binding?.statusLine?.text = "Stage 3: $status"
                            }
                        },
                    )
                    val resolved = res.resolved ?: error("missing resolved stream")
                    val probe = res.probe ?: error("missing probe result")
                    val slice = res.slice ?: error("missing slice outcome")
                    Triple(Triple(resolved, probe, cue), slice, settings)
                } finally {
                    repo.close()
                }
            }
            activity?.runOnUiThread {
                probing = false
                val uiCtx = context ?: return@runOnUiThread
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                result.fold(
                    onSuccess = { (meta, slice, settings) ->
                        val (resolved, probe, cue) = meta
                        b.statusLine.text = String.format(
                            Locale.US,
                            "Media3 OK: total=%dms (demux=%d, frame=%d, audio=%d), %.2f MB pulled",
                            slice.totalMs, slice.demuxMs, slice.frameMs, slice.audioMs,
                            slice.rxBytes / (1024.0 * 1024.0),
                        )
                        showSliceResultDialog(videoId, resolved, probe, cue, slice, settings)
                    },
                    onFailure = { e ->
                        Log.w("Stage3Spike", "failed for $videoId: ${e.message}", e)
                        b.statusLine.text = "Stage 3 failed: ${e.message?.take(120)}"
                        AlertDialog.Builder(uiCtx)
                            .setTitle("Probe / Slice Failed")
                            .setMessage("${e.javaClass.simpleName}: ${e.message}")
                            .setPositiveButton("OK", null)
                            .show()
                    },
                )
            }
        }
    }

    private fun showSliceResultDialog(
        videoId: String,
        resolved: StreamUrlResolver.ResolvedStream,
        probe: MediaProbeResult,
        cue: SubtitleCue,
        slice: Media3SliceEngine.SliceOutcome,
        settings: StremioSettingsRow,
    ) {
        val ctx = context ?: return
        var player: MediaPlayer? = null
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        val bmp = BitmapFactory.decodeFile(slice.imageFile.absolutePath)
        if (bmp != null) {
            root.addView(ImageView(ctx).apply {
                setImageBitmap(bmp)
                adjustViewBounds = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            })
        }
        root.addView(TextView(ctx).apply {
            text = cue.text
            textSize = 16f
            setPadding(0, 12, 0, 8)
        })
        val playBtn = Button(ctx).apply {
            text = "▶ Play audio (${slice.audioBytes / 1024} KB · ${slice.audioMode})"
            setOnClickListener {
                runCatching {
                    player?.release()
                    player = MediaPlayer().apply {
                        setDataSource(slice.audioFile.absolutePath)
                        prepare()
                        start()
                    }
                }.onFailure { err ->
                    Toast.makeText(ctx, "Play failed: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(playBtn)

        val metricsText = String.format(
            Locale.US,
            "Engine: Media3 MatroskaExtractor\nFile: %s\nSource: %s (%dms)\n" +
                "Probe: %dms (%d KB) · %s %dx%d\n" +
                "Demux: %dms (%.2f MB · %d HTTP opens · seekable=%s @ %dms)\n" +
                "Frame: %dms (%d KB WebP @ %dms)\n" +
                "Audio: %dms (%d KB M4A · %d..%dms)\n" +
                "Slice total: %dms",
            resolved.displayName,
            resolved.source, resolved.resolveMs,
            probe.probeMs, probe.rxBytes / 1024, probe.videoMime ?: "?", probe.videoWidth, probe.videoHeight,
            slice.demuxMs, slice.rxBytes / (1024.0 * 1024.0), slice.httpOpens, slice.seekable, slice.seekedPtsMs,
            slice.frameMs, slice.imageBytes / 1024, slice.window.frameAtMs,
            slice.audioMs, slice.audioBytes / 1024, slice.window.startMs, slice.window.endMs,
            slice.totalMs,
        )
        root.addView(TextView(ctx).apply {
            text = metricsText
            textSize = 12f
            setPadding(0, 10, 0, 10)
        })

        root.addView(TextView(ctx).apply {
            text = "Audio track (currently sliced: ${slice.selectedTrack.displayLabel()}):"
            textSize = 12f
            setPadding(0, 4, 0, 4)
        })
        val radioGroup = RadioGroup(ctx)
        val trackByButtonId = HashMap<Int, Int?>()
        val autoId = View.generateViewId()
        trackByButtonId[autoId] = null
        radioGroup.addView(RadioButton(ctx).apply {
            id = autoId
            text = "Auto (match ${settings.subtitleLang})"
            textSize = 12f
        })
        var initialCheckedId = autoId
        for (t in probe.audioTracks) {
            val rbId = View.generateViewId()
            trackByButtonId[rbId] = t.trackIndex
            radioGroup.addView(RadioButton(ctx).apply {
                id = rbId
                text = t.displayLabel()
                textSize = 12f
            })
            if (t.trackIndex == slice.selectedTrack.trackIndex) {
                initialCheckedId = rbId
            }
        }
        radioGroup.check(initialCheckedId)
        root.addView(radioGroup)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle("Stage 3 Slice · $videoId")
            .setView(ScrollView(ctx).apply { addView(root) })
            .setPositiveButton("Save & Re-slice") { _, _ ->
                val chosenTrack: Int? = trackByButtonId[radioGroup.checkedRadioButtonId]
                miningRepository.saveStremioSettings(
                    settings.copy(scopeKey = videoId, audioTrack = chosenTrack),
                    System.currentTimeMillis(),
                )
                val label = chosenTrack?.let { "#$it" } ?: "auto"
                Toast.makeText(ctx, "saved audio track $label — re-slicing…", Toast.LENGTH_SHORT).show()
                runMediaProbeAndSlice(videoId)
            }
            .setNegativeButton("Close", null)
            .create()
        dialog.setOnDismissListener {
            runCatching { player?.release() }
            player = null
            bmp?.recycle()
        }
        dialog.show()
    }

    private fun extractSelected() {
        val ctx = context ?: return
        val selectedRows = rows.filter { it.selected }
        if (selectedRows.isEmpty()) {
            Toast.makeText(ctx, "nothing selected", Toast.LENGTH_SHORT).show()
            return
        }
        val payloads = selectedRows.map { row ->
            val ep = row.episode
            MiningJobPayload.StremioEpisode(
                videoId = ep.episodeId,
                metaType = mediaType,
                baseId = baseId,
                showName = showName,
                episodeTitle = ep.title,
                season = ep.season,
                episodeNumber = ep.episode,
            )
        }
        for (row in selectedRows) row.selected = false
        adapter.notifyDataSetChanged()
        val added = MiningJobQueue.enqueueStremioEpisodes(ctx, payloads)
        if (added > 0) {
            Toast.makeText(ctx, getString(R.string.mining_queue_enqueued_toast, added), Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(ctx, getString(R.string.mining_queue_already_queued_toast), Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteSelected() {
        val ctx = context ?: return
        if (deleting) return
        val targets = rows.filter { it.selected }.map { it.episode }
        if (targets.isEmpty()) {
            Toast.makeText(ctx, "nothing selected", Toast.LENGTH_SHORT).show()
            return
        }
        confirmDeleteEpisodes(targets)
    }

    private fun confirmDeleteEpisodes(targets: List<MetaEpisode>) {
        val ctx = context ?: return
        if (deleting || targets.isEmpty()) return
        AlertDialog.Builder(ctx)
            .setTitle(R.string.stremio_delete_confirm_title)
            .setMessage(getString(R.string.stremio_delete_confirm_message, targets.size))
            .setNegativeButton(R.string.word_editor_cancel, null)
            .setPositiveButton(R.string.stremio_delete_selected) { _, _ ->
                deleteEpisodes(targets)
            }
            .show()
    }

    private fun deleteEpisodes(targets: List<MetaEpisode>) {
        val appCtx = context?.applicationContext ?: return
        if (deleting) return
        deleting = true
        AppIo.pipeline.execute {
            val repo = MiningPipelineHolder.repositoryOf(appCtx)
            var totalOccs = 0
            var totalClips = 0
            var clearedCount = 0
            for (ep in targets) {
                val summary = repo.deleteMinedEpisode(appCtx, ep.episodeId)
                totalOccs += summary.occurrencesDeleted
                totalClips += summary.clipsDeleted
                if (summary.docsDeleted > 0 || summary.occurrencesDeleted > 0 || summary.clipsDeleted > 0) {
                    clearedCount++
                }
            }
            activity?.runOnUiThread {
                deleting = false
                val uiCtx = context ?: return@runOnUiThread
                val b = _binding ?: return@runOnUiThread
                if (!isAdded) return@runOnUiThread
                val msg = getString(
                    R.string.stremio_delete_done,
                    clearedCount,
                    totalOccs,
                    totalClips,
                )
                b.statusLine.text = msg
                Toast.makeText(uiCtx, msg, Toast.LENGTH_SHORT).show()
                refreshLedgerOnly()
            }
        }
    }

    private inner class EpisodeAdapter : RecyclerView.Adapter<EpisodeAdapter.VH>() {
        inner class VH(row: View) : RecyclerView.ViewHolder(row) {
            val check: CheckBox = row.findViewById(R.id.episodeCheck)
            val title: TextView = row.findViewById(R.id.episodeTitle)
            val status: TextView = row.findViewById(R.id.episodeStatus)
            val openIndicator: TextView = row.findViewById(R.id.episodeOpenIndicator)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
            LayoutInflater.from(parent.context)
                .inflate(R.layout.item_stremio_episode_row, parent, false),
        )

        override fun getItemCount() = rows.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            val ep = row.episode
            holder.title.text = buildString {
                ep.season?.let { append("S$it") }
                ep.episode?.let { append("E$it") }
                append("  ").append(ep.title)
                if (row.isResumeSlot) append("   ⏵ resume here (reference only)")
            }
            holder.check.setOnCheckedChangeListener(null)
            holder.check.isChecked = row.selected
            holder.check.setOnCheckedChangeListener { _, checked -> row.selected = checked }
            val ledger = row.ledger
            val liveJob = latestQueueSnapshot.pendingJobForEpisode(ep.episodeId)
            val minedDocId = ledger?.takeIf { it.status == StremioLedgerStatus.MINED }?.docId
            holder.openIndicator.visibility = if (minedDocId != null) View.VISIBLE else View.GONE
            holder.status.text = when {
                liveJob != null && liveJob.status == MiningJobStatus.RUNNING ->
                    liveJob.progress.stageLabel.ifEmpty { getString(R.string.mining_queue_section_active) }
                liveJob != null -> getString(R.string.mining_queue_status_queued)
                ledger?.status == StremioLedgerStatus.MINED -> "mined ${ledger.cueCount} cues"
                ledger?.status == StremioLedgerStatus.FAILED ->
                    "failed: ${ledger.error?.take(60)} (re-queueable)"
                ledger?.status == StremioLedgerStatus.QUEUED ->
                    getString(R.string.mining_queue_status_queued)
                ledger?.status == StremioLedgerStatus.FETCHING ||
                    ledger?.status == StremioLedgerStatus.PARSING -> "in progress…"
                ledger == null -> if (row.watchedHint) "watched" else ""
                else -> ledger.status
            }
            holder.itemView.setOnClickListener {
                if (minedDocId != null) {
                    navigator?.push(
                        StremioEpisodeTranscriptFragment.newInstance(
                            videoId = ep.episodeId,
                            baseId = baseId,
                            docId = minedDocId,
                            showName = showName,
                            episodeTitle = ep.title,
                            season = ep.season,
                            episodeNumber = ep.episode,
                        ),
                    )
                } else {
                    holder.check.toggle()
                }
            }
            holder.itemView.setOnLongClickListener {
                showSettings(scopeKey = ep.episodeId)
                true
            }
        }
    }

    companion object {
        private const val ARG_BASE_ID = "arg_base_id"
        private const val ARG_TYPE = "arg_type"
        private const val ARG_NAME = "arg_name"

        fun newInstance(
            baseId: String,
            mediaType: String,
            showName: String,
        ): StremioEpisodesFragment = StremioEpisodesFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_BASE_ID, baseId)
                putString(ARG_TYPE, mediaType)
                putString(ARG_NAME, showName)
            }
        }
    }
}
