package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM unit tests for [MiningQueueState] and [MiningJobQueue] helpers
 * (docs/mining-progress-queue-design.md §5).
 */
class MiningQueueTest {

    private fun episodePayload(num: Int, show: String = "Demon Slayer") =
        MiningJobPayload.StremioEpisode(
            videoId = "tt9335498:1:$num",
            metaType = "series",
            baseId = "tt9335498",
            showName = show,
            episodeTitle = "Episode $num",
            season = 1,
            episodeNumber = num,
        )

    @Test
    fun fifoOrder_andPerKeyDeduplication() {
        val state = MiningQueueState()
        val j1 = state.enqueue("ep:tt1:1:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1), now = 100L)
        val j2 = state.enqueue("ep:tt1:1:2", MiningJobKind.STREMIO_EPISODE, "S1E2", episodePayload(2), now = 200L)
        val photo = state.enqueue("photo-scan", MiningJobKind.PHOTO_SCAN, "写真スキャン", MiningJobPayload.PhotoScan, now = 300L)
        assertNotNull(j1)
        assertNotNull(j2)
        assertNotNull(photo)

        // Duplicate queued episode and duplicate photo scan are ignored.
        assertNull(state.enqueue("ep:tt1:1:2", MiningJobKind.STREMIO_EPISODE, "S1E2", episodePayload(2)))
        assertNull(state.enqueue("photo-scan", MiningJobKind.PHOTO_SCAN, "写真スキャン", MiningJobPayload.PhotoScan))

        val snap1 = state.snapshot()
        assertEquals(listOf(j1!!.id, j2!!.id, photo!!.id), snap1.queued.map { it.id })
        assertTrue(snap1.isBusy)
        assertEquals(3, snap1.pendingCount)
        assertTrue(snap1.isPhotoScanPending())

        // Start j1 — duplicate of active job is still ignored.
        val started = state.start(j1.id, "字幕を取得中…")
        assertNotNull(started)
        assertEquals(MiningJobStatus.RUNNING, started!!.status)
        assertNull(state.enqueue("ep:tt1:1:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1)))
        assertEquals(j1.id, state.snapshot().pendingJobForEpisode("tt9335498:1:1")?.id)
        assertEquals(j2.id, state.snapshot().pendingJobForEpisode("tt9335498:1:2")?.id)

        // Finish j1 — now re-enqueuing the same key is allowed again.
        val done = state.finish(j1.id, MiningJobStatus.SUCCEEDED, resultSummary = "396行 · 867件抽出", now = 400L)
        assertEquals(MiningJobStatus.SUCCEEDED, done?.status)
        assertNotNull(state.enqueue("ep:tt1:1:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1)))
    }

    @Test
    fun cooperativeCancel_queuedAndMidFlight() {
        val state = MiningQueueState()
        val j1 = state.enqueue("ep:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1))!!
        val j2 = state.enqueue("ep:2", MiningJobKind.STREMIO_EPISODE, "S1E2", episodePayload(2))!!
        state.start(j1.id)

        // Cancel queued job j2 -> removed immediately and start() becomes a no-op.
        val qOutcome = state.cancel(j2.id, now = 500L)
        assertTrue(qOutcome is CancelOutcome.RemovedFromQueue)
        assertEquals(MiningJobStatus.CANCELLED, (qOutcome as CancelOutcome.RemovedFromQueue).job.status)
        assertNull(state.start(j2.id))
        assertTrue(state.snapshot().queued.isEmpty())
        assertEquals(1, state.snapshot().recentFinished.size)

        // Cancel active job j1 -> flagged for cooperative cancellation.
        assertFalse(state.isCancelled(j1.id))
        val aOutcome = state.cancel(j1.id, now = 600L)
        assertTrue(aOutcome is CancelOutcome.MarkedActiveCancelled)
        assertTrue(state.isCancelled(j1.id))

        // Finish j1 as cancelled -> active clears, cancel flag clears, job lands in recentFinished.
        val finished = state.finish(j1.id, MiningJobStatus.CANCELLED, now = 700L)
        assertEquals(MiningJobStatus.CANCELLED, finished?.status)
        assertFalse(state.isCancelled(j1.id))
        assertNull(state.snapshot().active)
        assertFalse(state.snapshot().isBusy)
        assertEquals(listOf(j1.id, j2.id), state.snapshot().recentFinished.map { it.id })
    }

    @Test
    fun cancelAll_clearsQueueAndMarksActiveCancelled() {
        val state = MiningQueueState()
        val j1 = state.enqueue("ep:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1))!!
        val j2 = state.enqueue("ep:2", MiningJobKind.STREMIO_EPISODE, "S1E2", episodePayload(2))!!
        val j3 = state.enqueue("ep:3", MiningJobKind.STREMIO_EPISODE, "S1E3", episodePayload(3))!!
        state.start(j1.id)

        val (active, removed) = state.cancelAll(now = 900L)
        assertEquals(j1.id, active?.id)
        assertTrue(state.isCancelled(j1.id))
        assertEquals(listOf(j2.id, j3.id), removed.map { it.id })
        assertTrue(state.snapshot().queued.isEmpty())
        assertEquals(2, state.snapshot().recentFinished.size)
        assertTrue(state.snapshot().recentFinished.all { it.status == MiningJobStatus.CANCELLED })
    }

    @Test
    fun progressTransitions_failureBannerVisibility_andClearHistory() {
        val state = MiningQueueState()
        val j1 = state.enqueue("ep:1", MiningJobKind.STREMIO_EPISODE, "S1E1", episodePayload(1))!!
        state.start(j1.id, "字幕を取得中…")
        assertFalse(state.snapshot().active!!.progress.isDeterminate)

        assertTrue(state.updateProgress(j1.id, MiningJobProgress(150, 396, "解析中 150/396")))
        val running = state.snapshot().active!!
        assertTrue(running.progress.isDeterminate)
        assertEquals(150, running.progress.completed)
        assertEquals(396, running.progress.total)
        assertEquals("解析中 150/396", running.progress.stageLabel)

        // Dismiss banner while idle vs failure resetting bannerDismissed.
        state.dismissBanner()
        assertTrue(state.snapshot().bannerDismissed)

        state.finish(j1.id, MiningJobStatus.FAILED, errorMessage = "no jpn subtitles")
        val afterFail = state.snapshot()
        assertFalse("failure must un-dismiss banner", afterFail.bannerDismissed)
        assertTrue(afterFail.hasFailed)
        assertEquals(1, afterFail.failedCount)

        // Retry lookup finds the finished job with original payload intact.
        val retryable = state.findFinished(j1.id)
        assertEquals(episodePayload(1), retryable?.payload)

        // Clear history while idle also dismisses banner.
        state.clearFinished()
        assertTrue(state.snapshot().recentFinished.isEmpty())
        assertTrue(state.snapshot().bannerDismissed)
    }

    @Test
    fun ringBuffer_boundsRecentFinishedToCapacity() {
        val state = MiningQueueState(maxRecentFinished = 20)
        for (i in 1..25) {
            val j = state.enqueue("ep:$i", MiningJobKind.STREMIO_EPISODE, "Ep $i", episodePayload(i))!!
            state.start(j.id)
            state.finish(j.id, MiningJobStatus.SUCCEEDED, resultSummary = "ok $i")
        }
        val snap = state.snapshot()
        assertEquals(20, snap.recentFinished.size)
        assertEquals(25L, snap.finishedSeq)
        assertEquals("Ep 25", snap.recentFinished.first().title)
        assertEquals("Ep 6", snap.recentFinished.last().title)
    }

    @Test
    fun formatEpisodeTitle_handlesSeasonEpisodeAndFallbacks() {
        assertEquals(
            "Demon Slayer · S1E5",
            MiningQueueFormatting.formatEpisodeTitle(episodePayload(5)),
        )
        assertEquals(
            "Movie · Special",
            MiningQueueFormatting.formatEpisodeTitle(
                MiningJobPayload.StremioEpisode(
                    videoId = "tt1234",
                    metaType = "movie",
                    baseId = "tt1234",
                    showName = "Movie",
                    episodeTitle = "Special",
                ),
            ),
        )
        assertEquals(
            "S2E3",
            MiningQueueFormatting.formatEpisodeTitle(
                MiningJobPayload.StremioEpisode(
                    videoId = "tt1234:2:3",
                    metaType = "series",
                    baseId = "tt1234",
                    showName = "",
                    episodeTitle = "",
                    season = 2,
                    episodeNumber = 3,
                ),
            ),
        )
    }
}
