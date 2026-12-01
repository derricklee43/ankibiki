package com.derricklee.ankidict

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executes pre-flight inspection and bulk Anki card creation for a list of folder words:
 *  - Detects duplicates via AnkiDroid's batched `findDuplicateKeys` + local `anki_note_id`.
 *  - Automatically slices missing video screenshots & audio grouped by episode (`docId`) to
 *    maximize `VideoSliceService`'s 3-episode warm session cache.
 *  - Skips any word whose expected screenshot/audio fetch or Anki media import fails (never
 *    writing partial/broken cards) and records it for one-tap retry.
 *  - Links each created note immediately via `updateExtractedItemAnkiMatch` so cancellation is safe.
 */
object BulkAnkiExportRunner {

    data class PlannedItem(
        val key: CanonicalItemKey,
        val draft: CardDraft,
        val isDuplicate: Boolean,
        val pendingVideoSlices: List<Pair<Int, BulkAnkiExportLogic.VideoSliceWorkItem>>,
    )

    data class PreflightPlan(
        val deckId: Long,
        val deckName: String,
        val modelId: Long,
        val modelName: String,
        val fieldNames: List<String>,
        val mapping: BulkAnkiExportLogic.ResolvedMapping,
        val items: List<PlannedItem>,
    ) {
        fun activeItems(skipDuplicates: Boolean): List<PlannedItem> =
            if (skipDuplicates) items.filter { !it.isDuplicate } else items

        fun duplicateCount(): Int = items.count { it.isDuplicate }

        fun pendingUniqueVideoSliceCount(skipDuplicates: Boolean): Int =
            BulkAnkiExportLogic.orderVideoSlicesByEpisode(
                activeItems(skipDuplicates).flatMap { item -> item.pendingVideoSlices.map { it.second } },
            ).size
    }

    enum class ProgressPhase {
        SLICING_MEDIA,
        CREATING_CARDS,
    }

    data class ProgressUpdate(
        val phase: ProgressPhase,
        val current: Int,
        val total: Int,
        val label: String,
        val createdSoFar: Int,
        val skippedSoFar: Int,
    )

    fun buildPreflightPlan(
        context: Context,
        miningRepository: MiningRepository,
        ankiRepository: AnkiRepository,
        deckId: Long,
        deckName: String,
        modelId: Long,
        modelName: String,
        items: List<CanonicalItemKey>,
    ): PreflightPlan {
        val appCtx = context.applicationContext
        val fieldNames = runCatching { ankiRepository.fieldNames(modelId) }.getOrDefault(emptyList())
        val savedTemplate = miningRepository.loadCardTemplate(deckId, modelId)
        val mapping = BulkAnkiExportLogic.resolveFieldMappings(fieldNames, savedTemplate)

        val liveDuplicateExpressions = ankiRepository.findDuplicateKeys(
            modelId = modelId,
            keys = items.map { it.expression }.distinct(),
        )
        val heisigRepo = HeisigRadicalRepository(
            idsRepository = IdsRepository(appCtx),
            dictionaryRepository = DictionaryRepository(appCtx),
            ankiRepository = ankiRepository,
        )
        val mappedPhotoSlots = mapping.mappedPhotoSlots
        val mappedAudioSlots = mapping.mappedAudioSlots
        val needsKanjiDecomp = mapping.fieldLabelsByOrd.any { it == ExportField.KANJI_DECOMPOSITION.label }

        val planned = mutableListOf<PlannedItem>()
        for (key in items) {
            val detail = miningRepository.getItemDetail(key.languageTag, key.itemType, key.expression)
                ?: continue
            val isDuplicate = detail.expression in liveDuplicateExpressions ||
                (detail.ankiNoteId != null && detail.deckId == deckId)

            val kanjiJson = if (needsKanjiDecomp && detail.kanji.isNotBlank()) {
                runCatching {
                    KanjiDecompositionSerializer.toJson(heisigRepo.buildWordDecompositionTrees(detail.kanji))
                }.getOrDefault("")
            } else ""

            val slotsWithCtx = buildSentenceSlots(appCtx, miningRepository, detail)
            val primary = slotsWithCtx.getOrNull(0)
            val extras = slotsWithCtx.drop(1).take(2).map { it.slot }
            val draft = if (primary != null) {
                CardDraft.of(
                    detail = detail,
                    sentence = primary.slot.sentence,
                    sentenceWords = primary.sentenceWords,
                    screenshotFilePath = primary.slot.screenshotFilePath,
                    audioFilePath = primary.slot.audioFilePath,
                    mediaId = primary.slot.mediaId,
                    canFetchVideoSlice = primary.slot.canFetchVideoSlice,
                    explicitPhotoUri = primary.slot.photoUri,
                    kanjiDecompositionJson = kanjiJson,
                    extraSentences = extras,
                )
            } else {
                CardDraft.of(
                    detail = detail,
                    sentence = "",
                    sentenceWords = emptyList(),
                    kanjiDecompositionJson = kanjiJson,
                )
            }

            val pendingSlices = mutableListOf<Pair<Int, BulkAnkiExportLogic.VideoSliceWorkItem>>()
            slotsWithCtx.take(3).forEachIndexed { slotIdx, built ->
                val needPhoto = slotIdx in mappedPhotoSlots
                val needAudio = slotIdx in mappedAudioSlots
                if (built.docId != null &&
                    BulkAnkiExportLogic.slotNeedsVideoFetch(built.slot, needPhoto, needAudio)
                ) {
                    pendingSlices += slotIdx to BulkAnkiExportLogic.VideoSliceWorkItem(
                        docId = built.docId,
                        key = BulkAnkiExportLogic.VideoSliceKey(built.slot.mediaId, built.slot.sentence),
                    )
                }
            }

            planned += PlannedItem(
                key = key,
                draft = draft,
                isDuplicate = isDuplicate,
                pendingVideoSlices = pendingSlices,
            )
        }

        return PreflightPlan(
            deckId = deckId,
            deckName = deckName,
            modelId = modelId,
            modelName = modelName,
            fieldNames = fieldNames,
            mapping = mapping,
            items = planned,
        )
    }

