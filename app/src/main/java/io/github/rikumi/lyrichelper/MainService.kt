package io.github.rikumi.lyrichelper

import android.content.Context
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.MediaMetadata
import android.media.session.PlaybackState.STATE_PLAYING
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.os.SystemClock
import android.graphics.Color
import android.graphics.PixelFormat
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import android.util.SparseArray
import android.widget.Toast
import android.widget.ImageView
import android.app.Notification
import android.app.NotificationManager
import androidx.core.util.forEach
import com.android.volley.Request
import com.android.volley.RequestQueue
import com.android.volley.Response
import com.android.volley.toolbox.JsonObjectRequest
import com.android.volley.toolbox.StringRequest
import com.android.volley.toolbox.ImageRequest
import com.android.volley.toolbox.Volley
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

const val ACTION_EDITOR_TOGGLE_PLAYBACK = "io.github.rikumi.lyrichelper.action.EDITOR_TOGGLE_PLAYBACK"
const val ACTION_EDITOR_SKIP_PREVIOUS = "io.github.rikumi.lyrichelper.action.EDITOR_SKIP_PREVIOUS"
const val ACTION_EDITOR_SKIP_NEXT = "io.github.rikumi.lyrichelper.action.EDITOR_SKIP_NEXT"
const val ACTION_EDITOR_SEEK_FORWARD = "io.github.rikumi.lyrichelper.action.EDITOR_SEEK_FORWARD"
const val ACTION_EDITOR_SEEK_BACKWARD = "io.github.rikumi.lyrichelper.action.EDITOR_SEEK_BACKWARD"
const val ACTION_EDITOR_START = "io.github.rikumi.lyrichelper.action.EDITOR_START"
const val ACTION_EDITOR_STOP = "io.github.rikumi.lyrichelper.action.EDITOR_STOP"
const val ACTION_SKIP_NEXT_TRACK = "io.github.rikumi.lyrichelper.action.SKIP_NEXT_TRACK"
const val ACTION_SEARCH_LYRICS = "io.github.rikumi.lyrichelper.action.SEARCH_LYRICS"
const val ACTION_PREVIEW_SEARCH_LYRICS = "io.github.rikumi.lyrichelper.action.PREVIEW_SEARCH_LYRICS"
const val ACTION_SAVE_SEARCH_ALBUM_ART = "io.github.rikumi.lyrichelper.action.SAVE_SEARCH_ALBUM_ART"
const val ACTION_ENSURE_CURRENT_ALBUM_ART = "io.github.rikumi.lyrichelper.action.ENSURE_CURRENT_ALBUM_ART"
const val ACTION_RELOAD_LOCAL_LYRICS = "io.github.rikumi.lyrichelper.action.RELOAD_LOCAL_LYRICS"

internal object CurrentAlbumArtMemory {
    @Volatile private var key: String = ""
    @Volatile var bitmap: Bitmap? = null
        private set
    @Volatile var version: Long = 0L
        private set

    fun put(title: String, artist: String, value: Bitmap) {
        key = "$title\u0000$artist"
        bitmap = value
        version = System.currentTimeMillis()
    }

    fun matches(title: String, artist: String): Boolean = key == "$title\u0000$artist" && bitmap != null
}

internal fun defaultLyricSearchQuery(title: String, artist: String): String =
    stripSongTitleParentheses("$title $artist")
        .replace(Regex("\\s+"), " ")
        .trim()

internal fun stripSongTitleParentheses(title: String): String =
    title.replace(Regex("\\s*[（(][^（）()]*[）)]"), "").trim()

internal fun displaySongTitle(title: String, stripParentheses: Boolean): String =
    if (stripParentheses) stripSongTitleParentheses(title) else title

class MainService : NotificationListenerService() {

    // 避免生成 getHandler()，与新版 NotificationListenerService 的 final 方法冲突。
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile var currentMusic = ""
    var currentMusicLyrics = SparseArray<String>()
    var isPlaying = false

    lateinit var queue: RequestQueue

