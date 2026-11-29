package com.derricklee.ankidict

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * Instrumented SQLite verification for mining queue cancellation & cold-start recovery
 * (docs/mining-progress-queue-design.md §5).
 */
@RunWith(AndroidJUnit4::class)
class MiningQueueInstrumentedTest {

    private lateinit var repo: MiningRepository

    private val addons = listOf(
        StremioAddon(
            addonId = "subs-addon",
            name = "Fake Subs",
            version = "1.0",
            transportUrl = "https://subs.example/a/manifest.json",
            resourceTypes = setOf("subtitles"),
        ),
    )

    private fun japaneseConfig(): PipelineConfig {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        return requireNotNull(MiningPipelineHolder.of(context).configFor(LanguageTag.JAPANESE)) {
            "bundled pipeline config must exist for JAPANESE"
        }
    }

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.deleteDatabase(TEST_DB_NAME)
        repo = MiningRepository(context, TEST_DB_NAME)
        repo.replaceStremioAddons(addons, System.currentTimeMillis())
    }

    @After
    fun tearDown() {
        repo.close()
        InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(TEST_DB_NAME)
    }

    @Test
    fun midEpisodeCancellation_cleansUpPartialOccurrences_andLeavesLedgerNonMined() {
        // Seed a photo occurrence to verify episode cancellation never touches photo rows.
        repo.upsertPhoto(
            ScrapedPhoto(
                mediaStoreId = 42L,
                contentUri = "content://test/42",
                dateAdded = 1000L,
                languageTag = LanguageTag.JAPANESE,
                extractedText = "今日は海賊の話をする。",
                ocrBlocksJson = null,
                status = PhotoStatus.KEEP,
            ),
        )
        repo.insertOccurrence(
            languageTag = LanguageTag.JAPANESE,
            itemType = ItemType.WORD,
            expression = "海賊",
            photoId = 42L,
            sentence = "今日は海賊の話をする。",
            createdAt = 1000L,
        )

        // Generate 65 cues (> CUE_BATCH = 50) so batch 1 commits occurrences, then cancel before batch 2.
        val largeSrt = buildString {
            for (i in 1..65) {
                val startSec = i * 2
                val endSec = startSec + 1
                append("$i\n")
                append("00:%02d:%02d,000 --> 00:%02d:%02d,000\n".format(
                    startSec / 60, startSec % 60, endSec / 60, endSec % 60,
                ))
                append("今日は海賊の話をする$i。\n\n")
            }
        }

        val fakeTransport = object : StremioTransport {
            override fun get(url: String, headers: Map<String, String>): String = when {
                url.contains("/subtitles/") ->
                    """{"subtitles":[{"id":"s1","lang":"jpn","filename":"Show - 01.srt",
                       "url":"https://sub.example/ep1.srt"}]}"""
                url.endsWith("ep1.srt") -> largeSrt
                else -> "{}"
            }
            override fun post(
                url: String,
                body: String,
                contentType: String,
                headers: Map<String, String>,
            ): String = "{}"
        }

        val engine = StremioExtractionEngine(
            transport = fakeTransport,
            repo = repo,
            configFor = { if (it == LanguageTag.JAPANESE) japaneseConfig() else null },
            addonsProvider = { repo.loadStremioAddons() },
        )

        val determinateUpdates = AtomicInteger(0)
        var shouldCancel = false
        val outcome = engine.runJob(
            videoId = "tt999:1:1",
            metaType = "series",
            baseId = "tt999",
            showName = "Test Show",
            episodeTitle = "Ep 1",
            onProgress = { p ->
                if (p.total > 0 && p.completed > 0) {
                    determinateUpdates.incrementAndGet()
                    // Cancel immediately after the first committed CUE_BATCH (50/65).
                    shouldCancel = true
                }
            },
            isCancelled = { shouldCancel },
        )

        assertTrue("expected cooperative cancellation", outcome.cancelled)
        assertEquals(StremioLedgerStatus.FAILED, outcome.status)
        assertEquals("cancelled", outcome.error)
        assertTrue("expected at least one batch progress callback", determinateUpdates.get() >= 1)

        // All partial video_cues occurrences from batch 1 must have been rolled back.
        val videoOccCount = repo.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM item_occurrences WHERE photo_id IS NULL",
            null,
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(0, videoOccCount)

        // Existing photo occurrence must remain completely untouched.
        val photoOccCount = repo.readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM item_occurrences WHERE photo_id = 42",
            null,
        ).use { it.moveToFirst(); it.getInt(0) }
        assertEquals(1, photoOccCount)

        // Ledger must NOT be MINED.
        val ledger = repo.loadStremioLedgerByEpisode()["tt999:1:1"]
        assertEquals(StremioLedgerStatus.FAILED, ledger?.status)
    }

    @Test
    fun coldStartRecovery_marksStrandedRowsInterrupted_andPreservesMined() {
        repo.upsertStremioLedger("ep:queued", "g1", StremioLedgerStatus.QUEUED, now = 100L)
        repo.upsertStremioLedger("ep:fetching", "g1", StremioLedgerStatus.FETCHING, now = 100L)
        repo.upsertStremioLedger("ep:parsing", "g1", StremioLedgerStatus.PARSING, now = 100L)
        repo.upsertStremioLedger("ep:mined", "g1", StremioLedgerStatus.MINED, docId = 1L, cueCount = 120, now = 100L)
        repo.upsertStremioLedger("ep:failed", "g1", StremioLedgerStatus.FAILED, error = "http 500", now = 100L)

        val updated = repo.markInterruptedStremioLedgerRows(now = 200L)
        assertEquals(3, updated)

        val byEp = repo.loadStremioLedgerByEpisode()
        for (id in listOf("ep:queued", "ep:fetching", "ep:parsing")) {
            assertEquals(StremioLedgerStatus.FAILED, byEp[id]?.status)
            assertEquals("interrupted", byEp[id]?.error)
        }
        assertEquals(StremioLedgerStatus.MINED, byEp["ep:mined"]?.status)
        assertEquals(120, byEp["ep:mined"]?.cueCount)
        assertEquals(StremioLedgerStatus.FAILED, byEp["ep:failed"]?.status)
        assertEquals("http 500", byEp["ep:failed"]?.error)
    }

    @Test
    fun deleteQueuedStremioLedger_onlyRemovesQueuedPlaceholder() {
        repo.upsertStremioLedger("ep:q", "g1", StremioLedgerStatus.QUEUED, now = 100L)
        repo.upsertStremioLedger("ep:m", "g1", StremioLedgerStatus.MINED, docId = 5L, cueCount = 80, now = 100L)

        assertEquals(1, repo.deleteQueuedStremioLedger("ep:q"))
        assertEquals(0, repo.deleteQueuedStremioLedger("ep:m"))

        val byEp = repo.loadStremioLedgerByEpisode()
        assertNull(byEp["ep:q"])
        assertEquals(StremioLedgerStatus.MINED, byEp["ep:m"]?.status)
        assertFalse(byEp.containsKey("ep:q"))
    }

    companion object {
        private const val TEST_DB_NAME = "mining_queue_instrumented_test.db"
    }
}
