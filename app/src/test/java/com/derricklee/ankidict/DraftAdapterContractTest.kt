package com.derricklee.ankidict

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Contract gate for the wizard's export vocabulary (docs/card-creation-wizard-plan.md):
 * every ExportField's value extraction is pinned here. Internal model changes must pass
 * through DraftAdapter — if a mapping changes, this test must change deliberately, never
 * silently, because saved user templates reference these labels.
 */
class DraftAdapterContractTest {
    private val draft = CardDraft(
        languageTag = LanguageTag.JAPANESE.name,
        itemType = ItemType.WORD.name,
        expression = "溺れる",
        reading = "おぼれる",
        meaning = "to drown",
        sentence = "彼は湖で溺れた。",
        sentenceWords = listOf("彼", "湖", "溺れる"),
        photoUri = "content://media/external/images/media/42",
        languageLabel = "Japanese",
        levelBadge = "N2",
        corpusRank = 812,
    )

    @Test
    fun everyField_resolvesPerContract() {
        val v = DraftAdapter.resolve(draft)
        assertEquals("溺れる", v[ExportField.TERM])
        assertEquals("おぼれる", v[ExportField.READING])
        assertEquals("to drown", v[ExportField.MEANING])
        // v11 (user 2026-11-15): user-authored sources; the fixture draft leaves them unset.
        assertEquals("", v[ExportField.USER_DEFINITION])
        assertEquals("", v[ExportField.USER_NOTES])
        assertEquals("", v[ExportField.KANJI_DECOMPOSITION])
        assertEquals("彼は湖で溺れた。", v[ExportField.SENTENCE])
        assertEquals("彼、湖、溺れる", v[ExportField.SENTENCE_WORDS])
        assertEquals("", v[ExportField.PHOTO]) // materialized at write time, never plain text
        assertEquals("", v[ExportField.AUDIO]) // materialized at write time, never plain text
        assertEquals("", v[ExportField.SENTENCE_2])
        assertEquals("", v[ExportField.PHOTO_2])
        assertEquals("", v[ExportField.AUDIO_2])
        assertEquals("", v[ExportField.SENTENCE_3])
        assertEquals("", v[ExportField.PHOTO_3])
        assertEquals("", v[ExportField.AUDIO_3])
        assertEquals("Japanese", v[ExportField.LANGUAGE])
        assertEquals("N2", v[ExportField.LEVEL])
        assertEquals("812", v[ExportField.RANK])
    }

    @Test
    fun userDefinitionAndNotes_resolveWhenSet() {
        val filled = draft.copy(userDefinition = "水没して死ぬ", userNotes = "compare 溺らす (trans.)")
        val v = DraftAdapter.resolve(filled)
        assertEquals("水没して死ぬ", v[ExportField.USER_DEFINITION])
        assertEquals("compare 溺らす (trans.)", v[ExportField.USER_NOTES])
    }

    @Test
    fun enumLabels_areStableNames() {
        // These strings are persisted in card_templates; renaming one breaks saved templates.
        assertEquals(
            listOf(
                "term", "reading", "meaning", "user_definition", "user_notes",
                "kanji_decomposition",
                "sentence", "sentence_words", "photo", "audio",
                "sentence_2", "photo_2", "audio_2",
                "sentence_3", "photo_3", "audio_3",
                "language", "level", "rank",
            ),
            ExportField.entries.map { it.label },
        )
        assertEquals(ExportField.TERM, ExportField.fromLabel("term"))
        assertEquals(ExportField.AUDIO, ExportField.fromLabel("audio"))
        assertEquals(ExportField.KANJI_DECOMPOSITION, ExportField.fromLabel("kanji_decomposition"))
        assertEquals(ExportField.SENTENCE_3, ExportField.fromLabel("sentence_3"))
        assertEquals(null, ExportField.fromLabel("nonsense"))
        assertEquals(null, ExportField.fromLabel(null))
    }

