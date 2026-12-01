package com.derricklee.ankidict

import org.json.JSONArray
import org.json.JSONObject

/**
 * The wizard's export vocabulary — the stable contract between AnkiBiki internals and saved
 * card templates (docs/card-creation-wizard-plan.md). Templates persist these labels, NEVER
 * internal column names; when internal models change, update DraftAdapter, not the enum,
 * and the contract test in testDebugUnitTest guards every mapping.
 */
enum class ExportField(val label: String) {
    TERM("term"),
    READING("reading"),
    MEANING("meaning"),
    /** v11 (user 2026-11-15: "I want to be able to add my own definition and notes"): the
     * user-authored text, distinct from dictionary `meaning`; mappable like any other field. */
    USER_DEFINITION("user_definition"),
    USER_NOTES("user_notes"),
    KANJI_DECOMPOSITION("kanji_decomposition"),
    SENTENCE("sentence"),
    SENTENCE_WORDS("sentence_words"),
    PHOTO("photo"),
    AUDIO("audio"),
    SENTENCE_2("sentence_2"),
    PHOTO_2("photo_2"),
    AUDIO_2("audio_2"),
    SENTENCE_3("sentence_3"),
    PHOTO_3("photo_3"),
    AUDIO_3("audio_3"),
    LANGUAGE("language"),
    LEVEL("level"),
    RANK("rank"),
    ;

    val isPhotoField: Boolean get() = this == PHOTO || this == PHOTO_2 || this == PHOTO_3
    val isAudioField: Boolean get() = this == AUDIO || this == AUDIO_2 || this == AUDIO_3

    /** 0-based sentence slot (0 = Sentence 1, 1 = Sentence 2, 2 = Sentence 3), or null. */
    val mediaSlotIndex: Int?
        get() = when (this) {
            PHOTO, AUDIO, SENTENCE -> 0
            PHOTO_2, AUDIO_2, SENTENCE_2 -> 1
            PHOTO_3, AUDIO_3, SENTENCE_3 -> 2
            else -> null
        }

    companion object {
        fun fromLabel(label: String?): ExportField? = entries.firstOrNull { it.label == label }
        val labels: List<String> get() = entries.map { it.label }

        /**
         * Best-effort initial field suggestion when no saved template exists yet for a deck/model
         * (e.g., the "Mined Japanese" note type). Returns null for unknown or intentionally blank
         * fields like `Sentence1_EN`.
         */
        fun suggestLabelForAnkiField(ankiFieldName: String): String? =
            when (ankiFieldName.trim().lowercase()) {
                "word", "expression", "term", "vocab", "vocabulary", "単語" -> TERM.label
                "hint" -> SENTENCE.label
                "kana", "reading", "furigana", "pinyin", "読み", "かな" -> READING.label
                "meaning", "translation", "definition", "glossary", "意味" -> MEANING.label
                "kanjidecomposition", "kanji_decomposition", "kanji", "decomposition", "constituents" ->
                    KANJI_DECOMPOSITION.label
                "sentence", "sentence1", "sentence1_jp", "sentence_1_jp", "example", "例文" ->
                    SENTENCE.label
                "photo", "image", "picture", "screenshot", "sentence1_image", "sentence_1_image" ->
                    PHOTO.label
                "audio", "sound", "sentenceaudio", "sentence1_audio", "sentence_1_audio" ->
                    AUDIO.label
                "sentence2", "sentence2_jp", "sentence_2_jp" -> SENTENCE_2.label
                "sentence2_image", "sentence_2_image", "photo2", "image2" -> PHOTO_2.label
                "sentence2_audio", "sentence_2_audio", "audio2" -> AUDIO_2.label
                "sentence3", "sentence3_jp", "sentence_3_jp" -> SENTENCE_3.label
                "sentence3_image", "sentence_3_image", "photo3", "image3" -> PHOTO_3.label
                "sentence3_audio", "sentence_3_audio", "audio3" -> AUDIO_3.label
                "notes", "usernotes", "user_notes", "メモ" -> USER_NOTES.label
                else -> null
            }
    }
}

