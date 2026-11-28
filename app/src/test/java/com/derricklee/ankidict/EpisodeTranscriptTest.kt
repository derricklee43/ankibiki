package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Test

class EpisodeTranscriptTest {

    @Test
    fun formatTimestamp_handlesSubMinuteMinutesHoursAndNegative() {
        assertEquals("00:00", EpisodeTranscript.formatTimestamp(-500L))
        assertEquals("00:00", EpisodeTranscript.formatTimestamp(0L))
        assertEquals("00:09", EpisodeTranscript.formatTimestamp(9_999L))
        assertEquals("02:14", EpisodeTranscript.formatTimestamp(134_500L))
        assertEquals("59:59", EpisodeTranscript.formatTimestamp(3_599_000L))
        assertEquals("1:00:00", EpisodeTranscript.formatTimestamp(3_600_000L))
        assertEquals("1:05:09", EpisodeTranscript.formatTimestamp(3_909_200L))
    }

    @Test
    fun filterLines_combinesChipFilterAndSearchPreservingChronologicalOrder() {
        val lines = listOf(
            EpisodeTranscriptLine(1L, 1_000L, 2_000L, "はい", unseenWordCount = 0, liveWordCount = 0, hasSavedClip = false, hasCachedClip = false),
            EpisodeTranscriptLine(2L, 5_000L, 7_000L, "海賊王に俺はなる", unseenWordCount = 2, liveWordCount = 3, hasSavedClip = false, hasCachedClip = true),
            EpisodeTranscriptLine(3L, 10_000L, 12_000L, "海賊の冒険だ", unseenWordCount = 0, liveWordCount = 2, hasSavedClip = true, hasCachedClip = false),
            EpisodeTranscriptLine(4L, 15_000L, 17_000L, "仲間と走る", unseenWordCount = 1, liveWordCount = 1, hasSavedClip = true, hasCachedClip = true),
        )

        assertEquals(
            listOf(1L, 2L, 3L, 4L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.ALL, "").map { it.cueId },
        )
        assertEquals(
            listOf(2L, 4L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.HAS_UNSEEN, "").map { it.cueId },
        )
        assertEquals(
            listOf(2L, 3L, 4L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.MINED, "").map { it.cueId },
        )
        assertEquals(
            listOf(2L, 4L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.CACHED_CLIPS, "").map { it.cueId },
        )
        assertEquals(
            listOf(3L, 4L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.SAVED_CLIPS, "").map { it.cueId },
        )
        assertEquals(
            listOf(2L, 3L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.ALL, "海賊").map { it.cueId },
        )
        assertEquals(
            listOf(2L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.HAS_UNSEEN, "海賊").map { it.cueId },
        )
        assertEquals(
            listOf(2L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.CACHED_CLIPS, "海賊").map { it.cueId },
        )
        assertEquals(
            listOf(3L),
            EpisodeTranscript.filterLines(lines, EpisodeTranscriptFilter.SAVED_CLIPS, "海賊").map { it.cueId },
        )
    }

    @Test
    fun formatEpisodeTitle_handlesSeasonEpisodeAndFallback() {
        assertEquals(
            "S1E4 · 決戦の夜",
            EpisodeTranscript.formatEpisodeTitle(1, 4, "決戦の夜", "tt1:1:4"),
        )
        assertEquals(
            "S2E1",
            EpisodeTranscript.formatEpisodeTitle(2, 1, "  ", "tt1:2:1"),
        )
        assertEquals(
            "劇場版",
            EpisodeTranscript.formatEpisodeTitle(null, null, "劇場版", "tt99"),
        )
        assertEquals(
            "tt99",
            EpisodeTranscript.formatEpisodeTitle(null, null, "", "tt99"),
        )
    }

    @Test
    fun resolveAnchorIndex_prefersExactCueIdThenFallsBackToFirstSentenceMatch() {
        val lines = listOf(
            EpisodeTranscriptLine(10L, 1_000L, 2_000L, "何？"),
            EpisodeTranscriptLine(20L, 5_000L, 6_000L, "行こう"),
            EpisodeTranscriptLine(30L, 10_000L, 11_000L, "何？"),
        )
        assertEquals(2, EpisodeTranscript.resolveAnchorIndex(lines, cueId = 30L, sentence = "何？"))
        assertEquals(0, EpisodeTranscript.resolveAnchorIndex(lines, cueId = -1L, sentence = "何？"))
        assertEquals(0, EpisodeTranscript.resolveAnchorIndex(lines, cueId = 999L, sentence = "何？"))
        assertEquals(-1, EpisodeTranscript.resolveAnchorIndex(lines, cueId = -1L, sentence = "存在しない"))
    }

