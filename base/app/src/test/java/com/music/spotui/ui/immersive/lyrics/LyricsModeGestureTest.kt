/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.immersive.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsModeGestureTest {

    @Test fun enteringFromNormalPlayerRemembersNoneAndRestoresOnExit() {
        val (enterPanel, rememberPrev) = LyricsFullscreenMath.transition(
            currentPanel = LyricsPanels.NONE,
            previousBeforeFullscreen = LyricsPanels.NONE,
            enterFullscreen = true,
        )
        assertEquals(LyricsPanels.LYRICS, enterPanel)
        assertEquals(LyricsPanels.NONE, rememberPrev)

        val (exitPanel, clearedPrev) = LyricsFullscreenMath.transition(
            currentPanel = enterPanel,
            previousBeforeFullscreen = rememberPrev,
            enterFullscreen = false,
        )
        assertEquals(LyricsPanels.NONE, exitPanel)
        assertEquals(LyricsPanels.NONE, clearedPrev)
    }

    @Test fun enteringFromLyricsPanelRemembersLyricsAndRestoresOnExit() {
        val (enterPanel, rememberPrev) = LyricsFullscreenMath.transition(
            currentPanel = LyricsPanels.LYRICS,
            previousBeforeFullscreen = LyricsPanels.NONE,
            enterFullscreen = true,
        )
        assertEquals(LyricsPanels.LYRICS, enterPanel)
        assertEquals(LyricsPanels.LYRICS, rememberPrev)

        val (exitPanel, clearedPrev) = LyricsFullscreenMath.transition(
            currentPanel = enterPanel,
            previousBeforeFullscreen = rememberPrev,
            enterFullscreen = false,
        )
        assertEquals(LyricsPanels.LYRICS, exitPanel)
        assertEquals(LyricsPanels.NONE, clearedPrev)
    }

    @Test fun queuePanelDoesNotAccidentallyOpenFullscreenLyrics() {
        val (panel, prev) = LyricsFullscreenMath.transition(
            currentPanel = LyricsPanels.QUEUE,
            previousBeforeFullscreen = LyricsPanels.NONE,
            enterFullscreen = true,
        )
        assertEquals(LyricsPanels.QUEUE, panel)
        assertEquals(LyricsPanels.NONE, prev)
    }

    @Test fun dragProgressClampsAndScalesWithMinimumTravelDistance() {
        // Dragging down 150px across 300px controls height advances half way.
        assertEquals(0.5f, LyricsFullscreenMath.controlsDragProgress(0f, 150f, 300f), 0.001f)
        // Clamped at [0, 1].
        assertEquals(1f, LyricsFullscreenMath.controlsDragProgress(0.8f, 300f, 300f), 0.001f)
        assertEquals(0f, LyricsFullscreenMath.controlsDragProgress(0.2f, -300f, 300f), 0.001f)

        // Swiping up from bottom handle reduces progress from 1 -> 0.
        assertEquals(0.5f, LyricsFullscreenMath.bottomDragProgress(1f, -150f, 300f), 0.001f)
        assertEquals(0f, LyricsFullscreenMath.bottomDragProgress(0.1f, -200f, 300f), 0.001f)
        assertEquals(1f, LyricsFullscreenMath.bottomDragProgress(0.9f, 200f, 300f), 0.001f)
    }

    @Test fun enterThresholdAndFlingVelocityHandleCancellationsCleanly() {
        // Slow small downward drag cancels back to player controls.
        assertFalse(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.2f, velocityY = 100f, entering = true))
        // Slow drag past threshold settles into fullscreen lyrics.
        assertTrue(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.45f, velocityY = 0f, entering = true))
        // Fast downward fling enters fullscreen even before threshold.
        assertTrue(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.1f, velocityY = 900f, entering = true))
        // Sharp reversal upward cancels fullscreen entry even past threshold.
        assertFalse(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.55f, velocityY = -900f, entering = true))
    }

    @Test fun exitThresholdAndFlingVelocityRestorePlayerControls() {
        // Small upward bump above exit threshold keeps fullscreen.
        assertTrue(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.85f, velocityY = -100f, entering = false))
        // Dragging below exit threshold exits fullscreen.
        assertFalse(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.55f, velocityY = 0f, entering = false))
        // Fast upward flick exits fullscreen immediately.
        assertFalse(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.9f, velocityY = -900f, entering = false))
        // Pulling back down during exit stays in fullscreen.
        assertTrue(LyricsFullscreenMath.shouldSettleFullscreen(progress = 0.5f, velocityY = 900f, entering = false))
    }
}
