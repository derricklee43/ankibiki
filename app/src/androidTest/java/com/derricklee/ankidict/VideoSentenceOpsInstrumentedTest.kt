package com.derricklee.ankidict

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Media-anchored sentence ops (user request 2026-11-26): the single-sentence view for
 * video-cue sentences gets the word editor (rename/add/remove) and whole-sentence
 * delete, each undoable. Scope is (media_refs.id, sentence); the photo-keyed twins are
 * pinned by SentenceWordEditorInstrumentedTest and stay untouched.
 */
@RunWith(AndroidJUnit4::class)
class VideoSentenceOpsInstrumentedTest {

    private lateinit var context: Context
    private lateinit var repo: MiningRepository
    private lateinit var runner: MiningPipelineRunner

    private class EveryWord : WordAnalyzer {
        override fun extractWords(sentence: String) = listOf(NormalizedCandidate(sentence, sentence))
    }

    private val sentence = "猫と犬。"

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        repo = MiningRepository(context, DB_NAME)
        val config = PipelineConfig(
            tag = LanguageTag.JAPANESE,
            textExtractor = object : TextExtractor {
                override fun extract(image: PreparedImage, preflightDocument: OcrDocument?) =
                    error("unused")
            },
            duplicateDetector = object : DuplicatePhotoDetector {
                override fun checkDuplicate(
                    extractedText: String,
                    tag: LanguageTag,
                    config: DuplicateDetectionConfig,
                ) = DuplicateCheckResult(false)
            },
            sentenceParser = CjkSentenceParser(),
            wordAnalyzer = EveryWord(),
            grammarAnalyzer = NoOpGrammarAnalyzer(),
            dictionaryProviders = emptyList(),
        )
        runner = MiningPipelineRunner(
            miningRepository = repo,
            photoSource = object : PhotoSource {
                override fun findUnprocessedPhotos(config: ScanDiscoveryConfig) = emptyList<PhotoCandidate>()
            },
            imagePreprocessor = object : ImagePreprocessor {
                override fun prepare(photo: PhotoCandidate, config: ImagePreprocessConfig): PreparedImage? = null
            },
            imageTagger = object : ImageTagger {
                override fun classify(image: PreparedImage) = error("unused")
            },
            pipelineConfigs = mapOf(LanguageTag.JAPANESE to config),
        )
    }

    @After
    fun tearDown() {
        repo.close()
        context.deleteDatabase(DB_NAME)
    }

    /** Seed a video_cues ref with two word occurrences of one sentence (photo_id NULL). */
    private fun seedVideoSentence(): Long {
        val ref = repo.getOrCreateMediaRef("video_cues", 7L, "tt9335498:1:1")
        for (expr in listOf("猫", "犬")) {
            repo.insertOccurrence(
                languageTag = LanguageTag.JAPANESE,
                itemType = ItemType.WORD,
                expression = expr,
                photoId = null,
                sentence = sentence,
                mediaId = ref,
            )
        }
        return ref
    }

    private fun exprs(ref: Long) =
        repo.getSentenceCandidatesForMedia(ref, sentence).map { it.expression }

    @Test
    fun mediaEditorRenameAndAdd_roundTripsThroughUndo() {
        val ref = seedVideoSentence()
        // sort contract mirrors the shipped photo twin getSentenceCandidates:
        // words before grammar, then expression ASC (犬 U+72AC precedes 猫 U+732B)
        assertEquals(listOf("犬", "猫"), exprs(ref))
        val changes = runner.saveSentenceWordsForMedia(
            ref, LanguageTag.JAPANESE, sentence,
            listOf(
                MiningPipelineRunner.WordEditorRow(ItemType.WORD, "猫", "猫"),
                MiningPipelineRunner.WordEditorRow(ItemType.WORD, "犬", "イヌ"),
                MiningPipelineRunner.WordEditorRow(null, null, "ねこ"),
            ),
        )
        assertEquals(2, changes) // one rename + one add
        // membership after one rename + one add (natural order would be
        // [ねこ, イヌ, 猫] — hiragana U+304x sorts before katakana U+30Ax)
        assertEquals(setOf("イヌ", "猫", "ねこ"), exprs(ref).toSet())

        assertEquals(UndoOutcome.UNDONE, UndoManager.undoLatest(repo))
        // byte-scope restore: 犬 returns with its row, ねこ (added after capture) drops,
        // photo_id stays NULL and media_id survives on the restored video rows
        assertEquals(listOf("犬", "猫"), exprs(ref))
    }

    @Test
    fun mediaSentenceDelete_hidesRows_andUndoRestoresStates() {
        val ref = seedVideoSentence()
        val changes = runner.deleteSentence(ref, sentence)
        assertEquals(2, changes)
        assertTrue(exprs(ref).isEmpty())
        assertTrue(
            repo.occurrenceStatesForExpressionForMedia(ref, sentence, "猫")
                .contains(OccurrenceState.DELETED.name),
        )

        assertEquals(UndoOutcome.UNDONE, UndoManager.undoLatest(repo))
        assertEquals(listOf("犬", "猫"), exprs(ref))
    }

    @Test
    fun retiredMediaRef_blocksUndoRestore() {
        val ref = seedVideoSentence()
        runner.deleteSentence(ref, sentence)
        // v15 I1: re-mining the episode retires the old ref; an undo must NOT resurrect
        // rows onto a dead source
        repo.writableDatabase.execSQL("UPDATE media_refs SET active = 0 WHERE id = ?", arrayOf(ref.toString()))
        assertEquals(UndoOutcome.GUARD_FAILED, UndoManager.undoLatest(repo))
        assertTrue(exprs(ref).isEmpty())
    }

    @Test
    fun inboxSourceFilterAndWordDetailMediaSources_preserveTotalFrequencyAndTypedPhotos() {
        repo.upsertExtractedItem(LanguageTag.JAPANESE, ItemType.WORD, "猫", "猫", "ねこ", "cat")
        // 1 photo occurrence
        repo.upsertPhoto(
            ScrapedPhoto(
                mediaStoreId = 55L,
                contentUri = "content://test/55",
                dateAdded = 100L,
                languageTag = LanguageTag.JAPANESE,
                extractedText = "写真の猫。",
                status = PhotoStatus.KEEP,
            ),
        )
        val photoRef = repo.getOrCreateMediaRef("photo", 55L)
        repo.insertOccurrence(LanguageTag.JAPANESE, ItemType.WORD, "猫", photoId = 55L, sentence = "写真の猫。", createdAt = 100L, mediaId = photoRef)

        // 2 video occurrences from same episode with provenance attrs
        val docId = repo.createStremioDoc(
            videoId = "tt9335498:1:2",
            generation = "g1",
            choice = SubtitleChoice("a", "s", "jpn", "ep2.srt", "http://x"),
            fileHash = "h1",
            infoHash = null,
            fileIdx = null,
            now = 200_000L,
        )
        val videoRef = repo.getOrCreateMediaRef(
            kind = "video_cues",
            refInt = docId,
            label = "tt9335498:1:2",
            attrsJson = """{"doc_id":$docId,"video_id":"tt9335498:1:2","series":"Demon Slayer","title":"Trainer"}""",
        )
        repo.insertOccurrence(LanguageTag.JAPANESE, ItemType.WORD, "猫", photoId = null, sentence = "動画の猫1。", createdAt = 200L, mediaId = videoRef)
        repo.insertOccurrence(LanguageTag.JAPANESE, ItemType.WORD, "猫", photoId = null, sentence = "動画の猫2。", createdAt = 201L, mediaId = videoRef)

        // U1 + U2: ALL returns 3 rows (both kinds), PHOTO returns 1, NON_PHOTO returns 2;
        // every row reports total occurrenceCount = 3 across all active kinds.
        val all = repo.getActiveOccurrences(OccurrenceQuery(itemType = ItemType.WORD, mediaKindFilter = MediaKindFilter.ALL))
        assertEquals(3, all.size)
        assertEquals(setOf("photo", "video_cues"), all.map { it.mediaKind }.toSet())
        assertTrue(all.all { it.occurrenceCount == 3 })

        val photoOnly = repo.getActiveOccurrences(OccurrenceQuery(itemType = ItemType.WORD, mediaKindFilter = MediaKindFilter.PHOTO))
        assertEquals(1, photoOnly.size)
        assertEquals("photo", photoOnly.single().mediaKind)
        assertEquals(3, photoOnly.single().occurrenceCount)

        val videoOnly = repo.getActiveOccurrences(OccurrenceQuery(itemType = ItemType.WORD, mediaKindFilter = MediaKindFilter.NON_PHOTO))
        assertEquals(2, videoOnly.size)
        assertTrue(videoOnly.all { it.mediaKind == "video_cues" && it.occurrenceCount == 3 })

        // R4 / U3: word detail keeps only real ScrapedPhoto in photos, groups video episodes in mediaSources
        val detail = repo.getItemDetail(LanguageTag.JAPANESE, ItemType.WORD, "猫")!!
        assertEquals(1, detail.photos.size)
        assertEquals(55L, detail.photos.single().mediaStoreId)
        assertEquals(1, detail.mediaSources.size)
        assertEquals(
            MediaSourceItem(videoRef, "video_cues", "Demon Slayer - S1-E2  Trainer", 2),
            detail.mediaSources.single(),
        )

        // Stage-3 Step 3: findVideoCueContext resolves cue timing + episode identity for video_cues, null for photo
        repo.replaceStremioCues(docId, listOf(SubtitleCue(12_345L, 14_500L, "動画の猫1。")))
        val ctx = repo.findVideoCueContext(videoRef, "動画の猫1。")!!
        assertEquals(docId, ctx.docId)
        assertEquals("tt9335498:1:2", ctx.videoId)
        assertEquals("tt9335498", ctx.baseId)
        assertEquals(12_345L, ctx.cue.startMs)
        assertEquals(14_500L, ctx.cue.endMs)
        assertEquals(null, repo.findVideoCueContext(photoRef, "写真の猫。"))
    }

    @Test
    fun episodeTranscript_chronologicalOrderStatsAndCueIdDisambiguation() {
        val docId = repo.createStremioDoc(
            videoId = "tt1111111:1:3",
            generation = "gen1",
            choice = SubtitleChoice("s1", "jpn", "Show.S01E03.jpn.srt", "https://example/s1.srt", "kitsu"),
            fileHash = "hash-ep3",
            infoHash = null,
            fileIdx = null,
            now = 300_000L,
        )
        val mediaId = repo.getOrCreateMediaRef(
            kind = "video_cues",
            refInt = docId,
            label = "tt1111111:1:3",
            attrsJson = """{"doc_id":$docId,"video_id":"tt1111111:1:3","series":"Test Show","title":"Ep 3"}""",
        )
        // Insert cues out of order, including same startMs tie-break, zero-candidate line,
        // and duplicate identical line "何？" at two different timestamps.
        repo.replaceStremioCues(
            docId,
            listOf(
                SubtitleCue(180_000L, 182_000L, "何？"),
                SubtitleCue(5_000L, 7_000L, "はい"),
                SubtitleCue(12_000L, 15_000L, "海賊王になる"),
                SubtitleCue(12_000L, 14_000L, "先に終わる字幕"),
                SubtitleCue(20_000L, 22_000L, "何？"),
            ),
        )
        repo.upsertExtractedItem(LanguageTag.JAPANESE, ItemType.WORD, "海賊", "海賊", "かいぞく", "pirate")
        repo.upsertExtractedItem(LanguageTag.JAPANESE, ItemType.WORD, "何", "何", "なに", "what")
        repo.insertOccurrence(LanguageTag.JAPANESE, ItemType.WORD, "海賊", photoId = null, sentence = "海賊王になる", createdAt = 300L, mediaId = mediaId)
        val occNani = repo.insertOccurrence(LanguageTag.JAPANESE, ItemType.WORD, "何", photoId = null, sentence = "何？", createdAt = 301L, mediaId = mediaId)
        repo.markOccurrenceSeen(occNani)

        val bundle = repo.loadEpisodeTranscript("tt1111111:1:3", "tt1111111", docId)!!
        assertEquals(docId, bundle.docId)
        assertEquals(mediaId, bundle.mediaId)
        assertEquals(LanguageTag.JAPANESE, bundle.languageTag)
        assertEquals(
            listOf("はい", "先に終わる字幕", "海賊王になる", "何？", "何？"),
            bundle.lines.map { it.text },
        )
        assertEquals(listOf(5_000L, 12_000L, 12_000L, 20_000L, 180_000L), bundle.lines.map { it.startMs })
        // Zero-candidate cue preserved with 0 unseen; "海賊王になる" has 1 unseen; "何？" was marked SEEN -> 0 unseen, 1 live
        assertEquals(0, bundle.lines[0].unseenWordCount)
        assertEquals(1, bundle.lines[2].unseenWordCount)
        assertEquals(0, bundle.lines[3].unseenWordCount)
        assertEquals(1, bundle.lines[3].liveWordCount)

        // cueId disambiguates the second "何？" at 180_000ms vs default fallback (first at 20_000ms)
        val secondNaniCueId = bundle.lines[4].cueId
        val firstCtx = repo.findVideoCueContext(mediaId, "何？")!!
        val secondCtx = repo.findVideoCueContext(mediaId, "何？", secondNaniCueId)!!
        assertEquals(20_000L, firstCtx.cue.startMs)
        assertEquals(180_000L, secondCtx.cue.startMs)
    }

    companion object {
        private const val DB_NAME = "mining_video_sentence_test.db"
    }
}
