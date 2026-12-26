package io.github.rikumi.lyrichelper

private const val EDITOR_PAUSE_LEAD_MS = 1_500L

internal fun editorPauseDelayMs(durationMs: Long, positionMs: Long): Long =
    (durationMs - positionMs - EDITOR_PAUSE_LEAD_MS).coerceAtLeast(0L)

/**
 * 编辑器是否仍在前台只属于当前进程，不能用持久化偏好保存。
 * 同时记录本次播放是否已请求暂停，避免淡出期间状态仍为 PLAYING 时重复 pause。
 */
internal class EditorPauseGuard {
    var isEditorActive: Boolean = false
        private set

    private var pauseDispatchedForPlayback = false

    fun onEditorStarted() {
        isEditorActive = true
    }

    fun onEditorStopped() {
        isEditorActive = false
    }

    fun onPlaybackStateChanged(isPlaying: Boolean) {
        if (!isPlaying) pauseDispatchedForPlayback = false
    }

    fun onPlaybackChanged() {
        pauseDispatchedForPlayback = false
    }

    fun canPause(isPlaying: Boolean): Boolean =
        isPlaying && isEditorActive && !pauseDispatchedForPlayback

    fun onPauseDispatched() {
        pauseDispatchedForPlayback = true
    }
}