/** One sentence slot's text + media pointers (used for Sentence 1, 2, and 3 on a card). */
data class SentenceMediaSlot(
    val sentence: String,
    val photoUri: String? = null,
    val screenshotFilePath: String? = null,
    val audioFilePath: String? = null,
    val mediaId: Long = -1L,
    val canFetchVideoSlice: Boolean = false,
) {
    val hasScreenshotSource: Boolean
        get() = !screenshotFilePath.isNullOrBlank() || !photoUri.isNullOrBlank() || canFetchVideoSlice

    val hasAudioSource: Boolean
        get() = !audioFilePath.isNullOrBlank() || canFetchVideoSlice

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("sentence", sentence)
        put("photoUri", photoUri ?: JSONObject.NULL)
        put("screenshotFilePath", screenshotFilePath ?: JSONObject.NULL)
        put("audioFilePath", audioFilePath ?: JSONObject.NULL)
        put("mediaId", mediaId)
        put("canFetchVideoSlice", canFetchVideoSlice)
    }

    companion object {
        fun fromJsonObject(o: JSONObject): SentenceMediaSlot = SentenceMediaSlot(
            sentence = o.optString("sentence"),
            photoUri = if (!o.has("photoUri") || o.isNull("photoUri")) null else o.getString("photoUri"),
            screenshotFilePath = if (!o.has("screenshotFilePath") || o.isNull("screenshotFilePath")) null else o.getString("screenshotFilePath"),
            audioFilePath = if (!o.has("audioFilePath") || o.isNull("audioFilePath")) null else o.getString("audioFilePath"),
            mediaId = o.optLong("mediaId", -1L),
            canFetchVideoSlice = o.optBoolean("canFetchVideoSlice", false),
        )
    }
}

/**
 * The reviewed draft handed to the wizard: one item + primary selected sentence (Slot 0) +
 * optional extra sentences (Slots 1 & 2) + kanji decomposition tree JSON.
 */
