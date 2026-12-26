/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui.look

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidLyricsBackgroundTest {

    @Test fun motionIntegratorStartsWithExpectedSpeedAndAdvancesMonotonically() {
        val m = FluidMotionIntegrator().apply { reset(initialPlaying = true) }
        assertEquals(FluidMotionIntegrator.PLAYING_SPEED, m.speed, 0.001f)
        val t1 = m.step(dtSec = 0.016f, playing = true, reduceMotion = false)
        val t2 = m.step(dtSec = 0.016f, playing = true, reduceMotion = false)
        assertTrue(t1 > 0f)
        assertTrue(t2 > t1)
    }

    @Test fun pausingSmoothlyDeceleratesWithoutVisualJumpAndResumesSmoothly() {
        val m = FluidMotionIntegrator().apply { reset(initialPlaying = true) }
        repeat(10) { m.step(dtSec = 0.016f, playing = true, reduceMotion = false) }
        val beforePauseSpeed = m.speed
        val beforePauseTime = m.timeSec

        // Pausing damps speed smoothly rather than snapping abruptly to 0 on frame 1.
        m.step(dtSec = 0.016f, playing = false, reduceMotion = false)
        assertTrue(m.speed < beforePauseSpeed)
        assertTrue(m.speed > FluidMotionIntegrator.PAUSED_IDLE_SPEED)
        assertTrue(m.timeSec >= beforePauseTime)

        // Over ~1.5s paused, velocity settles close to near-still idle floor.
        repeat(90) { m.step(dtSec = 0.016f, playing = false, reduceMotion = false) }
        assertEquals(FluidMotionIntegrator.PAUSED_IDLE_SPEED, m.speed, 0.02f)

        // Resuming accelerates smoothly without negative delta or sudden position jump.
        val pausedTime = m.timeSec
        m.step(dtSec = 0.016f, playing = true, reduceMotion = false)
        assertTrue(m.speed > FluidMotionIntegrator.PAUSED_IDLE_SPEED)
        assertTrue(m.timeSec >= pausedTime)
    }

    @Test fun largeFrameSpikesAreClampedAndReduceMotionFreezesImmediately() {
        val m = FluidMotionIntegrator().apply { reset(initialPlaying = true) }
        val afterSpike = m.step(dtSec = 5.0f, playing = true, reduceMotion = false)
        // Clamped to MAX_DT_SEC (0.05s), never jumping 5 seconds ahead.
        assertTrue(afterSpike <= 0.1f)

        val frozen = m.step(dtSec = 0.016f, playing = true, reduceMotion = true)
        assertEquals(0f, m.speed, 0.0001f)
        assertEquals(afterSpike, frozen, 0.0001f)
    }

    @Test fun lifecycleStaysUnmountedUnlessActiveOrFadingOut() {
        assertFalse(FluidLifecycleMath.shouldStayMounted(active = false, alpha = 0f))
        assertTrue(FluidLifecycleMath.shouldStayMounted(active = true, alpha = 0f))
        assertTrue(FluidLifecycleMath.shouldStayMounted(active = false, alpha = 0.4f))
        assertFalse(FluidLifecycleMath.shouldStayMounted(active = false, alpha = 0.001f))
        assertEquals(1f, FluidLifecycleMath.targetAlpha(true), 0.0001f)
        assertEquals(0f, FluidLifecycleMath.targetAlpha(false), 0.0001f)
    }
}