    fun execute(
        context: Context,
        miningRepository: MiningRepository,
        ankiRepository: AnkiRepository,
        plan: PreflightPlan,
        skipDuplicates: Boolean,
        cancelFlag: AtomicBoolean,
        onProgress: (ProgressUpdate) -> Unit,
    ): BulkAnkiExportLogic.BatchSummary {
        val appCtx = context.applicationContext
        val outcomes = mutableListOf<BulkAnkiExportLogic.ItemOutcome>()
        var createdCount = 0
        var skippedCount = 0

        val activeItems = mutableListOf<PlannedItem>()
        for (item in plan.items) {
            if (skipDuplicates && item.isDuplicate) {
                outcomes += BulkAnkiExportLogic.ItemOutcome(
                    key = item.key,
                    kind = BulkAnkiExportLogic.ItemOutcomeKind.SKIPPED_DUPLICATE,
                )
                skippedCount++
            } else {
                activeItems += item
            }
        }

        // Phase 1: episode-grouped video slice prefetch.
        val sliceWork = BulkAnkiExportLogic.orderVideoSlicesByEpisode(
            activeItems.flatMap { item -> item.pendingVideoSlices.map { it.second } },
        )
        val fetchedSlices = HashMap<BulkAnkiExportLogic.VideoSliceKey, Pair<File, File>>()
        val failedSlices = HashSet<BulkAnkiExportLogic.VideoSliceKey>()
        val prefs = StremioPrefs(appCtx)

        sliceWork.forEachIndexed { idx, work ->
            if (cancelFlag.get()) {
                return BulkAnkiExportLogic.BatchSummary(outcomes = outcomes, cancelled = true)
            }
            onProgress(
                ProgressUpdate(
                    phase = ProgressPhase.SLICING_MEDIA,
                    current = idx + 1,
                    total = sliceWork.size,
                    label = work.key.sentence.take(28),
                    createdSoFar = createdCount,
                    skippedSoFar = skippedCount,
                ),
            )
            val cueCtx = miningRepository.findVideoCueContext(work.key.mediaId, work.key.sentence, -1L)
            val res = if (cueCtx != null) {
                val settings = miningRepository.stremioSettingsFor(cueCtx.videoId, cueCtx.baseId)
                runCatching {
                    VideoSliceService.sliceOrLoad(
                        context = appCtx,
                        repo = miningRepository,
                        prefs = prefs,
                        ctx = cueCtx,
                        settings = settings,
                    )
                }.getOrNull()
            } else null

            if (res != null &&
                res.imageFile.isFile && res.imageFile.length() > 0L &&
                res.audioFile.isFile && res.audioFile.length() > 0L
            ) {
                fetchedSlices[work.key] = res.imageFile to res.audioFile
            } else {
                failedSlices += work.key
            }
        }

        // Phase 2: per-word media staging/import + Anki note creation.
        val mappedPhotoSlots = plan.mapping.mappedPhotoSlots
        val mappedAudioSlots = plan.mapping.mappedAudioSlots
        val allNeededSlots = (mappedPhotoSlots + mappedAudioSlots).sorted()

        activeItems.forEachIndexed { idx, item ->
            if (cancelFlag.get()) {
                return BulkAnkiExportLogic.BatchSummary(outcomes = outcomes, cancelled = true)
            }
            onProgress(
                ProgressUpdate(
                    phase = ProgressPhase.CREATING_CARDS,
                    current = idx + 1,
                    total = activeItems.size,
                    label = item.key.expression,
                    createdSoFar = createdCount,
                    skippedSoFar = skippedCount,
                ),
            )

            // Skip if any required video slice failed in Phase 1.
            val hasFailedSlice = item.pendingVideoSlices.any { (_, work) -> work.key in failedSlices }
            if (hasFailedSlice) {
                outcomes += BulkAnkiExportLogic.ItemOutcome(
                    key = item.key,
                    kind = BulkAnkiExportLogic.ItemOutcomeKind.SKIPPED_MEDIA_FAILED,
                    detail = appCtx.getString(R.string.bulk_anki_reason_media_failed),
                )
                skippedCount++
                return@forEachIndexed
            }

            val importedImagesBySlot = HashMap<Int, String>()
            val importedAudioBySlot = HashMap<Int, String>()
            var mediaFailureReason: String? = null

            for (slotIdx in allNeededSlots) {
                val slot = item.draft.slot(slotIdx) ?: continue
                val needPhoto = slotIdx in mappedPhotoSlots
                val needAudio = slotIdx in mappedAudioSlots
                val sliceKey = if (slot.mediaId >= 0L) {
                    BulkAnkiExportLogic.VideoSliceKey(slot.mediaId, slot.sentence)
                } else null
                val fetched = sliceKey?.let { fetchedSlices[it] }

                val screenshotFile = slot.screenshotFilePath?.let { File(it) }
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?: fetched?.first
                val audioFile = slot.audioFilePath?.let { File(it) }
                    ?.takeIf { it.isFile && it.length() > 0L }
                    ?: fetched?.second

                if (needPhoto && slot.hasScreenshotSource) {
                    val baseName = AnkiMediaExporter.preferredBaseName(
                        "ankibiki_img${slotIdx + 1}", item.draft.expression, slot.sentence,
                    )
                    val fileToImport = screenshotFile
                        ?: slot.photoUri?.let { AnkiMediaExporter.stagePhotoAsWebp(appCtx, it, baseName) }
                    val importedTag = fileToImport?.let {
                        AnkiMediaExporter.importFileToAnki(
                            context = appCtx,
                            ankiRepository = ankiRepository,
                            file = it,
                            preferredName = baseName,
                            mediaKind = AnkiMediaExporter.MEDIA_KIND_IMAGE,
                        )
                    }
                    if (importedTag.isNullOrBlank()) {
                        mediaFailureReason = appCtx.getString(R.string.bulk_anki_reason_media_import_failed)
                        break
                    }
                    importedImagesBySlot[slotIdx] = importedTag
                }

                if (needAudio && slot.hasAudioSource) {
                    val baseName = AnkiMediaExporter.preferredBaseName(
                        "ankibiki_aud${slotIdx + 1}", item.draft.expression, slot.sentence,
                    )
                    val importedTag = audioFile?.let {
                        AnkiMediaExporter.importFileToAnki(
                            context = appCtx,
                            ankiRepository = ankiRepository,
                            file = it,
                            preferredName = baseName,
                            mediaKind = AnkiMediaExporter.MEDIA_KIND_AUDIO,
                        )
                    }
                    if (importedTag.isNullOrBlank()) {
                        mediaFailureReason = appCtx.getString(R.string.bulk_anki_reason_media_import_failed)
                        break
                    }
                    importedAudioBySlot[slotIdx] = importedTag
                }
            }

            if (mediaFailureReason != null) {
                outcomes += BulkAnkiExportLogic.ItemOutcome(
                    key = item.key,
                    kind = BulkAnkiExportLogic.ItemOutcomeKind.SKIPPED_MEDIA_FAILED,
                    detail = mediaFailureReason,
                )
                skippedCount++
                return@forEachIndexed
            }

            val resolvedText = DraftAdapter.resolve(item.draft)
            val fields = BulkAnkiExportLogic.composeFinalFields(
                mapping = plan.mapping,
                resolvedText = resolvedText,
                importedImagesBySlot = importedImagesBySlot,
                importedAudioBySlot = importedAudioBySlot,
            )

            val noteResult = runCatching {
                val noteId = ankiRepository.createNote(plan.modelId, plan.deckId, fields, setOf("ankibiki"))
                    ?: error("AnkiDroid did not create the note")
                val readback = ankiRepository.readNoteFields(noteId)
                require(readback != null) { "readback failed" }
                miningRepository.updateExtractedItemAnkiMatch(
                    item.key.languageTag,
                    item.key.itemType,
                    item.key.expression,
                    AnkiCardMatch(AnkiDroidAccountGateway.DEFAULT_ACCOUNT_ID, plan.deckId, plan.deckName, noteId),
                )
                noteId
            }

            noteResult.fold(
                onSuccess = { noteId ->
                    createdCount++
                    outcomes += BulkAnkiExportLogic.ItemOutcome(
                        key = item.key,
                        kind = BulkAnkiExportLogic.ItemOutcomeKind.CREATED,
                        noteId = noteId,
                    )
                },
                onFailure = { e ->
                    outcomes += BulkAnkiExportLogic.ItemOutcome(
                        key = item.key,
                        kind = BulkAnkiExportLogic.ItemOutcomeKind.FAILED,
                        detail = e.message ?: "unknown error",
                    )
                },
            )
        }

        AnkiMediaExporter.pruneStagingDir(appCtx)
        return BulkAnkiExportLogic.BatchSummary(outcomes = outcomes, cancelled = false)
    }

