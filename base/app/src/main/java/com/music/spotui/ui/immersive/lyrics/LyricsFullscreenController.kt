/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.immersive.lyrics

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.music.spotui.ui.immersive.motion.ImmersiveMotion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal object LyricsPanels {
    const val NONE = 0
    const val LYRICS = 1
    const val QUEUE = 2
}

/**
 * Pure math and transition rules for entering and leaving full-screen lyrics mode via swipes or
 * toggles, isolated from Compose UI so threshold, velocity, cancellation and restoration behavior
 * can be verified directly on the JVM.
 */
internal object LyricsFullscreenMath {
    const val FLING_VELOCITY_PX_PER_SEC = 650f
    const val ENTER_THRESHOLD = 0.32f
    const val EXIT_THRESHOLD = 0.68f
    private const val MIN_TRAVEL_PX = 140f

    fun controlsDragProgress(currentProgress: Float, deltaPx: Float, travelPx: Float): Float {
        val distance = travelPx.coerceAtLeast(MIN_TRAVEL_PX)
        return (currentProgress + deltaPx / distance).coerceIn(0f, 1f)
    }

    fun bottomDragProgress(currentProgress: Float, deltaPx: Float, travelPx: Float): Float {
        val distance = travelPx.coerceAtLeast(MIN_TRAVEL_PX)
        return (currentProgress + deltaPx / distance).coerceIn(0f, 1f)
    }

    /**
     * Returns whether the player should settle into full-screen lyrics (`true`) or show player
     * controls (`false`) after a drag finishes at [progress] with vertical velocity [velocityY].
     */
    fun shouldSettleFullscreen(progress: Float, velocityY: Float, entering: Boolean): Boolean =
        if (entering) {
            when {
                velocityY >= FLING_VELOCITY_PX_PER_SEC -> true
                velocityY <= -FLING_VELOCITY_PX_PER_SEC -> false
                else -> progress >= ENTER_THRESHOLD
            }
        } else {
            when {
                velocityY <= -FLING_VELOCITY_PX_PER_SEC -> false
                velocityY >= FLING_VELOCITY_PX_PER_SEC -> true
                else -> progress > EXIT_THRESHOLD
            }
        }

    /**
     * Computes `(nextPanel, nextPreviousPanelBeforeFullscreen)` for toggling full-screen lyrics
     * from [currentPanel], preserving [previousBeforeFullscreen] when restoring player controls.
     */
    fun transition(
        currentPanel: Int,
        previousBeforeFullscreen: Int,
        enterFullscreen: Boolean,
    ): Pair<Int, Int> =
        if (enterFullscreen) {
            if (currentPanel == LyricsPanels.QUEUE) {
                currentPanel to previousBeforeFullscreen
            } else {
                val remembered = if (currentPanel == LyricsPanels.LYRICS) LyricsPanels.LYRICS else LyricsPanels.NONE
                LyricsPanels.LYRICS to remembered
            }
        } else {
            val restored = if (previousBeforeFullscreen == LyricsPanels.LYRICS) LyricsPanels.LYRICS else LyricsPanels.NONE
            restored to LyricsPanels.NONE
        }
}

/**
 * State-driven controller coordinating the Immersive player's middle [panel] (`NONE`, `LYRICS`,
 * `QUEUE`), interactive swipe-driven `fullscreenProgress` (`0f` with controls, `1f` full-screen),
 * and clean restoration of the player's prior panel when exiting full-screen lyrics.
 */
