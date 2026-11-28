package com.derricklee.ankidict

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Undo memento codec (cross-view undo, user go 2026-11-15). Pure-JVM round-trip tests over
 * the values that actually live in sentences and OCR JSON: tabs, newlines, CJK, control
 * characters, the backslash itself, and NULL-sentinel columns. The payload IS the restore
 * contract — a codec that loses a byte loses data on undo, so everything here is byte-exact.
 */
class UndoCodecTest {

    @Test
    fun escape_roundTripsHostileCharacters() {
        val hostile = "a\tb\nc\\ré\r\u0000\u001F\u001E\u007Fend—文\t\n"
        assertEquals(hostile, UndoCodec.unescape(UndoCodec.escape(hostile)))
    }

    @Test
    fun escape_outputContainsNoRawLineOrUnitSeparators() {
        val escaped = UndoCodec.escape("x\u0000y\nz\u001Fw")
        assertTrue(escaped.none { it == '\n' || it == '\u001F' || it.code < 0x20 })
    }

    @Test
    fun memento_roundTripsFullShape() {
        val m = UndoMemento(
            action = UndoAction.SENTENCE_TEXT_EDIT,
            label = "文を編集しました",
            header = listOf("42", "行1\tx\n行2"),
            photo = UndoPhotoRow(
                mediaStoreId = 42L,
                extractedText = "行1\tx\n行2",
                languageTag = "JAPANESE",
                status = "KEEP",
                modifiedByUserFlag = true,
                isGold = true,
                flagColor = null,
                ocrBlocksJson = "{\"blocks\":[{\"text\":\"\u0001ctrl\"}]}",
            ),
            occurrences = listOf(
                UndoOccRow(7L, "JAPANESE", "WORD", "手\t\n", 42L, "行1", 100L, "SEEN", true, false),
                UndoOccRow(8L, "JAPANESE", "GRAMMAR", "文法〜", 42L, "行1\t2", 101L, "UNSEEN", false, true),
            ),
        )
        val decoded = UndoMemento.decode(m.action, m.label, m.encode())
        assertEquals(m, decoded)
    }

    @Test
    fun decode_rejectsUnknownFormat() {
        assertNull(UndoCodec.decode(UndoAction.TOGGLE_GOLD, "x", "v2\nh\u001F1"))
        assertNull(UndoCodec.decode(UndoAction.TOGGLE_GOLD, "x", "garbage"))
        // a truncated row line must not half-decode
        assertNull(UndoCodec.decode(UndoAction.TOGGLE_GOLD, "x", "v1\nr\u001F1\u001F2"))
    }

    @Test
    fun encode_emptyMemento_roundTrips() {
        val m = UndoMemento(UndoAction.REORDER_SENTENCES, "並び", listOf("JAPANESE", "WORD", "海賊", ""))
        val d = UndoMemento.decode(m.action, m.label, m.encode())
        assertEquals(m, d)
        assertEquals(null, d?.photo)
        assertEquals(emptyList<UndoOccRow>(), d?.occurrences)
    }

    @Test
    fun occRow_withMediaId_roundTrips_andLegacy11FieldLineDecodesWithNullMediaId() {
        val m = UndoMemento(
            action = UndoAction.USER_WORD_REPARSE,
            label = "「竈門炭治郎」の文を再解析しました（2文）",
            header = listOf("JAPANESE", "竈門炭治郎", "101,102", "5,9"),
            occurrences = listOf(
                UndoOccRow(10L, "JAPANESE", "WORD", "竈門", 42L, "竈門炭治郎だ", 100L, "UNSEEN", false, false, mediaId = 5L),
                UndoOccRow(11L, "JAPANESE", "WORD", "炭", 0L, "竈門炭治郎！", 200L, "SEEN", false, false, mediaId = 9L),
            ),
        )
        val decoded = UndoMemento.decode(m.action, m.label, m.encode())
        assertEquals(m, decoded)

        // Legacy 11-field row payload (before mediaId was added) must decode cleanly with mediaId = null.
        val legacyPayload = "v1\nr\u001F7\u001FJAPANESE\u001FWORD\u001F手\u001F42\u001F文\u001F100\u001FSEEN\u001F1\u001F0"
        val legacyDecoded = UndoMemento.decode(UndoAction.SENTENCE_WORDS_EDIT, "x", legacyPayload)!!
        assertEquals(1, legacyDecoded.occurrences.size)
        assertNull(legacyDecoded.occurrences.single().mediaId)
        assertEquals(7L, legacyDecoded.occurrences.single().id)
    }

    @Test
    fun batchActions_roundTripWithHostileExpressions() {
        val stateBatch = UndoMemento(
            action = UndoAction.BATCH_OCCURRENCE_STATE,
            label = "2件を既読にしました",
            header = listOf("SEEN"),
            occurrences = listOf(
                UndoOccRow(1L, "JAPANESE", "WORD", "海賊", 10L, "海賊王\tに\nなる", 100L, "UNSEEN", false, false, mediaId = 3L),
                UndoOccRow(2L, "JAPANESE", "WORD", "冒険", 11L, "冒険だ。", 200L, "UNSEEN", false, true, mediaId = 4L),
            ),
        )
        assertEquals(stateBatch, UndoMemento.decode(stateBatch.action, stateBatch.label, stateBatch.encode()))

        val visBatch = UndoMemento(
            action = UndoAction.BATCH_SET_ITEM_VISIBILITY,
            label = "2件を非表示にしました",
            header = listOf(
                "HIDDEN",
                "JAPANESE", "WORD", "海賊\t,\n改", "ACTIVE", "0",
                "JAPANESE", "WORD", "仲間", "ARCHIVED", "1",
            ),
            occurrences = listOf(
                UndoOccRow(5L, "JAPANESE", "WORD", "海賊\t,\n改", 10L, "文", 100L, "UNSEEN", false, false),
            ),
        )
        assertEquals(visBatch, UndoMemento.decode(visBatch.action, visBatch.label, visBatch.encode()))

        val folderBatch = UndoMemento(
            action = UndoAction.BATCH_MOVE_TO_FOLDER,
            label = "2件を「動詞」に移動しました",
            header = listOf(
                "7",
                "JAPANESE", "WORD", "走る", "",
                "JAPANESE", "WORD", "飛ぶ", "3",
            ),
            occurrences = listOf(
                UndoOccRow(9L, "JAPANESE", "WORD", "走る", 10L, "走る。", 100L, "UNSEEN", false, false),
            ),
        )
        assertEquals(folderBatch, UndoMemento.decode(folderBatch.action, folderBatch.label, folderBatch.encode()))
    }
}
