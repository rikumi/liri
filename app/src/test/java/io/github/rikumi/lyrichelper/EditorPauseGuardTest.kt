package io.github.rikumi.lyrichelper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorPauseGuardTest {
    @Test
    fun freshServiceDoesNotInheritEditorState() {
        val previousProcess = EditorPauseGuard().apply {
            onEditorStarted()
            onPauseDispatched()
        }
        assertTrue(previousProcess.isEditorActive)

        val restartedService = EditorPauseGuard()

        assertFalse(restartedService.isEditorActive)
        assertFalse(restartedService.canPause(isPlaying = true))
    }

    @Test
    fun pauseIsDispatchedOnlyOnceForTheSamePlayback() {
        val guard = EditorPauseGuard()

        guard.onEditorStarted()

        assertTrue(guard.canPause(isPlaying = true))
        guard.onPauseDispatched()
        assertFalse(guard.canPause(isPlaying = true))

        // 淡出期间播放器仍会报告 PLAYING；此时不应再次安排或发出 pause。
        guard.onPlaybackStateChanged(isPlaying = true)
        assertFalse(guard.canPause(isPlaying = true))
    }

    @Test
    fun pausedPlaybackCanSchedulePauseAgainAfterResume() {
        val guard = EditorPauseGuard()
        guard.onEditorStarted()
        guard.onPauseDispatched()

        guard.onPlaybackStateChanged(isPlaying = false)

        assertTrue(guard.canPause(isPlaying = true))
    }

    @Test
    fun changingTrackOrControllerAllowsPauseForTheNewPlayback() {
        val guard = EditorPauseGuard()
        guard.onEditorStarted()
        guard.onPauseDispatched()

        guard.onPlaybackChanged()

        assertTrue(guard.canPause(isPlaying = true))
    }

    @Test
    fun leavingEditorCancelsPauseUntilEditorStartsAgain() {
        val guard = EditorPauseGuard()
        guard.onEditorStarted()

        guard.onEditorStopped()
        assertFalse(guard.canPause(isPlaying = true))

        guard.onEditorStarted()
        assertTrue(guard.canPause(isPlaying = true))
    }

    @Test
    fun reopeningEditorDuringFadeDoesNotDispatchPauseAgain() {
        val guard = EditorPauseGuard()
        guard.onEditorStarted()
        guard.onPauseDispatched()

        guard.onEditorStopped()
        guard.onEditorStarted()

        assertFalse(guard.canPause(isPlaying = true))
    }

    @Test
    fun repeatedEditorStartDoesNotForgetAnInFlightPause() {
        val guard = EditorPauseGuard()
        guard.onEditorStarted()
        guard.onPauseDispatched()

        guard.onEditorStarted()

        assertFalse(guard.canPause(isPlaying = true))
    }

    @Test
    fun pauseDelayKeepsLeadTimeButNeverBecomesNegative() {
        assertEquals(58_500L, editorPauseDelayMs(durationMs = 60_000L, positionMs = 0L))
        assertEquals(0L, editorPauseDelayMs(durationMs = 60_000L, positionMs = 59_000L))
        assertEquals(0L, editorPauseDelayMs(durationMs = 60_000L, positionMs = 61_000L))
    }
}