@Stable
internal class LyricsModeController(
    initialPanel: Int,
    initialPreviousPanel: Int,
    initialFullscreen: Boolean,
    private val scope: CoroutineScope,
) {
    var panel by mutableIntStateOf(initialPanel)
        private set

    var previousPanel by mutableIntStateOf(initialPreviousPanel)
        private set

    var savedFullscreen by mutableFloatStateOf(if (initialFullscreen) 1f else 0f)
        private set

    val progress = Animatable(if (initialFullscreen) 1f else 0f)

    var reduceMotion: Boolean = false
    private var settleJob: Job? = null
    private var dragOriginPanel: Int = initialPanel

    val isFullscreen: Boolean get() = progress.value >= 0.5f

    fun showPanel(next: Int) {
        if (next == LyricsPanels.NONE || next == LyricsPanels.QUEUE) {
            cancelAndAnimateTo(0f)
            previousPanel = LyricsPanels.NONE
        }
        panel = next
    }

    fun toggleLyrics() {
        if (panel == LyricsPanels.LYRICS) {
            cancelAndAnimateTo(0f)
            previousPanel = LyricsPanels.NONE
            panel = LyricsPanels.NONE
        } else {
            cancelAndAnimateTo(0f)
            panel = LyricsPanels.LYRICS
        }
    }

    fun toggleQueue() {
        if (panel == LyricsPanels.QUEUE) {
            panel = LyricsPanels.NONE
        } else {
            cancelAndAnimateTo(0f)
            previousPanel = LyricsPanels.NONE
            panel = LyricsPanels.QUEUE
        }
    }

    fun enterFullscreen() {
        if (panel == LyricsPanels.QUEUE) return
        val (nextPanel, nextPrev) = LyricsFullscreenMath.transition(panel, previousPanel, enterFullscreen = true)
        previousPanel = nextPrev
        panel = nextPanel
        cancelAndAnimateTo(1f)
    }

    fun exitFullscreen() {
        val (nextPanel, nextPrev) = LyricsFullscreenMath.transition(panel, previousPanel, enterFullscreen = false)
        panel = nextPanel
        previousPanel = nextPrev
        cancelAndAnimateTo(0f)
    }

    fun toggleFullscreen() {
        if (isFullscreen) exitFullscreen() else enterFullscreen()
    }

    fun beginControlsDrag(): Boolean {
        if (panel == LyricsPanels.QUEUE || isFullscreen) return false
        settleJob?.cancel()
        dragOriginPanel = panel
        previousPanel = if (panel == LyricsPanels.LYRICS) LyricsPanels.LYRICS else LyricsPanels.NONE
        if (panel != LyricsPanels.LYRICS) panel = LyricsPanels.LYRICS
        return true
    }

    fun dragControls(deltaY: Float, travelPx: Float) {
        val next = LyricsFullscreenMath.controlsDragProgress(progress.value, deltaY, travelPx)
        savedFullscreen = next
        scope.launch { progress.snapTo(next) }
    }

    fun endControlsDrag(velocityY: Float) {
        val settleFull = LyricsFullscreenMath.shouldSettleFullscreen(progress.value, velocityY, entering = true)
        if (settleFull) {
            panel = LyricsPanels.LYRICS
            cancelAndAnimateTo(1f)
        } else {
            panel = dragOriginPanel
            cancelAndAnimateTo(0f)
        }
    }

    fun beginBottomDrag(): Boolean {
        if (!isFullscreen && progress.value <= 0.05f) return false
        settleJob?.cancel()
        return true
    }

    fun dragBottom(deltaY: Float, travelPx: Float) {
        val next = LyricsFullscreenMath.bottomDragProgress(progress.value, deltaY, travelPx)
        savedFullscreen = next
        scope.launch { progress.snapTo(next) }
    }

    fun endBottomDrag(velocityY: Float) {
        val stayFull = LyricsFullscreenMath.shouldSettleFullscreen(progress.value, velocityY, entering = false)
        if (stayFull) {
            panel = LyricsPanels.LYRICS
            cancelAndAnimateTo(1f)
        } else {
            val (nextPanel, nextPrev) = LyricsFullscreenMath.transition(panel, previousPanel, enterFullscreen = false)
            panel = nextPanel
            previousPanel = nextPrev
            cancelAndAnimateTo(0f)
        }
    }

    private fun cancelAndAnimateTo(target: Float) {
        savedFullscreen = target
        settleJob?.cancel()
        settleJob = scope.launch {
            progress.animateTo(
                targetValue = target,
                animationSpec = ImmersiveMotion.chromeSpring(reduce = reduceMotion),
            )
        }
    }
}

@Composable
internal fun rememberLyricsModeController(reduceMotion: Boolean): LyricsModeController {
    var savedPanel by rememberSaveable { mutableIntStateOf(LyricsPanels.NONE) }
    var savedPrevious by rememberSaveable { mutableIntStateOf(LyricsPanels.NONE) }
    var savedFullscreenFlag by rememberSaveable { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val controller = remember {
        LyricsModeController(
            initialPanel = savedPanel,
            initialPreviousPanel = savedPrevious,
            initialFullscreen = savedFullscreenFlag != 0,
            scope = scope,
        )
    }
    controller.reduceMotion = reduceMotion
    LaunchedEffect(controller.panel, controller.previousPanel, controller.savedFullscreen) {
        savedPanel = controller.panel
        savedPrevious = controller.previousPanel
        savedFullscreenFlag = if (controller.savedFullscreen >= 0.5f) 1 else 0
    }
    return controller
}
