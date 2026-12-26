package com.music.spotui.ui.look

import com.music.spotui.data.entity.LyricLine
import com.music.spotui.data.entity.LyricWord
import com.music.spotui.ui.screens.sungChars
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How long the sweep takes a word to be sung, its end known or not. */
class SweptLyricTimingTest {
    @Test fun aWordWithNoEndDoesNotFillAcrossThePauseAfterIt() {
        // Spotify's word timings: starts only (end = start). "Stay" is followed by 4 s of silence.
        val line = LyricLine(1_000, "Stay here", listOf(LyricWord(1_000, 1_000, "Stay "), LyricWord(5_000, 5_000, "here")))
        val swept = line.toSwept(nextLineMs = 9_000)
        assertEquals(1_700L, swept.words[0].endMs)
        assertEquals(5_700L, swept.words[1].endMs)
        // Fully lit well before the next word, not only as it starts.
        assertEquals(4f, swept.revealedChars(1_700), 0.01f)
    }

    @Test fun aWordWithNoEndStillEndsAtTheNextOneWhenItComesSooner() {
        val line = LyricLine(0, "one two", listOf(LyricWord(0, 0, "one "), LyricWord(300, 0, "two")))
        val swept = line.toSwept(nextLineMs = 400)
        assertEquals(300L, swept.words[0].endMs)
        assertEquals(400L, swept.words[1].endMs)
    }

    @Test fun aKnownEndIsKeptEvenWhenLong() {
        val line = LyricLine(0, "Oh", listOf(LyricWord(0, 3_000, "Oh")))
        assertEquals(3_000L, line.toSwept(nextLineMs = 5_000).words[0].endMs)
    }

    @Test fun wordEmphasisRisesSmoothlyAndSettlesAfterEnd() {
        val line = LyricLine(1_000, "glow", listOf(LyricWord(1_000, 1_400, "glow")))
        val swept = line.toSwept(nextLineMs = 2_500)
        assertEquals(0f, swept.wordEmphasis(0, 1_000), 0.001f)
        val mid = swept.wordEmphasis(0, 1_200)
        val end = swept.wordEmphasis(0, 1_400)
        assertTrue(mid > 0f && mid < end)
        assertEquals(1f, end, 0.001f)
        // Settles completely back to 0 after RISE_MS (700ms) past word endMs.
        assertEquals(0f, swept.wordEmphasis(0, 2_150), 0.001f)
    }

    @Test fun classicSungCharsInterpolatesWithinTimedWord() {
        val words = listOf(LyricWord(1_000, 1_400, "hello"), LyricWord(1_500, 1_500, "world"))
        val starts = listOf(0, 6)
        assertEquals(0f, sungChars(words, starts, 900), 0.001f)
        assertEquals(2.5f, sungChars(words, starts, 1_200), 0.01f)
        // Word with no end time (end == start) reveals cleanly when reached without faking duration.
        assertEquals(11f, sungChars(words, starts, 1_500), 0.001f)
    }
}
