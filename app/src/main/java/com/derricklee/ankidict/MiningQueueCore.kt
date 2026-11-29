package com.derricklee.ankidict

import java.util.concurrent.atomic.AtomicLong

/**
 * Pure-Kotlin, JVM-testable state machine for the process-wide mining progress bar & queue
 * (docs/mining-progress-queue-design.md, ruled Q1a/Q2a/Q3a/Q4a/Q5a).
 */

enum class MiningJobKind {
    PHOTO_SCAN,
    STREMIO_EPISODE,
}

enum class MiningJobStatus {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

sealed class MiningJobPayload {
    object PhotoScan : MiningJobPayload()

    data class StremioEpisode(
        val videoId: String,
        val metaType: String,
        val baseId: String,
        val showName: String,
        val episodeTitle: String,
        val season: Int? = null,
        val episodeNumber: Int? = null,
    ) : MiningJobPayload()
}

data class MiningJobProgress(
    val completed: Int = 0,
    val total: Int = 0,
    val stageLabel: String = "",
) {
    val isDeterminate: Boolean get() = total > 0
}

data class MiningJob(
    val id: String,
    val dedupeKey: String,
    val kind: MiningJobKind,
    val title: String,
    val status: MiningJobStatus,
    val progress: MiningJobProgress = MiningJobProgress(),
    val resultSummary: String? = null,
    val errorMessage: String? = null,
    val enqueuedAt: Long = 0L,
    val finishedAt: Long? = null,
    val payload: MiningJobPayload,
)

data class MiningQueueSnapshot(
    val active: MiningJob? = null,
    val queued: List<MiningJob> = emptyList(),
    val recentFinished: List<MiningJob> = emptyList(),
    val bannerDismissed: Boolean = false,
    val finishedSeq: Long = 0L,
) {
    val isBusy: Boolean get() = active != null || queued.isNotEmpty()
    val pendingCount: Int get() = (if (active != null) 1 else 0) + queued.size
    val failedCount: Int get() = recentFinished.count { it.status == MiningJobStatus.FAILED }
    val hasFailed: Boolean get() = failedCount > 0

    fun isPhotoScanPending(): Boolean =
        active?.kind == MiningJobKind.PHOTO_SCAN || queued.any { it.kind == MiningJobKind.PHOTO_SCAN }

    fun pendingJobForEpisode(videoId: String): MiningJob? {
        val a = active
        if (a != null && (a.payload as? MiningJobPayload.StremioEpisode)?.videoId == videoId) return a
        return queued.firstOrNull { (it.payload as? MiningJobPayload.StremioEpisode)?.videoId == videoId }
    }
}

sealed class CancelOutcome {
    data class RemovedFromQueue(val job: MiningJob) : CancelOutcome()
    data class MarkedActiveCancelled(val job: MiningJob) : CancelOutcome()
    object NotFound : CancelOutcome()
}

class MiningQueueState(
    private val maxRecentFinished: Int = 20,
) {
    private val lock = Any()
    private val nextSeq = AtomicLong(1L)
    private var active: MiningJob? = null
    private val queued = ArrayList<MiningJob>()
    private val recentFinished = ArrayList<MiningJob>()
    private val cancelledActiveIds = HashSet<String>()
    private var bannerDismissed: Boolean = false
    private var finishedSeq: Long = 0L

    fun enqueue(
        dedupeKey: String,
        kind: MiningJobKind,
        title: String,
        payload: MiningJobPayload,
        now: Long = System.currentTimeMillis(),
    ): MiningJob? = synchronized(lock) {
        if (active?.dedupeKey == dedupeKey || queued.any { it.dedupeKey == dedupeKey }) {
            return null
        }
        val job = MiningJob(
            id = "job-${nextSeq.getAndIncrement()}",
            dedupeKey = dedupeKey,
            kind = kind,
            title = title,
            status = MiningJobStatus.QUEUED,
            enqueuedAt = now,
            payload = payload,
        )
        queued.add(job)
        bannerDismissed = false
        job
    }

    fun start(jobId: String, initialStage: String = ""): MiningJob? = synchronized(lock) {
        val idx = queued.indexOfFirst { it.id == jobId }
        if (idx < 0) return null
        val job = queued.removeAt(idx).copy(
            status = MiningJobStatus.RUNNING,
            progress = MiningJobProgress(0, 0, initialStage),
        )
        active = job
        job
    }

    fun updateProgress(jobId: String, progress: MiningJobProgress): Boolean = synchronized(lock) {
        val cur = active ?: return false
        if (cur.id != jobId) return false
        active = cur.copy(progress = progress)
        true
    }

    fun finish(
        jobId: String,
        status: MiningJobStatus,
        resultSummary: String? = null,
        errorMessage: String? = null,
        now: Long = System.currentTimeMillis(),
    ): MiningJob? = synchronized(lock) {
        val cur = active ?: return null
        if (cur.id != jobId) return null
        val done = cur.copy(
            status = status,
            resultSummary = resultSummary,
            errorMessage = errorMessage,
            finishedAt = now,
        )
        active = null
        cancelledActiveIds.remove(jobId)
        recordFinishedLocked(done)
        if (status == MiningJobStatus.FAILED) {
            bannerDismissed = false
        }
        done
    }

    fun cancel(jobId: String, now: Long = System.currentTimeMillis()): CancelOutcome = synchronized(lock) {
        val qIdx = queued.indexOfFirst { it.id == jobId }
        if (qIdx >= 0) {
            val removed = queued.removeAt(qIdx).copy(
                status = MiningJobStatus.CANCELLED,
                finishedAt = now,
            )
            recordFinishedLocked(removed)
            return CancelOutcome.RemovedFromQueue(removed)
        }
        val cur = active
        if (cur != null && cur.id == jobId) {
            cancelledActiveIds.add(jobId)
            return CancelOutcome.MarkedActiveCancelled(cur)
        }
        CancelOutcome.NotFound
    }

    fun cancelAll(now: Long = System.currentTimeMillis()): Pair<MiningJob?, List<MiningJob>> = synchronized(lock) {
        val removedQueued = queued.map { it.copy(status = MiningJobStatus.CANCELLED, finishedAt = now) }
        queued.clear()
        for (j in removedQueued.asReversed()) {
            recordFinishedLocked(j)
        }
        val cur = active
        if (cur != null) {
            cancelledActiveIds.add(cur.id)
        }
        cur to removedQueued
    }

    fun isCancelled(jobId: String): Boolean = synchronized(lock) {
        jobId in cancelledActiveIds
    }

    fun findFinished(jobId: String): MiningJob? = synchronized(lock) {
        recentFinished.firstOrNull { it.id == jobId }
    }

    fun clearFinished() = synchronized(lock) {
        recentFinished.clear()
        if (active == null && queued.isEmpty()) {
            bannerDismissed = true
        }
    }

    fun dismissBanner() = synchronized(lock) {
        bannerDismissed = true
    }

    fun snapshot(): MiningQueueSnapshot = synchronized(lock) {
        MiningQueueSnapshot(
            active = active,
            queued = queued.toList(),
            recentFinished = recentFinished.toList(),
            bannerDismissed = bannerDismissed,
            finishedSeq = finishedSeq,
        )
    }

    private fun recordFinishedLocked(job: MiningJob) {
        recentFinished.add(0, job)
        while (recentFinished.size > maxRecentFinished) {
            recentFinished.removeAt(recentFinished.lastIndex)
        }
        finishedSeq++
    }
}

object MiningQueueFormatting {
    fun episodeDedupeKey(videoId: String): String = "ep:$videoId"

    fun formatEpisodeTitle(ep: MiningJobPayload.StremioEpisode): String {
        val code = buildString {
            ep.season?.let { append("S$it") }
            ep.episodeNumber?.let { append("E$it") }
        }
        val show = ep.showName.trim()
        val detail = code.ifEmpty { ep.episodeTitle.trim() }.ifEmpty { ep.videoId }
        return if (show.isNotEmpty()) "$show · $detail" else detail
    }
}
