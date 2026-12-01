package com.derricklee.ankidict

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WordRevealSessionStateTest {

    @Before
    fun setUp() {
        WordRevealSessionState.clearForTests()
    }

    @After
    fun tearDown() {
        WordRevealSessionState.clearForTests()
    }

    @Test
    fun revealStatesPersistAcrossViewsForSameWordAndStayIsolatedAcrossWords() {
        val wordA = WordRevealSessionState.Key(LanguageTag.JAPANESE, ItemType.WORD, "食べる")
        val wordB = WordRevealSessionState.Key(LanguageTag.JAPANESE, ItemType.WORD, "飲む")
        val grammarA = WordRevealSessionState.Key(LanguageTag.JAPANESE, ItemType.GRAMMAR, "食べる")

        assertFalse(WordRevealSessionState.isKanaRevealed(wordA))
        assertFalse(WordRevealSessionState.isMeaningRevealed(wordA))

        WordRevealSessionState.revealKana(wordA)
        assertTrue(WordRevealSessionState.isKanaRevealed(wordA))
        assertFalse(WordRevealSessionState.isMeaningRevealed(wordA))
        assertFalse(WordRevealSessionState.isKanaRevealed(wordB))
        assertFalse(WordRevealSessionState.isKanaRevealed(grammarA))

        WordRevealSessionState.revealMeaning(wordA)
        assertTrue(WordRevealSessionState.isKanaRevealed(wordA))
        assertTrue(WordRevealSessionState.isMeaningRevealed(wordA))
        assertFalse(WordRevealSessionState.isMeaningRevealed(wordB))
    }

    @Test
    fun dockPreviewCachesLastLoadedValuesPerWord() {
        val wordA = WordRevealSessionState.Key(LanguageTag.JAPANESE, ItemType.WORD, "食べる")
        val wordB = WordRevealSessionState.Key(LanguageTag.JAPANESE, ItemType.WORD, "飲む")

        assertNull(WordRevealSessionState.getPreview(wordA))
        WordRevealSessionState.rememberPreview(wordA, "たべる", "to eat", hasCorpusActions = true)

        val preview = WordRevealSessionState.getPreview(wordA)
        assertEquals("たべる", preview?.kana)
        assertEquals("to eat", preview?.meaning)
        assertEquals(true, preview?.hasCorpusActions)
        assertNull(WordRevealSessionState.getPreview(wordB))
    }
}
