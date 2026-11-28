package com.derricklee.ankidict

import java.io.File
import java.util.Locale

/** Filter chips on [StremioEpisodeTranscriptActivity] (docs/episode-transcript-view-design.md, D2a). */
enum class EpisodeTranscriptFilter {
    ALL,
    HAS_UNSEEN,
    MINED,
    CACHED_CLIPS,
    SAVED_CLIPS,
}

/** One chronological subtitle line of a mined episode. */
data class EpisodeTranscriptLine(
    val cueId: Long,
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val unseenWordCount: Int = 0,
    val liveWordCount: Int = 0,
    val deletedWordCount: Int = 0,
    val hasSavedClip: Boolean = false,
    val hasCachedClip: Boolean = false,
    /** Absolute path to a ready local `.m4a` clip (saved permanently or cached on disk), if present. */
    val audioFilePath: String? = null,
)

/** Loaded chronological transcript + media identity for one mined episode. */
data class EpisodeTranscriptBundle(
    val docId: Long,
    val mediaId: Long,
    val languageTag: LanguageTag,
    val lines: List<EpisodeTranscriptLine>,
)

/** Windowed slice of lines around an anchor cue (Phase 2, D4a). */
data class ContextWindowSlice(
    val lines: List<EpisodeTranscriptLine>,
    val windowStartIndex: Int,
    val anchorIndexInEpisode: Int,
    val anchorIndexInWindow: Int,
    val hasMoreBefore: Boolean,
    val hasMoreAfter: Boolean,
    val matchingCueIndices: List<Int>,
    val activeMatchOrdinal: Int,
)

/** Pure helpers for episode transcript formatting & filtering (JVM-testable). */
object EpisodeTranscript {

    /** Formats a cue start timestamp as `MM:SS` (or `H:MM:SS` when >= 1 hour). */
    fun formatTimestamp(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    /** Applies the active filter chip AND in-memory substring search while preserving chronological order. */
    fun filterLines(
        lines: List<EpisodeTranscriptLine>,
        filter: EpisodeTranscriptFilter,
        query: String,
    ): List<EpisodeTranscriptLine> {
        val needle = query.trim()
        return lines.filter { line ->
            val passesChip = when (filter) {
                EpisodeTranscriptFilter.ALL -> true
                EpisodeTranscriptFilter.HAS_UNSEEN -> line.unseenWordCount > 0
                EpisodeTranscriptFilter.MINED -> line.liveWordCount > 0
                EpisodeTranscriptFilter.CACHED_CLIPS -> line.hasCachedClip
                EpisodeTranscriptFilter.SAVED_CLIPS -> line.hasSavedClip
            }
            passesChip && (needle.isEmpty() || line.text.contains(needle, ignoreCase = true))
        }
    }

    /** Formats the primary header line for an episode transcript screen. */
    fun formatEpisodeTitle(
        season: Int?,
        episode: Int?,
        episodeTitle: String,
        fallbackVideoId: String,
    ): String {
        val se = buildString {
            season?.let { append("S").append(it) }
            episode?.let { append("E").append(it) }
        }
        val trimmedTitle = episodeTitle.trim()
        return when {
            se.isNotEmpty() && trimmedTitle.isNotEmpty() -> "$se · $trimmedTitle"
            se.isNotEmpty() -> se
            trimmedTitle.isNotEmpty() -> trimmedTitle
            else -> fallbackVideoId
        }
    }

    /** Finds all episode indices matching [sentence] exactly (for duplicate-line disambiguation). */
    fun matchingIndicesForSentence(
        lines: List<EpisodeTranscriptLine>,
        sentence: String,
    ): List<Int> {
        if (sentence.isEmpty()) return emptyList()
        return lines.indices.filter { lines[it].text == sentence }
    }

    /** Resolves the anchor cue index in [lines]: exact [cueId] first, then first matching [sentence]. */
    fun resolveAnchorIndex(
        lines: List<EpisodeTranscriptLine>,
        cueId: Long,
        sentence: String,
    ): Int {
        if (cueId > 0L) {
            val byId = lines.indexOfFirst { it.cueId == cueId }
            if (byId >= 0) return byId
        }
        return if (sentence.isNotEmpty()) lines.indexOfFirst { it.text == sentence } else -1
    }

    /**
     * Slices `[anchorIndex - beforeCount .. anchorIndex + afterCount]` clamped to [lines] bounds,
     * along with expand flags and duplicate-match metadata for [SentenceContextActivity].
     */
    fun sliceContextWindow(
        lines: List<EpisodeTranscriptLine>,
        anchorIndex: Int,
        beforeCount: Int,
        afterCount: Int,
        sentence: String = "",
    ): ContextWindowSlice? {
        if (lines.isEmpty() || anchorIndex !in lines.indices) return null
        val safeBefore = beforeCount.coerceAtLeast(0)
        val safeAfter = afterCount.coerceAtLeast(0)
        val start = (anchorIndex - safeBefore).coerceAtLeast(0)
        val endExclusive = (anchorIndex + safeAfter + 1).coerceAtMost(lines.size)
        val targetSentence = sentence.ifEmpty { lines[anchorIndex].text }
        val matches = matchingIndicesForSentence(lines, targetSentence)
        val ordinal = matches.indexOf(anchorIndex).coerceAtLeast(0)
        return ContextWindowSlice(
            lines = lines.subList(start, endExclusive),
            windowStartIndex = start,
            anchorIndexInEpisode = anchorIndex,
            anchorIndexInWindow = anchorIndex - start,
            hasMoreBefore = start > 0,
            hasMoreAfter = endExclusive < lines.size,
            matchingCueIndices = matches,
            activeMatchOrdinal = ordinal,
        )
    }

    /** Returns the cached audio file for this cue if present and non-empty in [cachedAudioByName]. */
    fun findCachedCueAudio(
        docId: Long,
        startMs: Long,
        endMs: Long,
        cachedAudioByName: Map<String, File>,
        audioTrack: Int?,
        offsetMs: Int,
    ): File? {
        val expectedName = "${SliceDiskCache.cachePrefix(docId, startMs, endMs, audioTrack, offsetMs)}.m4a"
        val cached = cachedAudioByName[expectedName]
        return if (cached != null && cached.isFile && cached.length() > 0L) cached else null
    }

    /**
     * Resolves a ready local audio file path for a cue without hitting the network:
     * permanently saved clip wins over disk-cached slice (matching SentenceDetailActivity).
     */
    fun resolveCueAudioPath(
        docId: Long,
        startMs: Long,
        endMs: Long,
        savedAudioFile: File?,
        cachedAudioByName: Map<String, File>,
        audioTrack: Int?,
        offsetMs: Int,
    ): String? {
        if (savedAudioFile != null && savedAudioFile.isFile && savedAudioFile.length() > 0L) {
            return savedAudioFile.absolutePath
        }
        return findCachedCueAudio(docId, startMs, endMs, cachedAudioByName, audioTrack, offsetMs)?.absolutePath
    }
}