    @Test
    fun suggestLabelForAnkiField_mapsMinedJapaneseFields() {
        assertEquals("term", ExportField.suggestLabelForAnkiField("Word"))
        assertEquals("sentence", ExportField.suggestLabelForAnkiField("Hint"))
        assertEquals("reading", ExportField.suggestLabelForAnkiField("Kana"))
        assertEquals("meaning", ExportField.suggestLabelForAnkiField("Meaning"))
        assertEquals("kanji_decomposition", ExportField.suggestLabelForAnkiField("KanjiDecomposition"))
        assertEquals("sentence", ExportField.suggestLabelForAnkiField("Sentence1_JP"))
        assertEquals(null, ExportField.suggestLabelForAnkiField("Sentence1_EN"))
        assertEquals("photo", ExportField.suggestLabelForAnkiField("Sentence1_Image"))
        assertEquals("audio", ExportField.suggestLabelForAnkiField("Sentence1_Audio"))
        assertEquals("sentence_2", ExportField.suggestLabelForAnkiField("Sentence2_JP"))
        assertEquals(null, ExportField.suggestLabelForAnkiField("Sentence2_EN"))
        assertEquals("photo_2", ExportField.suggestLabelForAnkiField("Sentence2_Image"))
        assertEquals("audio_2", ExportField.suggestLabelForAnkiField("Sentence2_Audio"))
        assertEquals("sentence_3", ExportField.suggestLabelForAnkiField("Sentence3_JP"))
        assertEquals(null, ExportField.suggestLabelForAnkiField("Sentence3_EN"))
        assertEquals("photo_3", ExportField.suggestLabelForAnkiField("Sentence3_Image"))
        assertEquals("audio_3", ExportField.suggestLabelForAnkiField("Sentence3_Audio"))
    }

    @Test
    fun kanjiDecompositionSerializer_outputsExpectedTreeJson() {
        val tree = DecompositionNode(
            character = "溺",
            operator = "⿰",
            meaning = "drown",
            isHeisigPrimitive = false,
            children = listOf(
                DecompositionNode("氵", null, "water", true, emptyList()),
                DecompositionNode("弱", null, "weak", false, emptyList()),
            ),
        )
        val json = KanjiDecompositionSerializer.toJson(listOf(tree))
        val parsed = JSONArray(json)
        assertEquals(1, parsed.length())
        val root = parsed.getJSONObject(0)
        assertEquals("溺", root.getString("char"))
        assertEquals("drown", root.getString("meaning"))
        val children = root.getJSONArray("children")
        assertEquals(2, children.length())
        assertEquals("氵", children.getJSONObject(0).getString("char"))
        assertEquals("water", children.getJSONObject(0).getString("meaning"))
        assertEquals("弱", children.getJSONObject(1).getString("char"))
        assertEquals("weak", children.getJSONObject(1).getString("meaning"))
        assertEquals("", KanjiDecompositionSerializer.toJson(emptyList()))
    }

    @Test
    fun compose_wrapsValueWithAffixes() {
        assertEquals("【溺れる】", DraftAdapter.compose("溺れる", "【", "】"))
        assertEquals("溺れる", DraftAdapter.compose("溺れる", "", ""))
        assertEquals("", DraftAdapter.compose("", "", ""))
    }

    @Test
    fun missingOptionalValues_resolveEmpty() {
        val sparse = draft.copy(levelBadge = null, corpusRank = null, photoUri = null, sentenceWords = emptyList())
        val v = DraftAdapter.resolve(sparse)
        assertEquals("", v[ExportField.LEVEL])
        assertEquals("", v[ExportField.RANK])
        assertEquals("", v[ExportField.SENTENCE_WORDS])
    }

    @Test
    fun draftJson_roundTrips() {
        val back = CardDraft.fromJson(draft.toJson())
        assertEquals(draft, back)

        val videoDraft = draft.copy(
            photoUri = null,
            screenshotFilePath = "/data/files/saved_video_clips/clip_m1_abc.webp",
            audioFilePath = "/data/files/saved_video_clips/clip_m1_abc.m4a",
            mediaId = 7L,
            canFetchVideoSlice = true,
            kanjiDecompositionJson = """[{"char":"溺","meaning":"drown"}]""",
            extraSentences = listOf(
                SentenceMediaSlot(sentence = "二番目の文。", photoUri = "content://media/2"),
                SentenceMediaSlot(sentence = "三番目の文。", mediaId = 9L, canFetchVideoSlice = true),
            ),
        )
        assertEquals(videoDraft, CardDraft.fromJson(videoDraft.toJson()))
        assertEquals(true, videoDraft.hasScreenshotSource)
        assertEquals(true, videoDraft.hasAudioSource)
        assertEquals("二番目の文。", DraftAdapter.resolve(videoDraft)[ExportField.SENTENCE_2])
        assertEquals("三番目の文。", DraftAdapter.resolve(videoDraft)[ExportField.SENTENCE_3])
        assertEquals("""[{"char":"溺","meaning":"drown"}]""", DraftAdapter.resolve(videoDraft)[ExportField.KANJI_DECOMPOSITION])

        assertEquals(null, CardDraft.fromJson("{not json"))
    }
}
