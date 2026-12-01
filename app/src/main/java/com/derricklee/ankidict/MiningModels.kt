package com.derricklee.ankidict

enum class LanguageTag {
    JAPANESE,
    CHINESE,
    NA,
}

enum class PhotoStatus {
    KEEP,
    IGNORED,
    DELETED,
    DUPLICATE,
}

enum class ItemType {
    WORD,
    GRAMMAR,
}

enum class OccurrenceState {
    UNSEEN,
    SEEN,
    DELETED,
}

enum class ItemVisibility {
    ACTIVE,
    HIDDEN,
    ARCHIVED,
}

enum class SortField {
    OCCURRENCE_COUNT,
    DATE_ADDED,
    CORPUS_RANK,
}

enum class SortDirection {
    OFF,
    DESC,
    ASC,
}

enum class OccurrenceSortOrder {
    NEWEST_FIRST,
    OCCURRENCE_COUNT_DESC,
    CORPUS_RANK_ASC,
    LEVEL_ASC,
}

enum class OccurrenceFilter {
    HAS_ANKI_CARD,
    NO_ANKI_CARD,
}

/** Inbox media-source filter (stage-2 U2, docs/sentence-media-refs-design.md §4).
 *  ALL = mixed inbox (D3 default); PHOTO = kind='photo'; NON_PHOTO = video_cues + future kinds. */
enum class MediaKindFilter {
    ALL,
    PHOTO,
    NON_PHOTO,
}

data class OccurrenceQuery(
    val languageTag: LanguageTag = LanguageTag.JAPANESE,
    val itemType: ItemType,
    val sortOrder: OccurrenceSortOrder = OccurrenceSortOrder.NEWEST_FIRST,
    val sortCriteria: List<Pair<SortField, SortDirection>> = emptyList(),
    val visibilities: Set<ItemVisibility> = setOf(ItemVisibility.ACTIVE),
    val filters: Set<OccurrenceFilter> = emptySet(),
    val limit: Int? = null,
    val mediaKindFilter: MediaKindFilter = MediaKindFilter.ALL,
)

data class ScrapedPhoto(
    val mediaStoreId: Long,
    val contentUri: String,
    val dateAdded: Long,
    val languageTag: LanguageTag,
    val extractedText: String,
    val ocrBlocksJson: String? = null,
    val status: PhotoStatus,
    val duplicateOfPhotoId: Long? = null,
    /** Set by a confirmed user text change; only an accepted image rescan clears photo protection. */
    val modifiedByUserFlag: Boolean = false,
    /**
     * Explicitly marked GOLD in the photo view (user decision 2026-11-13): gold membership is
     * the mark itself, NOT the touched/edit flag — partial edits across multiple passes no longer
     * imply verification, and never-edited perfect photos can join the gold set. A full image
     * rescan replaces the text, so it clears the mark; user text edits keep it.
     */
    val isGold: Boolean = false,
    /**
     * v11 photo flagger (user 2026-11-15): a flag COLOR STRING, deliberately decoupled from any
     * palette — PhotoFlagPalette resolves today's fixed keys but a #RRGGBB string round-trips
     * unchanged, so wiring in a color picker later needs no schema or storage change.
     * null = no flag. Set ONLY via MiningRepository.setPhotoFlag; photo upserts preserve it.
     */
    val flagColor: String? = null,
)

data class CanonicalItemKey(
    val languageTag: LanguageTag,
    val itemType: ItemType,
    val expression: String,
)

data class ExtractedOccurrenceRow(
    val occurrenceId: Long,
    val languageTag: LanguageTag,
    val itemType: ItemType,
    val expression: String,
    val deckName: String?,
    val occurrenceCount: Int,
    val levelBadge: String?,
    val corpusRank: Int?,
    val createdAt: Long,
    /** Stored reading (kana for JP, pinyin for ZH) — feeds the romaji search matcher. */
    val kana: String? = null,
    val folderName: String? = null,
    /** v15 media_refs.kind ('photo' | 'video_cues' | future) for inbox source badges (U1). */
    val mediaKind: String = "photo",
    /** Photo anchor for photo-backed occurrences (-1 for non-photo rows). */
    val photoId: Long = -1L,
    /** v15 media_refs.id anchoring this occurrence's sentence (photo or video). */
    val mediaId: Long = -1L,
    /** Stored sentence text for this occurrence (opens SentenceDetailActivity on tap). */
    val sentence: String = "",
) {
    fun canonicalKey(): CanonicalItemKey = CanonicalItemKey(languageTag, itemType, expression)

    fun formatFrequencyColumn(): String = formatFrequencySummary(occurrenceCount, levelBadge, corpusRank)
}

/**
 * One canonical word/grammar for the Words (definition) tab: unique per
 * (languageTag, itemType, expression) — the `extracted_items` primary key.
 * [occurrenceId] is the most recent live occurrence (tap target for the detail view),
 * or -1 when the item has none on a kept photo.
 */
