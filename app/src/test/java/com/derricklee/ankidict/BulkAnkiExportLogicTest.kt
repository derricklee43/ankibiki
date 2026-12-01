package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BulkAnkiExportLogicTest {

    @Test
    fun resolveFieldMappings_usesSavedTemplateWhenPresentElseAutoSuggests() {
        val fieldNames = listOf("Word", "Hint", "Kana", "Meaning", "Sentence1_EN", "Sentence1_Image", "Sentence1_Audio")
        val auto = BulkAnkiExportLogic.resolveFieldMappings(fieldNames, emptyList())
        assertFalse(auto.isSavedTemplate)
        assertEquals(
            listOf("term", "sentence", "reading", "meaning", null, "photo", "audio"),
            auto.fieldLabelsByOrd,
        )
        assertEquals(setOf(0), auto.mappedPhotoSlots)
        assertEquals(setOf(0), auto.mappedAudioSlots)

        val saved = listOf(
            CardTemplateMapping(0, "term"),
            CardTemplateMapping(1, "user_notes"),
            CardTemplateMapping(2, "reading"),
        )
        val fromSaved = BulkAnkiExportLogic.resolveFieldMappings(fieldNames, saved)
        assertTrue(fromSaved.isSavedTemplate)
        assertEquals(listOf("term", "user_notes", "reading", null, null, null, null), fromSaved.fieldLabelsByOrd)
        assertEquals(3, fromSaved.mappedCount)
    }

    @Test
    fun orderVideoSlicesByEpisode_groupsByDocIdAndDeduplicates() {
        val ep1a = BulkAnkiExportLogic.VideoSliceWorkItem(10L, BulkAnkiExportLogic.VideoSliceKey(1L, "文A"))
        val ep2a = BulkAnkiExportLogic.VideoSliceWorkItem(20L, BulkAnkiExportLogic.VideoSliceKey(2L, "文B"))
        val ep1b = BulkAnkiExportLogic.VideoSliceWorkItem(10L, BulkAnkiExportLogic.VideoSliceKey(1L, "文C"))
        val dupEp1a = BulkAnkiExportLogic.VideoSliceWorkItem(10L, BulkAnkiExportLogic.VideoSliceKey(1L, "文A"))
        val ep2b = BulkAnkiExportLogic.VideoSliceWorkItem(20L, BulkAnkiExportLogic.VideoSliceKey(2L, "文D"))

        val ordered = BulkAnkiExportLogic.orderVideoSlicesByEpisode(listOf(ep1a, ep2a, ep1b, dupEp1a, ep2b))
        assertEquals(listOf(ep1a, ep1b, ep2a, ep2b), ordered)
    }

    @Test
    fun slotNeedsVideoFetch_checksRequiredMappedMediaOnly() {
        val unslicedVideo = SentenceMediaSlot(sentence = "走る", mediaId = 5L, canFetchVideoSlice = true)
        assertTrue(BulkAnkiExportLogic.slotNeedsVideoFetch(unslicedVideo, needPhoto = true, needAudio = false))
        assertTrue(BulkAnkiExportLogic.slotNeedsVideoFetch(unslicedVideo, needPhoto = false, needAudio = true))
        assertFalse(BulkAnkiExportLogic.slotNeedsVideoFetch(unslicedVideo, needPhoto = false, needAudio = false))

        val cachedVideo = unslicedVideo.copy(screenshotFilePath = "/tmp/a.webp", audioFilePath = "/tmp/a.m4a")
        assertFalse(BulkAnkiExportLogic.slotNeedsVideoFetch(cachedVideo, needPhoto = true, needAudio = true))

        val photoOnly = SentenceMediaSlot(sentence = "歩く", photoUri = "content://media/1")
        assertFalse(BulkAnkiExportLogic.slotNeedsVideoFetch(photoOnly, needPhoto = true, needAudio = true))
    }

    @Test
    fun composeFinalFields_andSummaryRetryablesWorkPerContract() {
        val mapping = BulkAnkiExportLogic.ResolvedMapping(
            fieldLabelsByOrd = listOf("term", "sentence", "photo", "audio", "sentence_2", "photo_2", null),
            isSavedTemplate = true,
        )
        val draft = CardDraft(
            languageTag = LanguageTag.JAPANESE.name,
            itemType = ItemType.WORD.name,
            expression = "食べる",
            reading = "たべる",
            meaning = "to eat",
            sentence = "ご飯を食べる。",
            sentenceWords = listOf("ご飯", "食べる"),
            photoUri = null,
            languageLabel = "Japanese",
            levelBadge = "N5",
            corpusRank = 100,
            extraSentences = listOf(SentenceMediaSlot(sentence = "パンを食べる。")),
        )
        val fields = BulkAnkiExportLogic.composeFinalFields(
            mapping = mapping,
            resolvedText = DraftAdapter.resolve(draft),
            importedImagesBySlot = mapOf(0 to "<img src=\"a.webp\" />", 1 to "<img src=\"b.webp\" />"),
            importedAudioBySlot = mapOf(0 to "[sound:a.m4a]"),
        )
        assertEquals(
            listOf("食べる", "ご飯を食べる。", "<img src=\"a.webp\" />", "[sound:a.m4a]", "パンを食べる。", "<img src=\"b.webp\" />", ""),
            fields,
        )

        val k1 = CanonicalItemKey(LanguageTag.JAPANESE, ItemType.WORD, "食べる")
        val k2 = CanonicalItemKey(LanguageTag.JAPANESE, ItemType.WORD, "飲む")
        val k3 = CanonicalItemKey(LanguageTag.JAPANESE, ItemType.WORD, "走る")
        val summary = BulkAnkiExportLogic.BatchSummary(
            outcomes = listOf(
                BulkAnkiExportLogic.ItemOutcome(k1, BulkAnkiExportLogic.ItemOutcomeKind.CREATED, noteId = 1L),
                BulkAnkiExportLogic.ItemOutcome(k2, BulkAnkiExportLogic.ItemOutcomeKind.SKIPPED_DUPLICATE),
                BulkAnkiExportLogic.ItemOutcome(k3, BulkAnkiExportLogic.ItemOutcomeKind.SKIPPED_MEDIA_FAILED, detail = "slice failed"),
            ),
            cancelled = false,
        )
        assertEquals(1, summary.createdCount)
        assertEquals(1, summary.skippedDuplicateCount)
        assertEquals(1, summary.skippedMediaFailedCount)
        assertEquals(listOf(k3), summary.retryableItems)
        assertEquals(listOf(k1, k3), BulkAnkiExportActivity.parseItemsJson(BulkAnkiExportActivity.serializeItemsJson(listOf(k1, k3))))
    }
}