    private data class BuiltSlot(
        val slot: SentenceMediaSlot,
        val sentenceWords: List<String>,
        val docId: Long?,
    )

    private fun buildSentenceSlots(
        appCtx: Context,
        miningRepository: MiningRepository,
        detail: ExtractedItemDetail,
    ): List<BuiltSlot> {
        val uniqueMatches = LinkedHashMap<String, MatchedSentence>()
        for (m in detail.matchedSentences) {
            if (m.sentence.isNotBlank() && m.sentence !in uniqueMatches) {
                uniqueMatches[m.sentence] = m
            }
        }
        if (uniqueMatches.isEmpty()) {
            for (s in detail.sentences) {
                if (s.isNotBlank() && s !in uniqueMatches) {
                    uniqueMatches[s] = MatchedSentence(occurrenceId = -1L, photoId = -1L, sentence = s)
                }
            }
        }
        return uniqueMatches.values.take(3).map { m ->
            val words = when {
                m.mediaKind == "photo" && m.photoId >= 0L ->
                    miningRepository.getSentenceCandidates(m.photoId, m.sentence)
                        .filter { it.itemType == ItemType.WORD }.map { it.expression }.distinct()
                m.mediaId >= 0L ->
                    miningRepository.getSentenceCandidatesForMedia(m.mediaId, m.sentence)
                        .filter { it.itemType == ItemType.WORD }.map { it.expression }.distinct()
                else -> emptyList()
            }
            if (m.mediaKind == "photo") {
                val photoUri = detail.photos.firstOrNull { it.mediaStoreId == m.photoId }?.contentUri
                    ?: detail.photos.firstOrNull()?.contentUri
                BuiltSlot(
                    slot = SentenceMediaSlot(sentence = m.sentence, photoUri = photoUri),
                    sentenceWords = words,
                    docId = null,
                )
            } else {
                val savedClip = if (m.mediaId >= 0L) {
                    miningRepository.getSavedVideoClip(m.mediaId, m.sentence)
                        ?.takeIf { it.hasValidFiles(appCtx) }
                } else null
                val cueCtx = if (m.mediaId >= 0L) {
                    miningRepository.findVideoCueContext(m.mediaId, m.sentence, -1L)
                } else null
                val cachedPair = if (savedClip != null) {
                    savedClip.imageFile(appCtx) to savedClip.audioFile(appCtx)
                } else if (cueCtx != null) {
                    val settings = miningRepository.stremioSettingsFor(cueCtx.videoId, cueCtx.baseId)
                    VideoSliceService.getCachedSlice(appCtx, cueCtx.docId, cueCtx.cue, settings)
                } else null
                BuiltSlot(
                    slot = SentenceMediaSlot(
                        sentence = m.sentence,
                        screenshotFilePath = cachedPair?.first?.absolutePath,
                        audioFilePath = cachedPair?.second?.absolutePath,
                        mediaId = m.mediaId,
                        canFetchVideoSlice = cueCtx != null,
                    ),
                    sentenceWords = words,
                    docId = cueCtx?.docId,
                )
            }
        }
    }
}
