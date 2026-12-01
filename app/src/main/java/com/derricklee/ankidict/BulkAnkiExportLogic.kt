package com.derricklee.ankidict

/**
 * Pure-Kotlin, JVM-testable planning and outcome logic for bulk Anki export from Folder View.
 */
object BulkAnkiExportLogic {

    data class ResolvedMapping(
        val fieldLabelsByOrd: List<String?>,
        val isSavedTemplate: Boolean,
    ) {
        val mappedCount: Int get() = fieldLabelsByOrd.count { it != null }

        val mappedPhotoSlots: Set<Int>
            get() = fieldLabelsByOrd.mapNotNull { ExportField.fromLabel(it) }
                .filter { it.isPhotoField }
                .mapNotNull { it.mediaSlotIndex }
                .toSet()

        val mappedAudioSlots: Set<Int>
            get() = fieldLabelsByOrd.mapNotNull { ExportField.fromLabel(it) }
                .filter { it.isAudioField }
                .mapNotNull { it.mediaSlotIndex }
                .toSet()
    }

    data class VideoSliceKey(
        val mediaId: Long,
        val sentence: String,
    )

    data class VideoSliceWorkItem(
        val docId: Long,
        val key: VideoSliceKey,
    )

    enum class ItemOutcomeKind {
        CREATED,
        SKIPPED_DUPLICATE,
        SKIPPED_MEDIA_FAILED,
        FAILED,
    }

    data class ItemOutcome(
        val key: CanonicalItemKey,
        val kind: ItemOutcomeKind,
        val detail: String = "",
        val noteId: Long? = null,
    )

    data class BatchSummary(
        val outcomes: List<ItemOutcome>,
        val cancelled: Boolean,
    ) {
        val createdCount: Int get() = outcomes.count { it.kind == ItemOutcomeKind.CREATED }
        val skippedDuplicateCount: Int get() = outcomes.count { it.kind == ItemOutcomeKind.SKIPPED_DUPLICATE }
        val skippedMediaFailedCount: Int get() = outcomes.count { it.kind == ItemOutcomeKind.SKIPPED_MEDIA_FAILED }
        val failedCount: Int get() = outcomes.count { it.kind == ItemOutcomeKind.FAILED }
        val retryableItems: List<CanonicalItemKey>
            get() = outcomes
                .filter { it.kind == ItemOutcomeKind.SKIPPED_MEDIA_FAILED || it.kind == ItemOutcomeKind.FAILED }
                .map { it.key }
        val problemOutcomes: List<ItemOutcome>
            get() = outcomes.filter { it.kind == ItemOutcomeKind.SKIPPED_MEDIA_FAILED || it.kind == ItemOutcomeKind.FAILED }
    }

    /** Resolves field mappings from a saved template if present, else auto-suggests by Anki field name. */
    fun resolveFieldMappings(
        fieldNames: List<String>,
        savedTemplate: List<CardTemplateMapping>,
    ): ResolvedMapping {
        if (savedTemplate.isNotEmpty()) {
            val byOrd = savedTemplate.associate { it.ordinal to it.fieldLabel }
            return ResolvedMapping(
                fieldLabelsByOrd = fieldNames.indices.map { byOrd[it] },
                isSavedTemplate = true,
            )
        }
        return ResolvedMapping(
            fieldLabelsByOrd = fieldNames.map { ExportField.suggestLabelForAnkiField(it) },
            isSavedTemplate = false,
        )
    }

    /**
     * Groups and deduplicates unsliced video cues by `docId` (preserving first-seen episode order)
     * so `VideoSliceService`'s 3-episode warm session cache probes each episode at most once.
     */
    fun orderVideoSlicesByEpisode(items: List<VideoSliceWorkItem>): List<VideoSliceWorkItem> {
        val seenKeys = LinkedHashSet<VideoSliceKey>()
        val byDocId = LinkedHashMap<Long, MutableList<VideoSliceWorkItem>>()
        for (item in items) {
            if (seenKeys.add(item.key)) {
                byDocId.getOrPut(item.docId) { mutableListOf() }.add(item)
            }
        }
        return byDocId.values.flatten()
    }

    /**
     * Returns true when [slot] needs a video slice fetch because at least one mapped media role
     * (`needPhoto` / `needAudio`) is missing its local file and a sliceable video cue exists.
     */
    fun slotNeedsVideoFetch(
        slot: SentenceMediaSlot,
        needPhoto: Boolean,
        needAudio: Boolean,
    ): Boolean {
        if (slot.mediaId < 0L || !slot.canFetchVideoSlice) return false
        val missingScreenshot = needPhoto && slot.screenshotFilePath.isNullOrBlank() && slot.photoUri.isNullOrBlank()
        val missingAudio = needAudio && slot.audioFilePath.isNullOrBlank()
        return missingScreenshot || missingAudio
    }

    /**
     * Composes final Anki field strings for one note given resolved text values and already-imported
     * media tags keyed by 0-based sentence slot.
     */
    fun composeFinalFields(
        mapping: ResolvedMapping,
        resolvedText: Map<ExportField, String>,
        importedImagesBySlot: Map<Int, String>,
        importedAudioBySlot: Map<Int, String>,
    ): List<String> = mapping.fieldLabelsByOrd.map { label ->
        val field = ExportField.fromLabel(label) ?: return@map ""
        val slotIdx = field.mediaSlotIndex
        when {
            field.isPhotoField -> slotIdx?.let { importedImagesBySlot[it] }.orEmpty()
            field.isAudioField -> slotIdx?.let { importedAudioBySlot[it] }.orEmpty()
            else -> resolvedText[field].orEmpty()
        }
    }
}