data class WordDefinitionRow(
    val occurrenceId: Long,
    val languageTag: LanguageTag,
    val itemType: ItemType,
    val expression: String,
    val kana: String?,
    val meaning: String,
    val occurrenceCount: Int,
    val levelBadge: String?,
    val corpusRank: Int?,
    val ankiNoteId: Long? = null,
    val ankiDeckNames: List<String> = emptyList(),
) {
    fun formatFrequencyColumn(): String = formatFrequencySummary(occurrenceCount, levelBadge, corpusRank)
    fun canonicalKey(): CanonicalItemKey = CanonicalItemKey(languageTag, itemType, expression)
}

data class MatchedSentence(
    val occurrenceId: Long,
    val photoId: Long,
    val sentence: String,
    /** Persists through text reprocessing; fresh image rescans generate new, unmodified sentences. */
    val modifiedByUserFlag: Boolean = false,
    val createdAt: Long = 0L,
    /** v15 media_refs.kind ('photo' | 'video_cues' | future). Non-photo rows are
     *  text-only viewers (U4: read-only until the media stages land). */
    val mediaKind: String = "photo",
    val mediaLabel: String? = null,
    /** v15 media_refs.id of this occurrence's source (user request 2026-11-26: lets the
     *  single-sentence view media-anchor chips/editor/delete for non-photo media). */
    val mediaId: Long = -1L,
)

/** Non-photo source summary for word detail (stage-2 R4 / U3). */
data class MediaSourceItem(
    val mediaId: Long,
    val mediaKind: String,
    val label: String,
    val occurrenceCount: Int,
)

data class ExtractedItemDetail(
    val languageTag: LanguageTag,
    val itemType: ItemType,
    val expression: String,
    val kanji: String,
    val kana: String,
    val meaning: String,
    val levelBadge: String?,
    val corpusRank: Int?,
    val ankiAccountId: String?,
    val deckId: Long?,
    val deckName: String?,
    val ankiNoteId: Long?,
    val isHidden: Boolean,
    val visibility: ItemVisibility = if (isHidden) ItemVisibility.HIDDEN else ItemVisibility.ACTIVE,
    val occurrenceCount: Int,
    val photos: List<ScrapedPhoto>,
    val sentences: List<String>,
    val matchedSentences: List<MatchedSentence> = emptyList(),
    /** v11 user-authored definition (user 2026-11-15): shown ABOVE the dictionary meaning. */
    val userDefinition: String? = null,
    /** v11 user notes, own section; free text. */
    val userNotes: String? = null,
    /** v11 folder membership (1:1, user answer 2026-11-15). */
    val folderId: Long? = null,
    val folderName: String? = null,
    /** v13 (docs/item-meaning-reselect-proposal.md): user-selected dictionary entry key.
     *  When set, re-mining re-resolves the SYSTEM definition from this entry instead of
     *  the automatic first-match heuristic. NULL/NULL = auto. */
    val pickedHeadword: String? = null,
    val pickedReading: String? = null,
    /** v16 merged definition model (docs/definition-model-design.md §3.1): where the
     *  shown meaning came from, and the revert target when the user overwrote it. */
    val definitionSource: DefinitionSource = DefinitionSource.AUTO,
    val systemMeaning: String? = null,
    /** Stage-2 M2 (R4 / U3): grouped non-photo media sources (show + Sx-Ey), never fake photos. */
    val mediaSources: List<MediaSourceItem> = emptyList(),
    /** True when backed by an `extracted_items` row; false for 0-occurrence `user_words`-only entries. */
    val hasExtractedItemRow: Boolean = true,
    /** True when `(languageTag, expression)` has an entry in `user_words` (ユーザー事典). */
    val isUserDictionaryWord: Boolean = false,
    /** Live reverse-lookup sentences in the corpus containing `expression` not yet linked in `item_occurrences`. */
    val unlinkedSentences: List<MatchedSentence> = emptyList(),
) {
    fun formatFrequencyLine(): String = formatFrequencySummary(occurrenceCount, levelBadge, corpusRank)
}

/** v11 word folder (user 2026-11-15). [wordCount] = items currently assigned to it. */
data class WordFolder(
    val id: Long,
    val name: String,
    val skipInbox: Boolean,
    val wordCount: Int = 0,
)

fun formatFrequencySummary(
    occurrenceCount: Int,
    levelBadge: String?,
    corpusRank: Int?,
): String {
    val parts = mutableListOf("${occurrenceCount}回")
    val corpusParts = listOfNotNull(
        levelBadge?.takeIf { it.isNotBlank() },
        corpusRank?.let { "#$it" },
    )
    if (corpusParts.isNotEmpty()) {
        parts.add(corpusParts.joinToString(" "))
    }
    return parts.joinToString(" · ")
}