    @Test
    fun sliceContextWindow_clampsBoundsExpandsAndTracksDuplicateMatches() {
        val lines = (0 until 12).map { i ->
            val text = if (i == 2 || i == 9) "同じ台詞" else "行$i"
            EpisodeTranscriptLine(cueId = (i + 1).toLong(), startMs = i * 1_000L, endMs = (i + 1) * 1_000L, text = text)
        }

        // Anchor near start (index 2, ±5) clamps start to 0 and hasMoreBefore=false, hasMoreAfter=true
        val nearStart = EpisodeTranscript.sliceContextWindow(lines, anchorIndex = 2, beforeCount = 5, afterCount = 5)!!
        assertEquals(0, nearStart.windowStartIndex)
        assertEquals(2, nearStart.anchorIndexInWindow)
        assertEquals(8, nearStart.lines.size) // indices 0..7
        assertEquals(false, nearStart.hasMoreBefore)
        assertEquals(true, nearStart.hasMoreAfter)
        assertEquals(listOf(2, 9), nearStart.matchingCueIndices)
        assertEquals(0, nearStart.activeMatchOrdinal)

        // Anchor at second duplicate (index 9, ±2) -> indices 7..11
        val secondDup = EpisodeTranscript.sliceContextWindow(lines, anchorIndex = 9, beforeCount = 2, afterCount = 2)!!
        assertEquals(7, secondDup.windowStartIndex)
        assertEquals(2, secondDup.anchorIndexInWindow)
        assertEquals(5, secondDup.lines.size)
        assertEquals(true, secondDup.hasMoreBefore)
        assertEquals(false, secondDup.hasMoreAfter)
        assertEquals(listOf(2, 9), secondDup.matchingCueIndices)
        assertEquals(1, secondDup.activeMatchOrdinal)

        // Expanding before reaches index 0
        val expanded = EpisodeTranscript.sliceContextWindow(lines, anchorIndex = 9, beforeCount = 10, afterCount = 2)!!
        assertEquals(0, expanded.windowStartIndex)
        assertEquals(false, expanded.hasMoreBefore)
        assertEquals(12, expanded.lines.size)

        // Out-of-bounds returns null
        assertEquals(null, EpisodeTranscript.sliceContextWindow(lines, anchorIndex = -1, beforeCount = 5, afterCount = 5))
    }

    @Test
    fun resolveCueAudioPath_prefersSavedClipThenDiskCacheAndIgnoresEmptyFiles() {
        val dir = java.nio.file.Files.createTempDirectory("ep_audio_test").toFile()
        try {
            val savedFile = java.io.File(dir, "saved.m4a").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val emptyFile = java.io.File(dir, "empty.m4a").apply { createNewFile() }
            val cacheName = "${SliceDiskCache.cachePrefix(7L, 1000L, 3000L, audioTrack = 1, offsetMs = -250)}.m4a"
            val cachedFile = java.io.File(dir, cacheName).apply { writeBytes(byteArrayOf(4, 5, 6)) }
            val cacheMap = mapOf(cacheName to cachedFile)

            // Saved beats cache
            assertEquals(
                savedFile.absolutePath,
                EpisodeTranscript.resolveCueAudioPath(7L, 1000L, 3000L, savedFile, cacheMap, 1, -250),
            )
            // Empty saved file falls back to cache
            assertEquals(
                cachedFile.absolutePath,
                EpisodeTranscript.resolveCueAudioPath(7L, 1000L, 3000L, emptyFile, cacheMap, 1, -250),
            )
            // Null saved file uses cache
            assertEquals(
                cachedFile.absolutePath,
                EpisodeTranscript.resolveCueAudioPath(7L, 1000L, 3000L, null, cacheMap, 1, -250),
            )
            // Different offset/track misses cache -> null
            assertEquals(
                null,
                EpisodeTranscript.resolveCueAudioPath(7L, 1000L, 3000L, null, cacheMap, 1, 0),
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