data class CardDraft(
    val languageTag: String,
    val itemType: String,
    val expression: String,
    val reading: String,
    val meaning: String,
    val sentence: String,
    val sentenceWords: List<String>,
    val photoUri: String?,
    val languageLabel: String,
    val levelBadge: String?,
    val corpusRank: Int?,
    /** v11: user-authored definition/notes ride the draft like any other source (default "" = unset). */
    val userDefinition: String = "",
    val userNotes: String = "",
    /** Local WebP video-frame screenshot path (saved clip or cached slice); preferred over [photoUri]. */
    val screenshotFilePath: String? = null,
    /** Local M4A sentence audio clip path (saved clip or cached slice). */
    val audioFilePath: String? = null,
    /** Video media_refs.id when Sentence 1 comes from a video cue (enables on-demand slicing). */
    val mediaId: Long = -1L,
    /** True when Sentence 1 has a sliceable video cue even if not yet cached locally. */
    val canFetchVideoSlice: Boolean = false,
    /** JSON array of recursive kanji decomposition trees for Anki's interactive tree renderer. */
    val kanjiDecompositionJson: String = "",
    /** Additional sentences (index 0 = Sentence 2, index 1 = Sentence 3) with their media. */
    val extraSentences: List<SentenceMediaSlot> = emptyList(),
) {
    val primarySlot: SentenceMediaSlot
        get() = SentenceMediaSlot(
            sentence = sentence,
            photoUri = photoUri,
            screenshotFilePath = screenshotFilePath,
            audioFilePath = audioFilePath,
            mediaId = mediaId,
            canFetchVideoSlice = canFetchVideoSlice,
        )

    /** Returns the slot for 0 (Sentence 1), 1 (Sentence 2), or 2 (Sentence 3). */
    fun slot(index: Int): SentenceMediaSlot? = when (index) {
        0 -> primarySlot
        else -> extraSentences.getOrNull(index - 1)
    }

    val hasScreenshotSource: Boolean
        get() = primarySlot.hasScreenshotSource

    val hasAudioSource: Boolean
        get() = primarySlot.hasAudioSource

    fun toJson(): String = JSONObject().apply {
        put("languageTag", languageTag)
        put("itemType", itemType)
        put("expression", expression)
        put("reading", reading)
        put("meaning", meaning)
        put("sentence", sentence)
        put("sentenceWords", JSONArray(sentenceWords))
        put("photoUri", photoUri ?: JSONObject.NULL)
        put("languageLabel", languageLabel)
        put("levelBadge", levelBadge ?: JSONObject.NULL)
        put("corpusRank", corpusRank ?: JSONObject.NULL)
        put("userDefinition", userDefinition)
        put("userNotes", userNotes)
        put("screenshotFilePath", screenshotFilePath ?: JSONObject.NULL)
        put("audioFilePath", audioFilePath ?: JSONObject.NULL)
        put("mediaId", mediaId)
        put("canFetchVideoSlice", canFetchVideoSlice)
        put("kanjiDecompositionJson", kanjiDecompositionJson)
        put("extraSentences", JSONArray().apply {
            extraSentences.forEach { put(it.toJsonObject()) }
        })
    }.toString()

    companion object {
        fun fromJson(json: String): CardDraft? = runCatching {
            val o = JSONObject(json)
            val extras = mutableListOf<SentenceMediaSlot>()
            val extrasArr = o.optJSONArray("extraSentences")
            if (extrasArr != null) {
                for (i in 0 until extrasArr.length()) {
                    extras += SentenceMediaSlot.fromJsonObject(extrasArr.getJSONObject(i))
                }
            }
            CardDraft(
                languageTag = o.getString("languageTag"),
                itemType = o.getString("itemType"),
                expression = o.getString("expression"),
                reading = o.getString("reading"),
                meaning = o.getString("meaning"),
                sentence = o.getString("sentence"),
                sentenceWords = o.getJSONArray("sentenceWords").let { a ->
                    (0 until a.length()).map { a.getString(it) }
                },
                photoUri = if (o.isNull("photoUri")) null else o.getString("photoUri"),
                languageLabel = o.getString("languageLabel"),
                levelBadge = if (o.isNull("levelBadge")) null else o.getString("levelBadge"),
                corpusRank = if (o.isNull("corpusRank")) null else o.getInt("corpusRank"),
                // opt* not getString: drafts persisted before v11/media export lack these keys.
                userDefinition = o.optString("userDefinition"),
                userNotes = o.optString("userNotes"),
                screenshotFilePath = if (!o.has("screenshotFilePath") || o.isNull("screenshotFilePath")) null else o.getString("screenshotFilePath"),
                audioFilePath = if (!o.has("audioFilePath") || o.isNull("audioFilePath")) null else o.getString("audioFilePath"),
                mediaId = o.optLong("mediaId", -1L),
                canFetchVideoSlice = o.optBoolean("canFetchVideoSlice", false),
                kanjiDecompositionJson = o.optString("kanjiDecompositionJson"),
                extraSentences = extras,
            )
        }.getOrNull()

        /** Build from live data; [sentenceWords] comes from the repository's candidate query. */
        fun of(
            detail: ExtractedItemDetail,
            sentence: String,
            sentenceWords: List<String>,
            screenshotFilePath: String? = null,
            audioFilePath: String? = null,
            mediaId: Long = -1L,
            canFetchVideoSlice: Boolean = false,
            explicitPhotoUri: String? = null,
            kanjiDecompositionJson: String = "",
            extraSentences: List<SentenceMediaSlot> = emptyList(),
        ): CardDraft =
            CardDraft(
                languageTag = detail.languageTag.name,
                itemType = detail.itemType.name,
                expression = detail.expression,
                reading = detail.kana.ifBlank { detail.kanji },
                meaning = detail.meaning,
                sentence = sentence,
                sentenceWords = sentenceWords,
                photoUri = explicitPhotoUri ?: sentencePhotoUri(detail, sentence),
                languageLabel = when (detail.languageTag) {
                    LanguageTag.JAPANESE -> "Japanese"
                    LanguageTag.CHINESE -> "Chinese"
                    else -> detail.languageTag.name
                },
                levelBadge = detail.levelBadge,
                corpusRank = detail.corpusRank,
                userDefinition = detail.userDefinition.orEmpty(),
                userNotes = detail.userNotes.orEmpty(),
                screenshotFilePath = screenshotFilePath,
                audioFilePath = audioFilePath,
                mediaId = mediaId,
                canFetchVideoSlice = canFetchVideoSlice,
                kanjiDecompositionJson = kanjiDecompositionJson,
                extraSentences = extraSentences,
            )

        private fun sentencePhotoUri(detail: ExtractedItemDetail, sentence: String): String? {
            val matched = detail.matchedSentences.firstOrNull { it.sentence == sentence }
            if (matched != null && matched.mediaKind != "photo") return null
            val photoId = matched?.photoId
                ?: detail.photos.firstOrNull()?.mediaStoreId ?: return null
            return detail.photos.firstOrNull { it.mediaStoreId == photoId }?.contentUri
        }
    }
}

