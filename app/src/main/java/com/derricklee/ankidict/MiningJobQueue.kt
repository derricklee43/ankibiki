package com.derricklee.ankidict

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide mining job queue (docs/mining-progress-queue-design.md, ruled Q1a–Q5a).
 *
 * Wraps [MiningQueueState] with serial execution on [AppIo.pipeline] using the process-lifetime
 * [MiningPipelineHolder] repository/runner so jobs survive Activity rotation and back navigation,
 * and broadcasts immutable [MiningQueueSnapshot] updates to subscribed screens on the main thread.
 */
object MiningJobQueue {

    private const val PHOTO_SCAN_DEDUPE_KEY = "photo-scan"

    private val state = MiningQueueState()
    private val listeners = CopyOnWriteArraySet<(MiningQueueSnapshot) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recovered = AtomicBoolean(false)

    fun snapshot(): MiningQueueSnapshot = state.snapshot()

    fun addListener(listener: (MiningQueueSnapshot) -> Unit) {
        listeners.add(listener)
        val snap = state.snapshot()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener(snap)
        } else {
            mainHandler.post {
                if (listener in listeners) listener(state.snapshot())
            }
        }
    }

    fun removeListener(listener: (MiningQueueSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    /**
     * Cold-start recovery (Q4a): once per process, marks any `stremio_ledger` rows left stranded
     * in `queued`/`fetching`/`parsing` by a prior OS process kill as `failed ("interrupted")`.
     * Runs on [AppIo.pipeline] so it strictly precedes any jobs enqueued in this session.
     */
    fun recoverInterruptedIfNeeded(context: Context) {
        if (!recovered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        AppIo.pipeline.execute {
            runCatching {
                MiningPipelineHolder.repositoryOf(appCtx).markInterruptedStremioLedgerRows()
            }
        }
    }

    /** Enqueues a single photo-scan batch; returns false if one is already queued or running. */
    fun enqueuePhotoScan(context: Context): Boolean {
        val appCtx = context.applicationContext
        recoverInterruptedIfNeeded(appCtx)
        val job = state.enqueue(
            dedupeKey = PHOTO_SCAN_DEDUPE_KEY,
            kind = MiningJobKind.PHOTO_SCAN,
            title = appCtx.getString(R.string.mining_job_photo_scan),
            payload = MiningJobPayload.PhotoScan,
        ) ?: return false
        notifyListeners()
        submitJob(appCtx, job)
        return true
    }

    /**
     * Enqueues one individual job per Stremio episode in order, skipping any episode that is
     * already queued or running. Returns the number of newly enqueued episodes.
     */
    fun enqueueStremioEpisodes(
        context: Context,
        episodes: List<MiningJobPayload.StremioEpisode>,
    ): Int {
        val appCtx = context.applicationContext
        recoverInterruptedIfNeeded(appCtx)
        val enqueued = ArrayList<MiningJob>()
        for (payload in episodes) {
            val job = state.enqueue(
                dedupeKey = MiningQueueFormatting.episodeDedupeKey(payload.videoId),
                kind = MiningJobKind.STREMIO_EPISODE,
                title = MiningQueueFormatting.formatEpisodeTitle(payload),
                payload = payload,
            )
            if (job != null) {
                enqueued.add(job)
            }
        }
        if (enqueued.isEmpty()) return 0
        notifyListeners()

        // Mark queued in stremio_ledger immediately so cold-start recovery & episode chips see
        // queued status even while an earlier episode is still running. Preserve existing MINED
        // rows for the same generation so cancelling a re-queue never loses mined status.
        AppIo.io.execute {
            runCatching {
                val repo = MiningPipelineHolder.repositoryOf(appCtx)
                val existingByEp = repo.loadStremioLedgerByEpisode()
                val now = System.currentTimeMillis()
                val currentQueuedIds = state.snapshot().queued.map { it.id }.toSet()
                for (job in enqueued) {
                    if (job.id !in currentQueuedIds) continue
                    val ep = job.payload as MiningJobPayload.StremioEpisode
                    val settings = repo.stremioSettingsFor(ep.videoId, ep.baseId)
                    val generation = StremioExtractionEngine.Generation.of(settings)
                    val existing = existingByEp[ep.videoId]
                    val alreadyMinedSameGen = existing != null &&
                        existing.generation == generation &&
                        existing.status == StremioLedgerStatus.MINED
                    if (!alreadyMinedSameGen) {
                        repo.upsertStremioLedger(
                            videoId = ep.videoId,
                            generation = generation,
                            status = StremioLedgerStatus.QUEUED,
                            now = now,
                        )
                    }
                }
            }
        }

        for (job in enqueued) {
            submitJob(appCtx, job)
        }
        return enqueued.size
    }

    fun cancel(context: Context, jobId: String) {
        val appCtx = context.applicationContext
        when (val outcome = state.cancel(jobId)) {
            is CancelOutcome.RemovedFromQueue -> {
                clearQueuedLedgerIfEpisode(appCtx, outcome.job)
                notifyListeners()
            }
            is CancelOutcome.MarkedActiveCancelled -> {
                state.updateProgress(
                    jobId,
                    outcome.job.progress.copy(
                        stageLabel = appCtx.getString(R.string.mining_queue_cancelling),
                    ),
                )
                notifyListeners()
            }
            CancelOutcome.NotFound -> Unit
        }
    }

    fun cancelAll(context: Context) {
        val appCtx = context.applicationContext
        val (active, removedQueued) = state.cancelAll()
        if (active != null) {
            state.updateProgress(
                active.id,
                active.progress.copy(
                    stageLabel = appCtx.getString(R.string.mining_queue_cancelling),
                ),
            )
        }
        if (removedQueued.isNotEmpty()) {
            AppIo.io.execute {
                runCatching {
                    val repo = MiningPipelineHolder.repositoryOf(appCtx)
                    for (job in removedQueued) {
                        val ep = job.payload as? MiningJobPayload.StremioEpisode ?: continue
                        repo.deleteQueuedStremioLedger(ep.videoId)
                    }
                }
            }
        }
        notifyListeners()
    }

    /** Re-enqueues a failed or cancelled job from recent history using its immutable payload. */
    fun retry(context: Context, jobId: String): Boolean {
        val prev = state.findFinished(jobId) ?: return false
        return when (val payload = prev.payload) {
            is MiningJobPayload.PhotoScan -> enqueuePhotoScan(context)
            is MiningJobPayload.StremioEpisode -> enqueueStremioEpisodes(context, listOf(payload)) > 0
        }
    }

    fun clearFinished() {
        state.clearFinished()
        notifyListeners()
    }

    fun dismissBanner() {
        state.dismissBanner()
        notifyListeners()
    }

    private fun clearQueuedLedgerIfEpisode(appCtx: Context, job: MiningJob) {
        val ep = job.payload as? MiningJobPayload.StremioEpisode ?: return
        AppIo.io.execute {
            runCatching {
                MiningPipelineHolder.repositoryOf(appCtx).deleteQueuedStremioLedger(ep.videoId)
            }
        }
    }

    private fun submitJob(appCtx: Context, job: MiningJob) {
        AppIo.pipeline.execute {
            val started = state.start(job.id) ?: return@execute // removed from queue before start
            notifyListeners()
            when (val payload = started.payload) {
                is MiningJobPayload.PhotoScan -> runPhotoScanJob(appCtx, started)
                is MiningJobPayload.StremioEpisode -> runStremioEpisodeJob(appCtx, started, payload)
            }
        }
    }

    private fun runPhotoScanJob(appCtx: Context, job: MiningJob) {
        try {
            val runner = MiningPipelineHolder.of(appCtx)
            val summary = runner.runScanBatch(
                onProgress = { p ->
                    if (state.updateProgress(job.id, MiningJobProgress(p.completed, p.total, p.stageLabel))) {
                        notifyListeners()
                    }
                },
                isCancelled = { state.isCancelled(job.id) },
            )
            val wasCancelled = state.isCancelled(job.id)
            val summaryText = if (summary.scannedCount == 0) {
                appCtx.getString(R.string.scan_no_new_photos)
            } else {
                appCtx.getString(
                    R.string.mining_job_photo_result,
                    summary.scannedCount,
                    summary.keptCount,
                    summary.newOccurrencesCount,
                )
            }
            state.finish(
                jobId = job.id,
                status = if (wasCancelled) MiningJobStatus.CANCELLED else MiningJobStatus.SUCCEEDED,
                resultSummary = summaryText,
            )
        } catch (e: Exception) {
            state.finish(
                jobId = job.id,
                status = MiningJobStatus.FAILED,
                errorMessage = e.message?.take(160) ?: e.javaClass.simpleName,
            )
        }
        notifyListeners()
    }

    private fun runStremioEpisodeJob(
        appCtx: Context,
        job: MiningJob,
        payload: MiningJobPayload.StremioEpisode,
    ) {
        try {
            val runner = MiningPipelineHolder.of(appCtx)
            val repo = MiningPipelineHolder.repositoryOf(appCtx)
            val prefs = StremioPrefs(appCtx)
            val transport = UrlStremioTransport()
            val engine = StremioExtractionEngine(
                transport = transport,
                repo = repo,
                configFor = { tag -> runner.configFor(tag) },
                addonsProvider = { repo.loadStremioAddons() },
                jimaku = JimakuClient(transport, { prefs.jimakuKey }, PrefsJimakuEntryCache(prefs)),
            )
            val outcome = engine.runJob(
                videoId = payload.videoId,
                metaType = payload.metaType,
                baseId = payload.baseId,
                showName = payload.showName,
                episodeTitle = payload.episodeTitle,
                onProgress = { p ->
                    if (state.updateProgress(job.id, MiningJobProgress(p.completed, p.total, p.stageLabel))) {
                        notifyListeners()
                    }
                },
                isCancelled = { state.isCancelled(job.id) },
            )
            when {
                outcome.cancelled || state.isCancelled(job.id) -> {
                    state.finish(
                        jobId = job.id,
                        status = MiningJobStatus.CANCELLED,
                    )
                }
                outcome.status == StremioLedgerStatus.MINED -> {
                    state.finish(
                        jobId = job.id,
                        status = MiningJobStatus.SUCCEEDED,
                        resultSummary = appCtx.getString(
                            R.string.mining_job_episode_result,
                            outcome.cuesStored,
                            outcome.occurrencesCreated,
                        ),
                    )
                }
                else -> {
                    state.finish(
                        jobId = job.id,
                        status = MiningJobStatus.FAILED,
                        errorMessage = outcome.error ?: "unknown error",
                    )
                }
            }
        } catch (e: Exception) {
            state.finish(
                jobId = job.id,
                status = MiningJobStatus.FAILED,
                errorMessage = e.message?.take(160) ?: e.javaClass.simpleName,
            )
        }
        notifyListeners()
    }

    private fun notifyListeners() {
        val snap = state.snapshot()
        mainHandler.post {
            for (listener in listeners) {
                listener(snap)
            }
        }
    }
}