    private var currentLine = ""
    private var nextLine = ""
    private var currentLineStartMs = Long.MIN_VALUE
    private var loadedSongOffsetMs = Int.MIN_VALUE
    private val channel = "lyrics"
    private lateinit var windowManager: WindowManager
    private var lyricWindow: LyricWindow? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var activeResultId = -1
    private var requestedResultId = -1
    private var lyricSearchRequestToken = 0
    private var lyricSearchHandledToken = 0
    private var lyricSearchInFlightKey = ""
    private var albumArtInFlightKey = ""
    private var publishedPlayerKey = ""
    private var observedSessionToken: MediaSession.Token? = null
    private var observedController: MediaController? = null
    private var observedTitle = ""
    private var observedArtist = ""
    private var observedAlbum = ""
    private var observedPackageName = ""
    private var lyricBoundaryRunnable: Runnable? = null
    private var editorPauseRunnable: Runnable? = null
    private val editorPauseGuard = EditorPauseGuard()
    // 数据来源：NoHeartPen/Kanji2Hanzi 的公开《简日汉字对照表》。
    private val settingsChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        val overlaySettingChanged = key?.startsWith("overlay_") == true || key?.startsWith("lyric_animation_") == true
        val searchRequested = key == "lyric_search_requested" && settingsPrefs().getBoolean("lyric_search_requested", false)
        if (searchRequested || overlaySettingChanged || key == "current_song_offset_ms" || key == "selected_lyric_id" || key == "lyric_selection_manual") {
            mainHandler.post {
                if (searchRequested) {
                    settingsPrefs().edit().putBoolean("lyric_search_requested", false).apply()
                    searchCurrentSongLyrics()
                }
                if (overlaySettingChanged) applyOverlaySettings()
                if (key == "current_song_offset_ms") reloadLyricsAfterSongOffsetChange()
                if (key == "selected_lyric_id" || key == "lyric_selection_manual") {
                    activeResultId = -1
                    requestedResultId = -1
                    refreshLyrics(observedTitle, observedArtist, observedAlbum, observedController?.playbackState?.position ?: 0L)
                } else {
                    refreshCurrentLyricDisplay()
                }
            }
        }
    }

    private fun searchCurrentSongLyrics(): Boolean {
        val prefs = settingsPrefs()
        val title = observedTitle.ifBlank { prefs.getString("now_title", "") ?: "" }
        val artist = observedArtist.ifBlank { prefs.getString("now_artist", "") ?: "" }
        val album = observedAlbum.ifBlank { prefs.getString("now_album", "") ?: "" }
        if (title.isBlank() || artist.isBlank()) {
            prefs.edit().putBoolean("lyric_searching", false).apply()
            showSearchToast("未检测到正在播放的歌曲")
            return false
        }
        if (prefs.getBoolean("lyric_searching", false)) return false
        if (prefs.getString("lyric_search_query", "").isNullOrBlank()) {
            prefs.edit().putString("lyric_search_query", defaultLyricSearchQuery(title, artist)).apply()
        }
        prefs.edit().putBoolean("lyric_force_search", true).apply()
        refreshLyrics(title, artist, album, observedController?.playbackState?.position ?: 0L)
        return true
    }
    private val mediaControllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            mainHandler.post { update() }
            val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: return
            if (title != observedTitle) return
            val cover = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            if (cover != null) {
                mainHandler.post { publishPlayer(observedTitle, observedArtist, observedAlbum, null, cover) }
            }
        }

        override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
            val title = observedTitle
            if (title.isBlank()) return
            mainHandler.post {
                isPlaying = state?.state == STATE_PLAYING
                editorPauseGuard.onPlaybackStateChanged(isPlaying)
                publishPlaybackState(state)
                if (!isPlaying) {
                    lyricBoundaryRunnable?.let { mainHandler.removeCallbacks(it) }
                    lyricBoundaryRunnable = null
                    lyricWindow?.hideLyric(clearCurrent = false)
                } else {
                    lyricWindow?.showLyric()
                }
                scheduleEditorPause()
                refreshLyrics(title, observedArtist, observedAlbum, state?.position ?: 0L)
            }
        }

        override fun onSessionDestroyed() {
            observedController?.unregisterCallback(this)
            observedController = null
            observedSessionToken = null
            editorPauseGuard.onPlaybackChanged()
        }
    }

    private fun publishPlaybackState(state: android.media.session.PlaybackState?) {
        val playbackState = state ?: return
        val metadata = observedController?.metadata
        settingsPrefs().edit()
            .putString("playback_title", observedTitle)
            .putString("playback_artist", observedArtist)
            .putString("playback_package", observedPackageName)
            .putLong("playback_position_ms", playbackState.position.coerceAtLeast(0L))
            .putLong("playback_duration_ms", metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
            .putLong("playback_updated_elapsed", SystemClock.elapsedRealtime())
            .putBoolean("playback_is_playing", playbackState.state == STATE_PLAYING)
            .apply()
    }

    override fun onCreate() {
        super.onCreate()
        queue = Volley.newRequestQueue(this)
        settingsPrefs().edit()
            .putBoolean("service_started", true)
            .remove("editor_active")
            .apply()
        settingsPrefs().registerOnSharedPreferenceChangeListener(settingsChangeListener)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Settings.canDrawOverlays(this)) showLyricWindow()
    }

    override fun onDestroy() {
        observedController?.unregisterCallback(mediaControllerCallback)
        settingsPrefs().edit().putBoolean("service_started", false).apply()
        settingsPrefs().unregisterOnSharedPreferenceChangeListener(settingsChangeListener)
        lyricBoundaryRunnable?.let { mainHandler.removeCallbacks(it) }
        lyricBoundaryRunnable = null
        editorPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        editorPauseRunnable = null
        editorPauseGuard.onEditorStopped()
        observedController = null
        lyricWindow?.let { runCatching { windowManager.removeView(it) } }
        lyricWindow = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder {
        return super.onBind(intent)!!
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SKIP_NEXT_TRACK -> {
                observedController?.transportControls?.skipToNext()
            }
            ACTION_SEARCH_LYRICS -> {
                searchCurrentSongLyrics()
            }
            ACTION_PREVIEW_SEARCH_LYRICS -> {
                previewSearchResultLyrics()
            }
            ACTION_SAVE_SEARCH_ALBUM_ART -> {
                saveSearchAlbumArt()
            }
            ACTION_ENSURE_CURRENT_ALBUM_ART -> {
                ensureCurrentAlbumArt()
            }
            ACTION_RELOAD_LOCAL_LYRICS -> {
                if (observedTitle.isNotBlank() && observedArtist.isNotBlank()) {
                    currentMusic = ""
                    refreshLyrics(observedTitle, observedArtist, observedAlbum, observedController?.playbackState?.position ?: 0L)
                }
            }
            ACTION_EDITOR_START -> {
                editorPauseGuard.onEditorStarted()
                scheduleEditorPause()
            }
            ACTION_EDITOR_STOP -> {
                editorPauseGuard.onEditorStopped()
                editorPauseRunnable?.let { mainHandler.removeCallbacks(it) }
                editorPauseRunnable = null
            }
            ACTION_EDITOR_TOGGLE_PLAYBACK -> {
                observedController?.let { controller ->
                    if (controller.playbackState?.state == STATE_PLAYING) controller.transportControls.pause()
                    else controller.transportControls.play()
                }
            }
            ACTION_EDITOR_SKIP_PREVIOUS -> observedController?.transportControls?.skipToPrevious()
            ACTION_EDITOR_SKIP_NEXT -> observedController?.transportControls?.skipToNext()
            ACTION_EDITOR_SEEK_FORWARD -> observedController?.let { controller ->
                val state = controller.playbackState
                if (state != null) controller.transportControls.seekTo(state.position + 10_000L)
            }
            ACTION_EDITOR_SEEK_BACKWARD -> observedController?.let { controller ->
                val state = controller.playbackState
                if (state != null) controller.transportControls.seekTo((state.position - 10_000L).coerceAtLeast(0L))
            }
        }
        return START_NOT_STICKY
    }

    private fun previewSearchResultLyrics() {
        val prefs = settingsPrefs()
        val id = prefs.getLong("preview_lyric_id", -1L)
        val key = prefs.getString("preview_lyric_key", "") ?: ""
        val source = prefs.getString("preview_lyric_source", "netease") ?: "netease"
        val title = prefs.getString("preview_lyric_title", "") ?: ""
        val artist = prefs.getString("preview_lyric_artist", "") ?: ""
        if (id <= 0 || title.isBlank()) return
        fun loadPreviewLyrics() {
            fetchLyrics(id, currentMusic, title, artist, previewOnly = true, sourceOverride = source, keyOverride = key)
        }
        if (source == "netease") {
            cloudMusicRequest("/api/song/detail?ids=[$id]", currentMusic) { response ->
                val cover = response.optJSONArray("songs")?.optJSONObject(0)?.optJSONObject("album")
                    ?.optString("picUrl")?.takeIf { it.isNotBlank() }?.replace("http://", "https://")
                prefs.edit().putString("preview_cover_url", cover ?: "").apply()
                loadPreviewLyrics()
            }
        } else {
            loadPreviewLyrics()
        }
    }

    private fun saveSearchAlbumArt() {
        val prefs = settingsPrefs()
        val url = prefs.getString("preview_cover_url", "")?.ifBlank {
            prefs.getString("preview_album_art_url", "") ?: ""
        } ?: ""
        val title = prefs.getString("now_title", "")?.takeIf { it.isNotBlank() } ?: observedTitle
        val artist = prefs.getString("now_artist", "")?.takeIf { it.isNotBlank() } ?: observedArtist
        val album = prefs.getString("now_album", "") ?: observedAlbum
        val musicKey = currentMusic
        if (title.isBlank()) return
        if (url.isBlank()) {
            showSearchToast("未获取到专辑封面")
            return
        }
        downloadCurrentAlbumArt(
            url = url,
            title = title,
            artist = artist,
            album = album,
            musicKey = musicKey,
            saveToDisk = true,
            expandAfterLoad = true,
            onFailure = { showSearchToast("专辑封面下载失败") },
        )
    }

    private fun ensureCurrentAlbumArt() {
        val prefs = settingsPrefs()
        val title = prefs.getString("now_title", "")?.takeIf { it.isNotBlank() } ?: observedTitle
        val artist = prefs.getString("now_artist", "")?.takeIf { it.isNotBlank() } ?: observedArtist
        val album = prefs.getString("now_album", "")?.takeIf { it.isNotBlank() } ?: observedAlbum
        val packageName = observedPackageName.ifBlank { prefs.getString("playback_package", "") ?: "" }
        if (title.isBlank() || artist.isBlank()) return
        if (!isQqMusicPackage(packageName) && !isNeteaseMusicPackage(packageName)) return
        val file = File("/sdcard/Music/Liri/.albumart", "$title - $artist.png".replace(Regex("[\\\\/:*?\"<>|]"), "_"))
        if (file.isFile && file.length() > 0L) return
        val requestKey = "$title\u0000$artist\u0000$album\u0000$packageName"
        if (albumArtInFlightKey == requestKey) return
        albumArtInFlightKey = requestKey
        val musicKey = currentMusic
        if (isQqMusicPackage(packageName)) {
            requestQqAlbumCover("$title $artist", title, artist, album, musicKey, true)
        } else {
            val query = URLEncoder.encode("$title $artist $album", "UTF-8")
            cloudMusicRequest("/api/search/get?type=1&s=$query", musicKey, preserveStateOnError = true) { response ->
                runCatching {
                    val songs = response.optJSONObject("result")?.optJSONArray("songs") ?: error("未找到歌曲")
                    val song = (0 until songs.length()).map { songs.getJSONObject(it) }.filter { value ->
                        exactAlbumMatch(value.optJSONObject("album")?.optString("name") ?: "", album)
                    }.maxByOrNull { value ->
                        val songArtist = value.optJSONArray("artists")?.optJSONObject(0)?.optString("name", "") ?: ""
                        coverMatchScore(value.optString("name"), songArtist, value.optJSONObject("album")?.optString("name", "") ?: "", title, artist, album)
                    }
                    if (song == null) {
                        searchNeteaseAlbumCover(album, artist, title, currentMusic)
                    } else {
                        val id = song.optLong("id", -1L)
                        check(id > 0L) { "歌曲编号无效" }
                        cloudMusicRequest("/api/song/detail?ids=[$id]", currentMusic, preserveStateOnError = true) { detail ->
                            val cover = detail.optJSONArray("songs")?.optJSONObject(0)?.optJSONObject("album")
                                ?.optString("picUrl")?.takeIf { it.isNotBlank() }?.replace("http://", "https://")
                            if (cover != null) downloadCurrentAlbumArt(cover, title, artist, album = album, musicKey = musicKey) else albumArtInFlightKey = ""
                        }
                    }
                }.onFailure { albumArtInFlightKey = "" }
            }
        }
    }

    private fun requestQqAlbumCover(query: String, title: String, artist: String, album: String, musicKey: String, fallbackToAlbum: Boolean) {
        val url = "https://oiapi.net/api/QQMusicLyric?keyword=${URLEncoder.encode(query, "UTF-8")}&page=1&limit=8&type=json"
        val request = object : StringRequest(Request.Method.GET, url, { body: String ->
            runCatching {
                val songs = parseJsonResponse(body).optJSONArray("data")
                val song = songs?.let { array ->
                    (0 until array.length()).map { array.getJSONObject(it) }.filter { item ->
                        val itemAlbum = item.optJSONObject("album")?.optString("name") ?: item.optString("album")
                        exactAlbumMatch(itemAlbum, album)
                    }.maxByOrNull { item ->
                        val itemArtist = item.optJSONArray("singer")?.optString(0, "") ?: ""
                        coverMatchScore(item.optString("name"), itemArtist, item.optJSONObject("album")?.optString("name") ?: item.optString("album"), title, artist, album)
                    }
                }
                if (song == null && fallbackToAlbum) {
                    requestQqAlbumCover(album, title, artist, album, musicKey, false)
                } else {
                    val albumObject = song?.optJSONObject("album")
                    val albumMid = albumObject?.optString("mid")?.takeIf { it.isNotBlank() }
                        ?: song?.optString("albummid")?.takeIf { it.isNotBlank() }
                        ?: song?.optString("album_mid")?.takeIf { it.isNotBlank() }
                    if (albumMid == null) error("未找到专辑封面")
                    downloadCurrentAlbumArt(qqAlbumCoverUrl(albumMid), title, artist, album = album, musicKey = musicKey)
                }
            }.onFailure { albumArtInFlightKey = "" }
        }, { _: com.android.volley.VolleyError -> albumArtInFlightKey = "" }) {
            override fun getHeaders(): MutableMap<String, String> = hashMapOf("Referer" to "https://y.qq.com/", "User-Agent" to "Mozilla/5.0")
        }
        request.setShouldCache(false)
        queue.add(request)
    }

    private fun searchNeteaseAlbumCover(album: String, artist: String, title: String, musicKey: String) {
        if (album.isBlank()) {
            albumArtInFlightKey = ""
            return
        }
        val query = URLEncoder.encode(album, "UTF-8")
        cloudMusicRequest("/api/search/get?type=10&s=$query", musicKey, preserveStateOnError = true) { response ->
            runCatching {
                val albums = response.optJSONObject("result")?.optJSONArray("albums") ?: error("未找到专辑")
                val match = (0 until albums.length()).map { albums.getJSONObject(it) }.filter {
                    exactAlbumMatch(it.optString("name"), album)
                }.maxByOrNull { value ->
                    val albumArtist = value.optJSONArray("artists")?.optJSONObject(0)?.optString("name", "") ?: ""
                    artistMatchScore(albumArtist, artist)
                } ?: error("未找到匹配专辑")
                val id = match.optLong("id", -1L)
                check(id > 0L) { "专辑编号无效" }
                cloudMusicRequest("/api/album?id=$id", musicKey, preserveStateOnError = true) { detail ->
                    val cover = detail.optJSONObject("album")?.optString("picUrl")?.takeIf { it.isNotBlank() }
                        ?.replace("http://", "https://")
                        ?: match.optString("picUrl").takeIf { it.isNotBlank() }?.replace("http://", "https://")
                    if (cover != null) downloadCurrentAlbumArt(cover, title, artist, album = album, musicKey = musicKey) else albumArtInFlightKey = ""
                }
            }.onFailure { albumArtInFlightKey = "" }
        }
    }

    private fun downloadCurrentAlbumArt(
        url: String,
        title: String,
        artist: String,
        album: String = "",
        musicKey: String = currentMusic,
        saveToDisk: Boolean = settingsPrefs().getBoolean("save_album_art_automatically", true),
        expandAfterLoad: Boolean = false,
        onFailure: () -> Unit = {},
    ) {
        val request = ImageRequest(url, { bitmap ->
            Thread {
                val requestTrackKey = "$title\u0000$artist\u0000$album"
                runCatching {
                    if (!isCurrentAlbumArtTrack(title, artist, album, musicKey)) {
                        if (albumArtInFlightKey == requestTrackKey) albumArtInFlightKey = ""
                        return@runCatching
                    }
                    val prefs = settingsPrefs()
                    val edit = prefs.edit().remove("now_cover")
                    var savedFile: File? = null
                    if (saveToDisk) {
                        val directory = File("/sdcard/Music/Liri/.albumart")
                        check(directory.exists() || directory.mkdirs())
                        File(directory, ".nomedia").takeIf { !it.exists() }?.createNewFile()
                        val file = File(directory, "$title - $artist.png".replace(Regex("[\\\\/:*?\"<>|]"), "_"))
                        writeBitmapAtomically(bitmap, file)
                        savedFile = file
                        edit.putString("now_cover", file.absolutePath)
                    }
                    mainHandler.post {
                        if (!isCurrentAlbumArtTrack(title, artist, album, musicKey)) {
                            savedFile?.delete()
                            if (albumArtInFlightKey == requestTrackKey) albumArtInFlightKey = ""
                            return@post
                        }
                        if (!saveToDisk) CurrentAlbumArtMemory.put(title, artist, bitmap)
                        edit.putLong("album_art_version", System.currentTimeMillis())
                        if (expandAfterLoad) edit.putBoolean("show_large_now_playing", true)
                        edit.apply()
                        if (albumArtInFlightKey == requestTrackKey) albumArtInFlightKey = ""
                    }
                }.onFailure {
                    if (albumArtInFlightKey == requestTrackKey) albumArtInFlightKey = ""
                    mainHandler.post(onFailure)
                }
            }.start()
        }, 0, 0, ImageView.ScaleType.CENTER_CROP, Bitmap.Config.ARGB_8888, {
            albumArtInFlightKey = ""
            onFailure()
        })
        request.setShouldCache(false)
        queue.add(request)
    }

    private fun isCurrentAlbumArtTrack(title: String, artist: String, album: String, musicKey: String): Boolean {
        val prefs = settingsPrefs()
        return currentMusic == musicKey
            && prefs.getString("now_title", "") == title
            && prefs.getString("now_artist", "") == artist
            && (album.isBlank() || prefs.getString("now_album", "") == album)
    }

    private fun writeBitmapAtomically(bitmap: Bitmap, target: File) {
        val temporary = File(target.parentFile, ".${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 90, output)) { "封面编码失败" }
            }
            val moved = runCatching {
                Files.move(
                    temporary.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            }.getOrElse { temporary.renameTo(target) }
            check(moved) { "封面替换失败" }
        } finally {
            temporary.delete()
        }
    }

    private fun coverMatchScore(songTitle: String, songArtist: String, songAlbum: String, title: String, artist: String, album: String): Int {
        var score = 0
        if (songTitle.equals(title, ignoreCase = true)) score += 4 else if (songTitle.contains(title, true) || title.contains(songTitle, true)) score += 2
        score += artistMatchScore(songArtist, artist)
        if (exactAlbumMatch(songAlbum, album)) score += 3
        return score
    }

    private fun artistMatchScore(candidate: String, expected: String): Int = when {
        candidate.equals(expected, ignoreCase = true) -> 4
        candidate.contains(expected, ignoreCase = true) || expected.contains(candidate, ignoreCase = true) -> 2
        else -> 0
    }

    private fun exactAlbumMatch(candidate: String, expected: String): Boolean =
        expected.isNotBlank() && candidate.trim().replace(Regex("\\s+"), " ")
            .equals(expected.trim().replace(Regex("\\s+"), " "), ignoreCase = true)

    private fun qqAlbumCoverUrl(albumMid: String): String =
        "https://y.gtimg.cn/music/photo_new/T002R1500x1500M000$albumMid.jpg"

    private fun isNeteaseMusicPackage(packageName: String): Boolean = packageName.lowercase() in setOf(
        "com.netease.cloudmusic",
        "com.netease.cloudmusic.lite",
    )

    private fun scheduleEditorPause() {
        editorPauseRunnable?.let { mainHandler.removeCallbacks(it) }
        editorPauseRunnable = null
        val controller = observedController ?: return
        val state = controller.playbackState ?: return
        if (!editorPauseGuard.canPause(state.state == STATE_PLAYING)) return
        val duration = controller.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: return
        if (duration <= 0L) return
        val runnable = Runnable {
            val latest = observedController
            val latestState = latest?.playbackState
            if (latest != null && latest === controller
                && editorPauseGuard.canPause(latestState?.state == STATE_PLAYING)
            ) {
                editorPauseGuard.onPauseDispatched()
                latest.transportControls.pause()
            }
        }
        editorPauseRunnable = runnable
        mainHandler.postDelayed(runnable, editorPauseDelayMs(duration, state.position))
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        sbn?.let(::cacheNotificationIcon)
        mainHandler.postDelayed({ update() }, 80L)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        // activeNotifications 在移除回调返回前可能仍包含旧列表，稍后再读取以得到最新数量。
        mainHandler.postDelayed({ update() }, 80L)
    }

    override fun onNotificationRankingUpdate(rankingMap: RankingMap) {
        super.onNotificationRankingUpdate(rankingMap)
        // 用户修改通道重要性时可能没有新的通知发布或移除，仍需更新右移次数。
        mainHandler.post { applyOverlaySettings() }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        mainHandler.post { update() }
        // 服务刚连接时，系统可能还未完成媒体会话和通知列表的恢复；
        // 已在播放的歌曲未必会再次发送状态变化，因此只在启动阶段补几次短重试。
        listOf(300L, 1000L, 2000L, 4000L, 8000L).forEach { delayMs ->
            mainHandler.postDelayed({ update() }, delayMs)
        }
    }

    private fun update() {
        if (lyricWindow == null && Settings.canDrawOverlays(this)) showLyricWindow()
        applyOverlaySettings()
        val filtered = activeNotifications.filter { sbn ->
            val extras = sbn.notification.extras
            extras.getString("android.template") == "android.app.Notification\$MediaStyle"
                || extras.get("android.mediaSession") is MediaSession.Token
        }
        filtered.forEach(::cacheNotificationIcon)
        val prioritizedNotifications = filtered.sortedByDescending { notification ->
            notificationPlaybackState(notification) == STATE_PLAYING
        }
        // 同一播放器自然切歌时，媒体通知可能暂时仍带着上一首的标题；
        // 活跃媒体会话的 metadata 更新更及时，应优先用它刷新歌曲和歌词。
        val activeSessionMusicFound = runCatching {
            val manager = getSystemService(MediaSessionManager::class.java)
            manager.getActiveSessions(ComponentName(this, MainService::class.java))
                .sortedByDescending { it.playbackState?.state == STATE_PLAYING }
                .any { parseActiveSession(it) }
        }.getOrDefault(false)
        val musicFound = activeSessionMusicFound || prioritizedNotifications.any { parseNotification(it) }
        if (!musicFound) {
            lyricWindow?.hideLyric()
            clearPlayerState()
        } else {
            reloadLyricsAfterSongOffsetChange()
        }
    }

    private fun cacheNotificationIcon(sbn: StatusBarNotification) {
        runCatching {
            val drawable = sbn.notification.smallIcon?.loadDrawable(this) ?: return@runCatching
            val iconSize = maxOf(drawable.intrinsicWidth, drawable.intrinsicHeight, 48)
            val bitmap = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, iconSize, iconSize)
            drawable.draw(canvas)
            val file = File(filesDir, "notification_icon_${sbn.packageName.hashCode().toUInt().toString(16)}.png")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            settingsPrefs().edit()
                .putString("playback_notification_icon", file.absolutePath)
                .putString("playback_notification_package", sbn.packageName)
                .apply()
        }
    }

    private fun parseNotification(sbn: StatusBarNotification): Boolean {
        val map = sbn.notification.extras
        val mst = map.get("android.mediaSession") as? MediaSession.Token ?: return false
        val artistAndAlbum = map.get("android.text")?.toString()?.split(" - ") ?: emptyList()
        val controller = MediaController(this, mst)
        val notificationTitle = map.get("android.title")?.toString()?.takeIf { it.isNotBlank() }
            ?: controller.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: return false
        return parseController(controller, sbn.packageName, notificationTitle, artistAndAlbum)
    }

    private fun notificationPlaybackState(sbn: StatusBarNotification): Int {
        val token = sbn.notification.extras.get("android.mediaSession") as? MediaSession.Token ?: return 0
        return MediaController(this, token).playbackState?.state ?: 0
    }

    private fun parseActiveSession(controller: MediaController): Boolean {
        val metadata = controller.metadata ?: return false
        val title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: return false
        return parseController(controller, controller.packageName, title, emptyList())
    }

    private fun parseController(
        controller: MediaController,
        packageName: String,
        title: String,
        artistAndAlbum: List<String>,
    ): Boolean {
        val state = controller.playbackState ?: return false
        val metadata = controller.metadata
        if (!isMusicPlayback(packageName, metadata, artistAndAlbum)) return false
                val position = state.position
                val notificationArtist = artistAndAlbum.getOrNull(0)?.takeIf { it.isNotBlank() } ?: ""
                val notificationAlbum = artistAndAlbum.getOrNull(1) ?: ""
                val metadataTitle = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
                val metadataMatchesNotification = metadataTitle.isNullOrBlank() || metadataTitle == title
                val artist = if (metadataMatchesNotification) {
                    metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() } ?: notificationArtist
                } else notificationArtist
                val album = if (metadataMatchesNotification) {
                    metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() } ?: notificationAlbum
                } else notificationAlbum

                isPlaying = state.state == STATE_PLAYING
                val controllerChanged = observedSessionToken != controller.sessionToken
                val trackChanged = title != observedTitle || artist != observedArtist
                if (controllerChanged || trackChanged) editorPauseGuard.onPlaybackChanged()
                editorPauseGuard.onPlaybackStateChanged(isPlaying)
                settingsPrefs().edit()
                    .putString("playback_title", title)
                    .putString("playback_artist", artist)
                    .putString("playback_package", packageName)
                    .putLong("playback_position_ms", state.position.coerceAtLeast(0L))
                    .putLong("playback_duration_ms", metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L)
                    .putLong("playback_updated_elapsed", SystemClock.elapsedRealtime())
                    .putBoolean("playback_is_playing", isPlaying)
                    .apply()
                observedTitle = title
                observedArtist = artist
                observedAlbum = album
                observedPackageName = packageName
                if (controllerChanged) {
                    observedController?.unregisterCallback(mediaControllerCallback)
                    observedSessionToken = controller.sessionToken
                    observedController = controller
                    controller.registerCallback(mediaControllerCallback)
                }
                scheduleEditorPause()
                val cover = if (metadataMatchesNotification) {
                    metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                        ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                } else null
                publishPlayer(title, artist, album, null, cover)
                mainHandler.postDelayed({ refreshObservedCover(controller.sessionToken, title, artist, album) }, 350)
                mainHandler.postDelayed({ refreshObservedCover(controller.sessionToken, title, artist, album) }, 1000)

                refreshLyrics(title, artist, album, position)
                if (isPlaying) lyricWindow?.showLyric() else lyricWindow?.hideLyric(clearCurrent = false)
                return true
    }

    private fun isMusicPlayback(packageNameValue: String, metadata: MediaMetadata?, artistAndAlbum: List<String>): Boolean {
        val packageName = packageNameValue.lowercase()
        val telegramPackages = setOf(
            "org.telegram.messenger",
            "org.telegram.messenger.beta",
            "org.telegram.messenger.web",
            "org.thunderdog.challegram",
        )
        val videoPackages = setOf(
            "com.google.android.youtube",
            "com.google.android.apps.youtube.music.video",
            "tv.danmaku.bili",
            "com.bilibili.app.in",
            "com.tencent.qqlive",
            "com.youku.phone",
            "com.iqiyi.iqiyi",
            "com.ss.android.ugc.aweme",
            "com.smile.gifmaker",
            "com.kuaishou.nebula",
            "com.mxtech.videoplayer.ad",
        )
        if (videoPackages.contains(packageName)) return false
        if (telegramPackages.contains(packageName)) return true
        val mediaUri = metadata?.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)?.lowercase() ?: ""
        if (mediaUri.endsWith(".mp4") || mediaUri.endsWith(".mkv") || mediaUri.endsWith(".webm") || mediaUri.endsWith(".avi")) return false
        val hasMusicMetadata = !metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).isNullOrBlank()
            || !metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM).isNullOrBlank()
            || !metadata?.getString(MediaMetadata.METADATA_KEY_GENRE).isNullOrBlank()
        return hasMusicMetadata || artistAndAlbum.size > 1
    }

    private fun isQqMusicPackage(packageName: String): Boolean = packageName.lowercase() in setOf(
        "com.tencent.qqmusic",
        "com.meizu.media.music",
    )

    private fun clearPlayerState() {
        if (currentMusic.isEmpty() && settingsPrefs().getString("now_title", "").isNullOrEmpty()) return
        currentMusic = ""
        currentMusicLyrics.clear()
        currentLine = ""
        nextLine = ""
        activeResultId = -1
        requestedResultId = -1
        publishedPlayerKey = ""
        observedController?.unregisterCallback(mediaControllerCallback)
        observedController = null
        observedSessionToken = null
        settingsPrefs().edit()
            .remove("now_title")
            .remove("now_artist")
            .remove("now_album")
            .remove("now_cover")
            .remove("now_cover_version")
            .remove("now_lyric_current")
            .remove("now_lyric_next")
            .remove("now_lyric_progress")
            .remove("lyric_search_results")
            .remove("selected_lyric_id")
            .putBoolean("lyric_manual_search", false)
            .apply()
    }

    private fun showMessage(message: String) {
        currentMusicLyrics.clear()
        currentMusicLyrics.put(0, currentMusic)
        currentMusicLyrics.put(Int.MAX_VALUE, message)
        settingsPrefs().edit().putString("now_lyric_current", "").putString("now_lyric_next", message).apply()
        lyricWindow?.hideLyric()
    }

    private fun showNoLyrics(title: String, artist: String, message: String) {
        val prefs = settingsPrefs()
        if (prefs.getBoolean("save_lyrics_automatically", true)
            || prefs.getBoolean("lyric_selection_manual", false)
            || prefs.getBoolean("lyric_manual_search", false)
        ) {
            saveLrc(title, artist, "")
        }
        prefs.edit()
            .remove("current_lyric_source")
            .remove("current_lyric_source_key")
            .putString("current_lyric_loaded_key", currentMusic)
            .apply()
        showMessage(message)
    }

    private fun cloudMusicRequest(
        route: String,
        musicKey: String? = null,
        requestToken: Int? = null,
        preserveStateOnError: Boolean = false,
        callback: (JSONObject) -> Unit,
    ) {
        val request = JsonObjectRequest(
            Request.Method.GET,
            "https://music.163.com$route",
            null,
            Response.Listener<JSONObject> { callback(it) },
            Response.ErrorListener { e ->
                if (preserveStateOnError) {
                    albumArtInFlightKey = ""
                    return@ErrorListener
                }
                if (musicKey != null && musicKey != currentMusic) return@ErrorListener
                if (requestToken != null) {
                    if (requestToken != lyricSearchRequestToken || requestToken == lyricSearchHandledToken) return@ErrorListener
                    lyricSearchHandledToken = requestToken
                    lyricSearchInFlightKey = ""
                }
                currentMusic = ""
                settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                showMessage("歌词获取失败，正在重试…")
                showSearchToast("歌词搜索失败：${e.networkResponse?.statusCode ?: "网络错误"}")
                Log.e("musicRequest", e.toString())
            }
        )
        queue.add(request)
    }

    private fun showSearchToast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private fun parseJsonResponse(body: String): JSONObject {
        val start = body.indexOf('{')
        val end = body.lastIndexOf('}')
        check(start >= 0 && end > start) { "响应不是 JSON 对象" }
        return JSONObject(body.substring(start, end + 1))
    }

    private fun refreshLyrics(title: String, artist: String, album: String, position: Long) {
        val nameIdentifier = "$title - $artist"
        val forceSearch = settingsPrefs().getBoolean("lyric_force_search", false)
        val hadCurrentTrack = currentMusic.isNotBlank()
        val trackChanged = currentMusic != nameIdentifier

        if (currentMusic != nameIdentifier || forceSearch) {
            lyricBoundaryRunnable?.let { mainHandler.removeCallbacks(it) }
            lyricBoundaryRunnable = null
            currentMusic = nameIdentifier
            if (!forceSearch) {
                currentLine = ""
                nextLine = ""
                currentLineStartMs = Long.MIN_VALUE
                settingsPrefs().edit()
                    .putString("now_lyric_current", "")
                    .putString("now_lyric_next", "")
                    .putFloat("now_lyric_progress", 0f)
                    .putLong("now_lyric_start_elapsed", 0L)
                    .putLong("now_lyric_duration_ms", 0L)
                    .apply()
            }
            activeResultId = -1
            requestedResultId = -1
            val prefs = settingsPrefs()
            prefs.edit().remove("selected_lyric_id")
                .remove("lyric_search_source_key")
                .putBoolean("lyric_selection_manual", false)
                .putBoolean("lyric_manual_search", forceSearch)
                .putBoolean("lyric_force_search", false)
                .putString("lyric_search_query", if (forceSearch) prefs.getString("lyric_search_query", "") ?: "" else defaultLyricSearchQuery(title, artist))
                .putString("lyric_search_results", "[]")
                .apply()
            if (!forceSearch) showMessage("正在获取歌词…")

            // 自然切歌时先读取本地文件，避免无意义的搜索请求阻塞已经保存的歌词。
            val localFile = File("/sdcard/Music/Liri", lrcName(title, artist))
            val local = if (forceSearch) null else readLrc(title, artist)
            if (!forceSearch && localFile.isFile && local == null) {
                settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                showMessage("本地歌词读取失败")
                return
            }
            if (local != null) {
                settingsPrefs().edit()
                    .putString("current_lyric_source", local)
                    .putString("current_lyric_source_key", currentMusic)
                    .apply()
                parseLyrics(local)
                settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                // 已有歌曲自然切换时，媒体会话可能暂时返回上一首的位置；服务首次启动时则必须使用当前真实位置。
                val lyricPosition = if (trackChanged && hadCurrentTrack) 0L else position
                refreshLyrics(title, artist, album, lyricPosition)
                return
            }

            settingsPrefs().edit().putBoolean("lyric_searching", true).apply()
            val musicBeforeRequest = currentMusic
            val preserveLocalLyric = File("/sdcard/Music/Liri", lrcName(title, artist)).isFile
            val searchQuery = settingsPrefs().getString("lyric_search_query", "")?.trim().takeUnless { it.isNullOrBlank() } ?: "$title $artist"
            val searchKey = "$musicBeforeRequest\u0000$searchQuery"
            if (lyricSearchInFlightKey == searchKey) return
            val requestToken = ++lyricSearchRequestToken
            lyricSearchInFlightKey = searchKey
            val searchSource = if (forceSearch) {
                settingsPrefs().getString("lyric_search_source", defaultLyricSearchSource()) ?: defaultLyricSearchSource()
            } else {
                defaultLyricSearchSource()
            }
            settingsPrefs().edit()
                .putString("lyric_search_source", searchSource)
                .putString("lyric_search_source_key", currentMusic)
                .apply()
            if (searchSource == "qq") {
                searchQqLyrics(searchQuery, musicBeforeRequest, requestToken, title, artist, album, preserveLocalLyric)
                return
            }
            cloudMusicRequest(
                "/api/search/get?type=1&s=${URLEncoder.encode(searchQuery, "UTF-8")}",
                musicBeforeRequest,
                requestToken,
            ) { res ->
                if (musicBeforeRequest != currentMusic
                    || requestToken != lyricSearchRequestToken
                    || requestToken == lyricSearchHandledToken
                ) return@cloudMusicRequest
                lyricSearchHandledToken = requestToken
                lyricSearchInFlightKey = ""
                runCatching {
                    val songs = res.optJSONObject("result")?.optJSONArray("songs")
                    if (songs == null || songs.length() == 0) {
                        settingsPrefs().edit().putBoolean("lyric_searching", false).putString("lyric_search_results", "[]").apply()
                        showMessage("找不到歌词")
                        showSearchToast("未找到歌词搜索结果")
                        return@runCatching
                    }
                    val results = org.json.JSONArray()
                    val songItems = (0 until songs.length()).map { songs.getJSONObject(it) }.sortedWith(
                        compareByDescending<JSONObject> { song ->
                            val songArtist = song.optJSONArray("artists")?.optJSONObject(0)?.optString("name", "") ?: ""
                            songArtist.equals(artist, ignoreCase = true) || songArtist.contains(artist, ignoreCase = true) || artist.contains(songArtist, ignoreCase = true)
                        }
                    )
                    for (song in songItems.take(8)) {
                        val albumObject = song.optJSONObject("album")
                        val coverUrl = (albumObject?.optString("picUrl")?.takeIf { it.isNotBlank() }
                            ?: song.optString("picUrl").takeIf { it.isNotBlank() }
                            ?: "").replace("http://", "https://")
                        results.put(JSONObject()
                            .put("id", song.getLong("id"))
                            .put("key", song.getLong("id").toString())
                            .put("title", song.optString("name"))
                            .put("artist", song.optJSONArray("artists")?.optJSONObject(0)?.optString("name", artist) ?: artist)
                            .put("album", albumObject?.optString("name", album) ?: album)
                            .put("cover", coverUrl))
                    }
                    val selectedId = if (preserveLocalLyric) -1L else {
                        val selected = settingsPrefs().getLong("selected_lyric_id", -1L)
                        if ((0 until results.length()).any { results.getJSONObject(it).getLong("id") == selected }) selected else results.getJSONObject(0).getLong("id")
                    }
                    settingsPrefs().edit()
                        .putString("lyric_search_results", results.toString())
                        .putString("lyric_search_source", "netease")
                        .putString("selected_lyric_key", if (preserveLocalLyric) "" else selectedId.toString())
                        .putLong("selected_lyric_id", selectedId)
                        .putBoolean("lyric_searching", false)
                        .apply()
                    showSearchToast("找到 ${results.length()} 条歌词搜索结果")
                    if (!preserveLocalLyric) {
                        fetchLyrics(settingsPrefs().getLong("selected_lyric_id", -1L), musicBeforeRequest, title, artist)
                    }
                }.onFailure { error ->
                    settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                    showMessage("歌词搜索结果解析失败")
                    showSearchToast("歌词搜索出错：${error.message ?: "结果格式错误"}")
                    Log.e("lyricSearch", "parse search response failed", error)
                }
            }
        } else {
            val selected = settingsPrefs().getLong("selected_lyric_id", activeResultId.toLong())
            if (selected > 0 && selected.toInt() != activeResultId && selected.toInt() != requestedResultId) {
                fetchLyrics(selected, currentMusic, title, artist)
            }
            var currentLine: String? = null
            var nextLine: String? = null
            var currentIndex = -1
            for (index in 0 until currentMusicLyrics.size()) {
                if (currentMusicLyrics.keyAt(index) <= position) {
                    currentIndex = index
                    currentLine = currentMusicLyrics.valueAt(index)
                } else if (currentIndex >= 0) {
                    nextLine = currentMusicLyrics.valueAt(index)
                    break
                }
            }
            val firstLineBeforePlayback = if (currentLine == null && currentMusicLyrics.size() > 0) currentMusicLyrics.valueAt(0) else ""
            val progress = if (currentIndex >= 0 && currentIndex + 1 < currentMusicLyrics.size()) {
                val start = currentMusicLyrics.keyAt(currentIndex)
                val end = currentMusicLyrics.keyAt(currentIndex + 1)
                if (end > start) ((position - start).toFloat() / (end - start)).coerceIn(0f, 1f) else 0f
            } else 0f
            val lineStart = if (currentIndex >= 0) currentMusicLyrics.keyAt(currentIndex).toLong() else position
            val lineEnd = if (currentIndex >= 0 && currentIndex + 1 < currentMusicLyrics.size()) {
                currentMusicLyrics.keyAt(currentIndex + 1).toLong()
            } else {
                observedController?.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > lineStart } ?: lineStart
            }
            val hasNextTimestamp = currentIndex >= 0 && currentIndex + 1 < currentMusicLyrics.size()
            updateLyric(
                currentLine ?: "",
                nextLine ?: firstLineBeforePlayback,
                progress,
                if (hasNextTimestamp) (lineEnd - lineStart).coerceAtLeast(0L) else 0L,
                SystemClock.elapsedRealtime() - (position - lineStart),
                lineStart,
            )
            if (isPlaying) {
                val nextTime = when {
                    currentIndex >= 0 && currentIndex + 1 < currentMusicLyrics.size() ->
                        currentMusicLyrics.keyAt(currentIndex + 1)
                    currentIndex < 0 && currentMusicLyrics.size() > 0 ->
                        currentMusicLyrics.keyAt(0)
                    else -> Int.MAX_VALUE
                }
                if (nextTime != Int.MAX_VALUE && nextTime > position) {
                    scheduleLyricBoundary(title, artist, album, nextTime, position)
                }
            }
        }
    }

    private fun searchQqLyrics(
        query: String,
        musicBeforeRequest: String,
        requestToken: Int,
        title: String,
        artist: String,
        album: String,
        preserveLocalLyric: Boolean,
    ) {
        val url = "https://oiapi.net/api/QQMusicLyric?keyword=${URLEncoder.encode(query, "UTF-8")}&page=1&limit=8&type=json"
        val request = object : StringRequest(
            Request.Method.GET,
            url,
            { body ->
                if (musicBeforeRequest == currentMusic && requestToken == lyricSearchRequestToken && requestToken != lyricSearchHandledToken) {
                    lyricSearchHandledToken = requestToken
                    lyricSearchInFlightKey = ""
                    runCatching {
                    val root = parseJsonResponse(body)
                    val songs = root.optJSONArray("data")
                    if (songs == null || songs.length() == 0) error("未找到歌曲")
                    val results = JSONArray()
                    for (index in 0 until minOf(8, songs.length())) {
                        val song = songs.getJSONObject(index)
                        val singer = song.optJSONArray("singer")?.optString(0, artist) ?: artist
                        val albumObject = song.optJSONObject("album")
                        val albumName = albumObject?.optString("name")?.takeIf { it.isNotBlank() }
                            ?: song.optString("album", album)
                        val albumMid = albumObject?.optString("mid")?.takeIf { it.isNotBlank() }
                            ?: song.optString("albummid").takeIf { it.isNotBlank() }
                            ?: song.optString("album_mid").takeIf { it.isNotBlank() }
                        results.put(JSONObject()
                            .put("id", song.optLong("id", index.toLong()))
                            .put("key", song.optString("mid"))
                            .put("title", song.optString("name", title))
                            .put("artist", singer)
                            .put("album", albumName)
                            .put("cover", if (albumMid != null) qqAlbumCoverUrl(albumMid) else ""))
                    }
                    val selectedId = if (preserveLocalLyric) -1L else results.getJSONObject(0).getLong("id")
                    val selectedKey = if (preserveLocalLyric) "" else results.getJSONObject(0).getString("key")
                    settingsPrefs().edit()
                        .putString("lyric_search_results", results.toString())
                        .putString("lyric_search_source", "qq")
                        .putLong("selected_lyric_id", selectedId)
                        .putString("selected_lyric_key", selectedKey)
                        .putBoolean("lyric_searching", false)
                        .apply()
                    showSearchToast("找到 ${results.length()} 条 QQ 歌词搜索结果")
                    if (!preserveLocalLyric) fetchLyrics(selectedId, musicBeforeRequest, title, artist)
                    }.onFailure { error ->
                        settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                        showSearchToast("QQ 歌词搜索失败：${error.message ?: "结果格式错误"}")
                        Log.e("qqLyricSearch", "parse search response failed", error)
                    }
                }
            },
            { error ->
                if (requestToken == lyricSearchRequestToken && requestToken != lyricSearchHandledToken) {
                    lyricSearchHandledToken = requestToken
                    lyricSearchInFlightKey = ""
                    settingsPrefs().edit().putBoolean("lyric_searching", false).apply()
                    showSearchToast("QQ 歌词搜索失败：${error.networkResponse?.statusCode ?: "网络错误"}")
                }
            },
        ) {
            override fun getHeaders(): MutableMap<String, String> = hashMapOf("Referer" to "https://y.qq.com/", "User-Agent" to "Mozilla/5.0")
        }
        request.setShouldCache(false)
        queue.add(request)
    }

    private fun defaultLyricSearchSource(): String = if (isQqMusicPackage(observedPackageName)) "qq" else "netease"

    private fun scheduleLyricBoundary(title: String, artist: String, album: String, nextTime: Int, position: Long) {
        if (!isPlaying) return
        lyricBoundaryRunnable?.let { mainHandler.removeCallbacks(it) }
        val delay = (nextTime.toLong() - position).coerceAtLeast(1L)
        val musicAtSchedule = currentMusic
        val task = Runnable {
            lyricBoundaryRunnable = null
            if (currentMusic != musicAtSchedule) return@Runnable
            // 使用时间轴边界，避免播放器回调位置滞后导致换句延迟。
            refreshLyrics(title, artist, album, nextTime.toLong())
        }
        lyricBoundaryRunnable = task
        mainHandler.postDelayed(task, delay)
    }

    private fun fetchLyrics(
        id: Long,
        musicBeforeRequest: String,
        title: String,
        artist: String,
        previewOnly: Boolean = false,
        sourceOverride: String? = null,
        keyOverride: String? = null,
    ) {
        requestedResultId = id.toInt()
        val prefs = settingsPrefs()
        val source = sourceOverride ?: prefs.getString("lyric_search_source", "netease") ?: "netease"
        val remoteKey = keyOverride ?: prefs.getString("selected_lyric_key", id.toString()) ?: id.toString()
        val local = if (prefs.getBoolean("lyric_selection_manual", false)) null else readLrc(title, artist)
        if (local != null) {
            if (musicBeforeRequest == currentMusic) {
                activeResultId = id.toInt()
                settingsPrefs().edit()
                    .putString("current_lyric_source", local)
                    .putString("current_lyric_source_key", currentMusic)
                    .apply()
                if (previewOnly) {
                    settingsPrefs().edit().putString("preview_lyric", local).putLong("preview_lyric_version", System.currentTimeMillis()).apply()
                } else {
                    parseLyrics(local)
                    refreshCurrentLyricDisplay()
                }
            }
            return
        }
        if (source == "qq") {
            fetchQqLyric(remoteKey, id, musicBeforeRequest, title, artist, previewOnly)
            return
        }
        cloudMusicRequest("/api/song/media?id=$id", musicBeforeRequest) { res ->
            if (musicBeforeRequest != currentMusic) return@cloudMusicRequest
            if (res.has("lyric")) {
                val lyric = res.getString("lyric")
                if (previewOnly) {
                    prefs.edit().putString("preview_lyric", lyric).putLong("preview_lyric_version", System.currentTimeMillis()).apply()
                    return@cloudMusicRequest
                }
                activeResultId = id.toInt()
                prefs.edit()
                    .putString("current_lyric_source", lyric)
                    .putString("current_lyric_source_key", currentMusic)
                    .apply()
                if (prefs.getBoolean("save_lyrics_automatically", true)
                    || prefs.getBoolean("lyric_selection_manual", false)
                    || prefs.getBoolean("lyric_manual_search", false)
                ) {
                    val currentTitle = prefs.getString("now_title", title)?.takeIf { it.isNotBlank() } ?: title
                    val currentArtist = prefs.getString("now_artist", artist)?.takeIf { it.isNotBlank() } ?: artist
                    saveLrc(currentTitle, currentArtist, lyric)
                }
                parseLyrics(lyric)
                refreshCurrentLyricDisplay()
            } else showNoLyrics(title, artist, "歌曲无歌词")
        }
    }

    private fun fetchQqLyric(songMid: String, id: Long, musicBeforeRequest: String, title: String, artist: String, previewOnly: Boolean = false) {
        val url = "https://oiapi.net/api/QQMusicLyric?id=${URLEncoder.encode(songMid, "UTF-8")}&format=lrc&type=json"
        val request = object : StringRequest(Request.Method.GET, url, { body ->
            if (musicBeforeRequest == currentMusic) runCatching {
                val json = parseJsonResponse(body)
                val lyric = normalizeQqLyric(json.optJSONObject("data")?.optString("conteng")?.takeIf { it.isNotBlank() }
                    ?: json.optString("message").takeIf { it.contains("[") && it.isNotBlank() }
                    ?: error("歌曲无歌词"))
                if (previewOnly) {
                    settingsPrefs().edit().putString("preview_lyric", lyric).putLong("preview_lyric_version", System.currentTimeMillis()).apply()
                    return@runCatching
                }
                activeResultId = id.toInt()
                settingsPrefs().edit()
                    .putString("current_lyric_source", lyric)
                    .putString("current_lyric_source_key", currentMusic)
                    .apply()
                val prefs = settingsPrefs()
                if (prefs.getBoolean("save_lyrics_automatically", true) || prefs.getBoolean("lyric_selection_manual", false) || prefs.getBoolean("lyric_manual_search", false)) {
                    val currentTitle = prefs.getString("now_title", title)?.takeIf { it.isNotBlank() } ?: title
                    val currentArtist = prefs.getString("now_artist", artist)?.takeIf { it.isNotBlank() } ?: artist
                    saveLrc(currentTitle, currentArtist, lyric)
                }
                parseLyrics(lyric)
                refreshCurrentLyricDisplay()
            }.onFailure { showMessage("歌曲无歌词") }
        }, { error ->
            if (musicBeforeRequest == currentMusic) showSearchToast("QQ 歌词获取失败：${error.networkResponse?.statusCode ?: "网络错误"}")
        }) {
            override fun getHeaders(): MutableMap<String, String> = hashMapOf("Referer" to "https://y.qq.com/", "User-Agent" to "Mozilla/5.0")
        }
        request.setShouldCache(false)
        queue.add(request)
    }

    private fun publishPlayer(title: String, artist: String, album: String, icon: Icon?, metadataBitmap: Bitmap?) {
        val prefs = settingsPrefs()
        val playerKey = "$title\u0000$artist\u0000$album"
        if (publishedPlayerKey == playerKey && prefs.getString("now_cover", null) != null) return
        publishedPlayerKey = playerKey
        val edit = prefs.edit().putString("now_title", title).putString("now_artist", artist).putString("now_album", album).remove("now_cover")
        runCatching {
            val drawable = icon?.loadDrawable(this)
            val bitmap = (drawable as? BitmapDrawable)?.bitmap ?: metadataBitmap ?: return@runCatching
            val file = File(filesDir, "album_cover_${playerKey.hashCode().toUInt().toString(16)}.png")
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
            edit.putString("now_cover", file.absolutePath).putLong("now_cover_version", System.currentTimeMillis())
        }
        edit.putLong("now_cover_version", System.currentTimeMillis())
        edit.apply()
    }

    private fun refreshObservedCover(token: MediaSession.Token, title: String, artist: String, album: String) {
        if (observedSessionToken != token || observedTitle != title) return
        val metadata = observedController?.metadata ?: return
        if (metadata.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim() != title.trim()) return
        val cover = metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: return
        publishPlayer(title, artist, album, null, cover)
    }

    private fun extractIcon(extras: android.os.Bundle): Icon? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= 33) extras.getParcelable("android.largeIcon", Icon::class.java)
            else @Suppress("DEPRECATION") extras.getParcelable("android.largeIcon") as? Icon
        }.getOrNull()
    }

    private fun lrcName(title: String, artist: String) = "$title - $artist.lrc".replace(Regex("[\\\\/:*?\"<>|]"), "_")

    private fun normalizeQqLyric(lyrics: String): String {
        return if (lyrics.trim() == "[00:00:00]此歌曲为没有填词的纯音乐，请您欣赏") "" else lyrics
    }

    private fun readLrc(title: String, artist: String): String? = runCatching {
        val name = lrcName(title, artist)
        File("/sdcard/Music/Liri", name).takeIf { it.isFile }?.readText()
    }.getOrNull()

    private fun saveLrc(title: String, artist: String, lyric: String) {
        runCatching {
            val name = lrcName(title, artist)
            val dir = File("/sdcard/Music/Liri")
            check(dir.exists() || dir.mkdirs()) { "Cannot create lyric directory: ${dir.absolutePath}" }
            check(dir.isDirectory) { "Lyric path is not a directory: ${dir.absolutePath}" }
            FileOutputStream(File(dir, name), false).bufferedWriter().use { writer -> writer.write(lyric) }
        }.onFailure { Log.w("Liri", "save lrc failed", it) }
    }

    private fun parseLyrics(lyrics: String) {
        Log.d("parseLyrics", lyrics)
        currentMusicLyrics.clear()
        currentLine = ""
        nextLine = ""
        currentLineStartMs = Long.MIN_VALUE
        val parsed = parseLyricText(lyrics)
        loadedSongOffsetMs = lyricOffsetMs(lyrics)
        settingsPrefs().edit().putInt("current_song_offset_ms", loadedSongOffsetMs).apply()
        parsed.forEach { currentMusicLyrics.append(it.timeMs, it.text) }
        settingsPrefs().edit().putString("current_lyric_loaded_key", currentMusic).apply()
    }

    private fun reloadLyricsAfterSongOffsetChange() {
        if (currentMusic.isBlank()) return
        val requested = settingsPrefs().getInt("current_song_offset_ms", loadedSongOffsetMs)
            .coerceIn(-30000, 30000)
        if (requested == loadedSongOffsetMs) return
        val separator = currentMusic.lastIndexOf(" - ")
        if (separator <= 0) return
        val title = currentMusic.substring(0, separator)
        val artist = currentMusic.substring(separator + 3)
        val prefs = settingsPrefs()
        val source = readLrc(title, artist) ?: prefs.getString("current_lyric_source", null)
            ?.takeIf { prefs.getString("current_lyric_source_key", null) == currentMusic }
            ?: return
        val updated = withOffsetTag(source, requested)
        saveLrc(title, artist, updated)
        parseLyrics(updated)
        currentLine = ""
        nextLine = ""
    }

    private fun withOffsetTag(lyrics: String, offsetMs: Int): String {
        val tag = "[offset:$offsetMs]"
        return if (Regex("(?im)^\\[offset:[+-]?\\d+\\]").containsMatchIn(lyrics)) {
            lyrics.replace(Regex("(?im)^\\[offset:[+-]?\\d+\\]"), tag)
        } else {
            "$tag\n$lyrics"
        }
    }

    private var currentLyricProgress = -1f

    private fun updateLyric(line: String, next: String, progress: Float = 0f, durationMs: Long = 0L, startElapsed: Long = 0L, lineStartMs: Long = Long.MIN_VALUE) {
        val lineChanged = currentLine != line || nextLine != next || currentLineStartMs != lineStartMs
        if (lineChanged || kotlin.math.abs(currentLyricProgress - progress) >= 0.01f) {
            currentLine = line
            nextLine = next
            currentLineStartMs = lineStartMs
            currentLyricProgress = progress
            val edit = settingsPrefs().edit()
                .putString("now_lyric_current", line)
                .putString("now_lyric_next", next)
                .putFloat("now_lyric_progress", progress)
            if (lineChanged) {
                edit.putLong("now_lyric_start_elapsed", startElapsed)
                    .putLong("now_lyric_duration_ms", durationMs)
            }
            edit.apply()
            Log.d("updateLyric", currentLine)
            if (lineChanged) {
                if (isPlaying) lyricWindow?.setLyric(line, next, lineStartMs)
                else lyricWindow?.hideLyric(clearCurrent = false)
            }
        }
    }

    private fun refreshCurrentLyricDisplay() {
        if (currentMusic.isBlank()) return
        val separator = currentMusic.lastIndexOf(" - ")
        if (separator <= 0) return
        val title = currentMusic.substring(0, separator)
        val artist = currentMusic.substring(separator + 3)
        refreshLyrics(
            title,
            artist,
            observedAlbum,
            observedController?.playbackState?.position ?: 0L,
        )
    }

    private fun showLyricWindow() {
        if (lyricWindow != null) return
        val view = LyricWindow(this)
        val prefs = settingsPrefs()
        val screenWidth = resources.displayMetrics.widthPixels
        val screenWidthDp = (screenWidth / resources.displayMetrics.density).toInt()
        val (left, width) = overlayHorizontalBounds(prefs)
        val params = WindowManager.LayoutParams(
            width, dp(32),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = left
            // 系统状态栏无法被悬浮窗覆盖，顶部从状态栏底部按设置值偏移。
            y = topSettingPx(prefs)
        }
        overlayParams = params
        view.setFontSize(styleInt(prefs, KEY_FONT_ENABLED, KEY_FONT, DEFAULT_FONT, 10, 18).toFloat())
        view.setAnimation(
            styleInt(prefs, KEY_ANGLE_ENABLED, KEY_ANGLE, DEFAULT_ANGLE, 0, 360).toFloat(),
            styleInt(prefs, KEY_DISTANCE_ENABLED, KEY_DISTANCE, DEFAULT_DISTANCE, 8, 64),
            animationDuration(prefs),
        )
        view.setShadow(
            styleInt(prefs, KEY_SHADOW_DIRECTION_ENABLED, KEY_SHADOW_DIRECTION, DEFAULT_SHADOW_DIRECTION, 0, 360).toFloat(),
            styleInt(prefs, KEY_SHADOW_RADIUS_ENABLED, KEY_SHADOW_RADIUS, DEFAULT_SHADOW_RADIUS, 0, 12),
        )
        runCatching { windowManager.addView(view, params); lyricWindow = view }
            .onFailure { Log.w("LyricWindow", "overlay unavailable", it) }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id != 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun statusBarHeightDp(): Int = (statusBarHeight() / resources.displayMetrics.density).toInt()

    private fun topSettingPx(prefs: android.content.SharedPreferences): Int {
        val height = resources.displayMetrics.heightPixels.coerceAtLeast(1)
        val defaultTop = (statusBarHeight() - dp(20)).coerceAtLeast(0)
        val percent = if (prefs.getBoolean(KEY_TOP_ENABLED, false) && prefs.contains(KEY_TOP)) {
            prefs.getInt("overlay_top_percent_tenths", 0) / 10f
        } else if (prefs.contains("overlay_top_percent")) {
            prefs.getInt("overlay_top_percent", 0).toFloat()
        } else {
            val legacyDp = prefs.getInt("overlay_top_dp", -1)
            if (legacyDp >= 0) dp(legacyDp) * 100f / height else defaultTop * 100f / height
        }
        // 0% 对应屏幕最顶部；滑块以 0.1% 为单位，最大值为 10%。
        val topPercent = percent.coerceIn(0f, 10f)
        return (height * topPercent / 100f).roundToInt().coerceIn(0, height)
    }

    private fun styleInt(
        prefs: android.content.SharedPreferences,
        enabledKey: String,
        valueKey: String,
        default: Int,
        min: Int,
        max: Int,
    ): Int = if (prefs.getBoolean(enabledKey, false)) {
        prefs.getInt(valueKey, default).coerceIn(min, max)
    } else {
        default
    }

    private fun animationDuration(prefs: android.content.SharedPreferences): Int {
        val value = styleInt(prefs, KEY_DURATION_ENABLED, KEY_DURATION, DEFAULT_DURATION, 50, 600)
        return ((value + 25) / 50 * 50).coerceIn(50, 600)
    }

    private fun isMediaNotification(sbn: StatusBarNotification): Boolean {
        val extras = sbn.notification.extras
        return extras.getString("android.template") == "android.app.Notification\$MediaStyle"
            || extras.get("android.mediaSession") is MediaSession.Token
            || sbn.notification.category == Notification.CATEGORY_TRANSPORT
            || (observedPackageName.isNotBlank() && sbn.packageName == observedPackageName)
    }

    private fun isSilentNotification(sbn: StatusBarNotification, rankings: RankingMap): Boolean {
        val extras = sbn.notification.extras
        if (extras.getBoolean("android.isSilent", false) || extras.getBoolean("android.silent", false)) return true
        val ranking = Ranking()
        if (rankings.getRanking(sbn.key, ranking)) {
            // Ranking 提供该通知所属应用的实际重要性；本应用的 NotificationManager
            // 只能查询本应用的通道，不能用于判断其他应用的通知。
            return ranking.isAmbient || ranking.importance < NotificationManager.IMPORTANCE_DEFAULT
        }
        return sbn.notification.priority < Notification.PRIORITY_DEFAULT
    }

    private fun otherNotificationCount(): Int {
        val rankings = currentRanking
        return activeNotifications.count { !isMediaNotification(it) && !isSilentNotification(it, rankings) }
    }

    private fun overlayHorizontalBounds(prefs: android.content.SharedPreferences): Pair<Int, Int> {
        val screenWidth = resources.displayMetrics.widthPixels
        val screenWidthDp = (screenWidth / resources.displayMetrics.density).toInt()
        val maxLeftDp = (screenWidthDp - 100).coerceAtLeast(0)
        val baseLeft = dp(styleInt(prefs, KEY_LEFT_ENABLED, KEY_LEFT, DEFAULT_LEFT, 0, maxLeftDp))
        val baseWidth = dp(styleInt(prefs, KEY_WIDTH_ENABLED, KEY_WIDTH, DEFAULT_WIDTH, 100, screenWidthDp))
            .coerceAtMost(screenWidth - baseLeft)
        val count = otherNotificationCount()
        val firstShift = if (prefs.getBoolean("overlay_shift_on_notification", false)) prefs.getInt("overlay_shift_on_notification_dp", 0).coerceIn(0, 128) else 0
        val eachShift = if (prefs.getBoolean("overlay_shift_each_notification", false)) prefs.getInt("overlay_shift_each_notification_dp", 0).coerceIn(0, 128) else 0
        val requestedShift = if (count > 0) {
            dp(firstShift + (count - 1) * eachShift)
        } else {
            0
        }
        val maxShift = (baseWidth - dp(100)).coerceAtLeast(0)
            .coerceAtMost((screenWidth - baseLeft - dp(100)).coerceAtLeast(0))
        val shift = requestedShift.coerceIn(0, maxShift)
        return (baseLeft + shift) to (baseWidth - shift).coerceAtLeast(dp(100)).coerceAtMost(screenWidth - baseLeft - shift)
    }

    private fun applyOverlaySettings() {
        val view = lyricWindow ?: return
        val params = overlayParams ?: return
        val prefs = settingsPrefs()
        val screenWidth = resources.displayMetrics.widthPixels
        val (left, width) = overlayHorizontalBounds(prefs)
        val top = topSettingPx(prefs)
        if (params.width != width || params.x != left || params.y != top) {
            params.width = width
            params.x = left
            params.y = top
            runCatching { windowManager.updateViewLayout(view, params) }
        }
        view.setFontSize(styleInt(prefs, KEY_FONT_ENABLED, KEY_FONT, DEFAULT_FONT, 10, 18).toFloat())
        view.setAnimation(
            styleInt(prefs, KEY_ANGLE_ENABLED, KEY_ANGLE, DEFAULT_ANGLE, 0, 360).toFloat(),
            styleInt(prefs, KEY_DISTANCE_ENABLED, KEY_DISTANCE, DEFAULT_DISTANCE, 8, 64),
            animationDuration(prefs),
        )
        view.setShadow(
            styleInt(prefs, KEY_SHADOW_DIRECTION_ENABLED, KEY_SHADOW_DIRECTION, DEFAULT_SHADOW_DIRECTION, 0, 360).toFloat(),
            styleInt(prefs, KEY_SHADOW_RADIUS_ENABLED, KEY_SHADOW_RADIUS, DEFAULT_SHADOW_RADIUS, 0, 12),
        )
    }

    private class LyricWindow(context: Context) : FrameLayout(context) {
        private var outgoing = lyricText()
        private var incoming = lyricText()
        private var current = ""
        private var currentLineStartMs = Long.MIN_VALUE
        private var fontSize = 13f
        private var animationAngle = 180f
        private var animationDistanceDp = 32
        private var animationDurationMs = DEFAULT_DURATION.toLong()
        private var shadowDirection = DEFAULT_SHADOW_DIRECTION.toFloat()
        private var shadowRadiusDp = DEFAULT_SHADOW_RADIUS
        private var switchAnimator: AnimatorSet? = null
        private var scrollAnimator: ValueAnimator? = null
        private var scrollTarget = 0f

        init {
            clipChildren = true
            visibility = View.GONE
            setPadding(dp(10), 0, dp(10), 0)
            addView(outgoing, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(incoming, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            incoming.visibility = View.INVISIBLE
        }

        private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

        private fun lyricText() = TextView(context).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.TOP or Gravity.START
            setSingleLine(true)
            fontFeatureSettings = "kern,halt"
            applyShadow(this)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }

        fun setFontSize(size: Float) {
            if (fontSize == size) return
            fontSize = size
            outgoing.textSize = size
            incoming.textSize = size
        }

        fun setAnimation(angle: Float, distanceDp: Int, durationMs: Int) {
            animationAngle = angle
            animationDistanceDp = distanceDp
            animationDurationMs = durationMs.toLong()
        }

        fun setShadow(direction: Float, radiusDp: Int) {
            shadowDirection = direction
            shadowRadiusDp = radiusDp
            applyShadow(outgoing)
            applyShadow(incoming)
        }

        private fun applyShadow(view: TextView) {
            val radians = Math.toRadians(shadowDirection.toDouble())
            val offset = dp(1).toFloat()
            view.setShadowLayer(
                dp(shadowRadiusDp).toFloat(),
                (sin(radians) * offset).toFloat(),
                (-cos(radians) * offset).toFloat(),
                Color.BLACK,
            )
        }

        fun setLyric(line: String, next: String, lineStartMs: Long = Long.MIN_VALUE) {
            if (line == current && lineStartMs == currentLineStartMs) return
            current = line
            currentLineStartMs = lineStartMs
            if (visibility != View.VISIBLE) {
                cancelAnimations()
                applyTextWidth(outgoing, line)
                outgoing.text = line
                resetTransform(outgoing)
                outgoing.visibility = View.VISIBLE
                incoming.visibility = View.INVISIBLE
                visibility = View.VISIBLE
                startSinglePassScroll(outgoing, line)
                return
            }
            switchAnimator?.let {
                it.cancel()
                finishSwitch()
            }
            cancelScroll()
            val distance = dp(animationDistanceDp)
            val radians = Math.toRadians(animationAngle.toDouble())
            // 0° 表示上方，180° 表示下方，90°/270° 分别表示左右。
            val startX = (sin(radians) * distance).toFloat()
            val startY = (-cos(radians) * distance).toFloat()
            applyTextWidth(incoming, line)
            incoming.text = line
            incoming.visibility = View.VISIBLE
            incoming.translationX = startX
            incoming.translationY = startY
            incoming.alpha = 1f
            outgoing.alpha = 1f
            val set = AnimatorSet()
            set.playTogether(
                ObjectAnimator.ofFloat(outgoing, View.TRANSLATION_X, 0f, -startX),
                ObjectAnimator.ofFloat(outgoing, View.TRANSLATION_Y, 0f, -startY),
                ObjectAnimator.ofFloat(outgoing, View.ALPHA, 1f, 0f),
                ObjectAnimator.ofFloat(incoming, View.TRANSLATION_X, startX, 0f),
                ObjectAnimator.ofFloat(incoming, View.TRANSLATION_Y, startY, 0f),
            )
            set.duration = animationDurationMs
            set.interpolator = android.view.animation.DecelerateInterpolator()
            set.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    switchAnimator = null
                    finishSwitch()
                    startSinglePassScroll(outgoing, current)
                }
                override fun onAnimationCancel(animation: android.animation.Animator) { switchAnimator = null }
            })
            switchAnimator = set
            set.start()
        }

        private fun applyTextWidth(view: TextView, text: String) {
            view.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(height.coerceAtLeast(dp(28)), MeasureSpec.EXACTLY))
            val textWidth = view.paint.measureText(text).toInt() + dp(2)
            view.layoutParams = LayoutParams(textWidth.coerceAtLeast(width), LayoutParams.MATCH_PARENT)
            view.requestLayout()
        }

        private fun startSinglePassScroll(view: TextView, text: String, initialOffset: Float? = null) {
            cancelScroll()
            scrollTarget = 0f
            post {
                if (outgoing !== view || current != text || visibility != View.VISIBLE) return@post
                // width 是窗口的总宽度，FrameLayout 两侧的 padding 不属于可见文本区域。
                // 终点必须按 padding 后的容器宽度计算，否则文本会在右侧还剩一段时停止。
                val contentWidth = (width - paddingLeft - paddingRight).coerceAtLeast(0)
                val textWidth = view.paint.measureText(text)
                if (textWidth <= contentWidth) {
                    scrollTarget = 0f
                    view.translationX = 0f
                    return@post
                }
                val target = contentWidth.toFloat() - textWidth
                val start = initialOffset?.coerceIn(target, 0f) ?: 0f
                view.translationX = start
                scrollTarget = target
                if (start > target) animateScroll(view, start, target, start == 0f)
            }
        }

        private fun animateScroll(view: TextView, from: Float, to: Float, withDelay: Boolean) {
            cancelScroll()
            val speed = 0.1f * asciiSpeed(current)
            val duration = (kotlin.math.abs(to - from) / speed).toLong().coerceAtLeast(1L)
            val animator = ValueAnimator.ofFloat(from, to).apply {
                this.duration = duration
                startDelay = if (withDelay) 500L else 0L
                interpolator = android.view.animation.LinearInterpolator()
                addUpdateListener { view.translationX = it.animatedValue as Float }
            }
            scrollAnimator = animator
            animator.start()
        }

        private fun asciiSpeed(text: String): Float {
            if (text.isEmpty()) return 1f
            val ascii = text.count { it.code in 32..126 }.toFloat() / text.length
            return 1f + ascii
        }

        private fun finishSwitch() {
            val oldOutgoing = outgoing
            outgoing = incoming
            incoming = oldOutgoing
            resetTransform(outgoing)
            resetTransform(incoming)
            incoming.visibility = View.INVISIBLE
        }

        private fun resetTransform(view: TextView) {
            view.translationY = 0f
            view.translationX = 0f
            view.alpha = 1f
        }

        private fun cancelScroll() {
            scrollAnimator?.cancel()
            scrollAnimator = null
        }

        private fun cancelAnimations() {
            switchAnimator?.cancel()
            switchAnimator = null
            cancelScroll()
        }

        fun showLyric() {
            cancelAnimations()
            applyTextWidth(outgoing, current)
            outgoing.text = current
            resetTransform(outgoing)
            outgoing.visibility = View.VISIBLE
            incoming.visibility = View.INVISIBLE
            visibility = View.VISIBLE
            startSinglePassScroll(outgoing, current)
        }

        fun hideLyric(clearCurrent: Boolean = true) {
            cancelAnimations()
            visibility = View.GONE
            if (clearCurrent) {
                current = ""
                outgoing.text = null
                incoming.text = null
                resetTransform(outgoing)
                resetTransform(incoming)
                incoming.visibility = View.INVISIBLE
            }
        }
    }

}