/**
 * Serializes [DecompositionNode] trees into the compact JSON array format rendered by the
 * "Mined Japanese" Anki card template's interactive directory tree.
 */
object KanjiDecompositionSerializer {
    fun toJson(trees: List<DecompositionNode>): String {
        if (trees.isEmpty()) return ""
        val arr = JSONArray()
        trees.forEach { arr.put(nodeToJson(it)) }
        return arr.toString()
    }

    private fun nodeToJson(node: DecompositionNode): JSONObject = JSONObject().apply {
        put("char", node.character)
        if (!node.meaning.isNullOrBlank()) {
            put("meaning", node.meaning)
        }
        if (node.children.isNotEmpty()) {
            val childrenArr = JSONArray()
            node.children.forEach { childrenArr.put(nodeToJson(it)) }
            put("children", childrenArr)
        }
    }
}

/** Draft -> export values. The one tested seam between internal models and templates. */
object DraftAdapter {
    const val WORDS_JOINER = "、"

    fun resolve(draft: CardDraft): Map<ExportField, String> = mapOf(
        ExportField.TERM to draft.expression,
        ExportField.READING to draft.reading,
        ExportField.MEANING to draft.meaning,
        // v11 user-authored sources: empty until the user fills them on the word view.
        ExportField.USER_DEFINITION to draft.userDefinition,
        ExportField.USER_NOTES to draft.userNotes,
        ExportField.KANJI_DECOMPOSITION to draft.kanjiDecompositionJson,
        ExportField.SENTENCE to draft.sentence,
        ExportField.SENTENCE_WORDS to draft.sentenceWords.joinToString(WORDS_JOINER),
        // photo and audio slots are materialized at write time (media import), not as plain text:
        ExportField.PHOTO to "",
        ExportField.AUDIO to "",
        ExportField.SENTENCE_2 to draft.extraSentences.getOrNull(0)?.sentence.orEmpty(),
        ExportField.PHOTO_2 to "",
        ExportField.AUDIO_2 to "",
        ExportField.SENTENCE_3 to draft.extraSentences.getOrNull(1)?.sentence.orEmpty(),
        ExportField.PHOTO_3 to "",
        ExportField.AUDIO_3 to "",
        ExportField.LANGUAGE to draft.languageLabel,
        ExportField.LEVEL to draft.levelBadge.orEmpty(),
        ExportField.RANK to draft.corpusRank?.toString().orEmpty(),
    )

    /** Compose one Anki field: prefix + value + suffix, or empty for unbound rows (Q7). */
    fun compose(value: String, prefix: String, suffix: String): String = prefix + value + suffix
}

/** One persisted template row: which export field feeds which Anki ordinal (null = unbound). */
data class CardTemplateMapping(val ordinal: Int, val fieldLabel: String?) {
    companion object {
        fun jsonOf(rows: List<CardTemplateMapping>): String = JSONArray().apply {
            rows.forEach { put(JSONObject().put("ord", it.ordinal).put("field", it.fieldLabel ?: JSONObject.NULL)) }
        }.toString()

        fun parse(json: String?): List<CardTemplateMapping> = runCatching {
            val a = JSONArray(json ?: return emptyList())
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                CardTemplateMapping(o.getInt("ord"), if (o.isNull("field")) null else o.getString("field"))
            }
        }.getOrDefault(emptyList())
    }
}
