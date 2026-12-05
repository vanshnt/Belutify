/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.di

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.mutableStateOf
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.music.spotui.data.AppStorage
import com.music.spotui.data.DataSaver
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.offline.OfflineStore
import com.music.spotui.data.offline.SongFallbackCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Per-track fallback audio deck inside [SongPlayer].
 *
 * - Schedules background caching of the currently streaming Spotify track after 5 s of playback.
 * - If Spotify stalls (`isBuffering` >= 2.5 s) and the track is cached in [SongFallbackCache],
 *   swaps audio smoothly to [exo] while keeping Spotify's queue & UI intact.
 * - When internet returns and stabilizes for 5 s, silently seeks & buffers Spotify in the
 *   background and smoothly swaps audio back (at most once per track).
 * - Also plays cached tracks directly when the user taps them in a normal playlist while offline.
 */
@OptIn(UnstableApi::class)
internal object SongFallbackDeck {
    private const val TAG = "SongFallbackDeck"
    private const val CACHE_DELAY_MS = 5_000L
    private const val STALL_RESCUE_MS = 2_500L
    private const val RECONNECT_STABLE_MS = 5_000L
    private const val FADE_MS = 120L

    val active = mutableStateOf(false)
    @Volatile var trackId: String = ""
        private set
    @Volatile var playing: Boolean = false
        private set
    @Volatile var durationMs: Long = 0L
        private set
    @Volatile var startedOffline: Boolean = false
        private set
    @Volatile var switchingBack: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private var exo: ExoPlayer? = null

    private var lastCacheTrackId = ""
    private var bgCacheJob: Job? = null
    private var stallTrackId = ""
    private var stallJob: Job? = null
    private var reconnectJob: Job? = null
    private var fadeJob: Job? = null
    private var switchedBackTrackId = ""
    private var rescueInProgress = false

    private var offlineSongs: List<SongsModel> = emptyList()
    private var offlineIndex: Int = -1
    var onEnded: (() -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null
    var onReconnectHandover: (suspend (id: String, posMs: Long) -> Unit)? = null
    var onReconnectQueue: (suspend () -> Unit)? = null

    private val audioAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private fun ensurePlayer(handleFocus: Boolean): ExoPlayer {
        val existing = exo
        if (existing != null) {
            existing.setAudioAttributes(audioAttrs, handleFocus)
            return existing
        }
        return ExoPlayer.Builder(Graph.app)
            .setAudioAttributes(audioAttrs, handleFocus)
            .setMediaSourceFactory(DefaultMediaSourceFactory(SongFallbackCache.dataSourceFactory(Graph.app)))
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (active.value) {
                            playing = p.playWhenReady
                            onStateChanged?.invoke()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (active.value && playbackState == Player.STATE_ENDED) {
                            onEnded?.invoke()
                        }
                    }
                })
                exo = p
            }
    }

    private fun mediaUriFor(id: String): Uri {
        val dl = OfflineStore.list().firstOrNull { it.trackId == id }
        return if (dl != null) OfflineStore.audioUri(dl) else SongFallbackCache.uriFor(id)
    }

    fun position(): Long = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L

    fun duration(): Long = exo?.duration?.takeIf { it > 0L } ?: durationMs

    fun onSpotifyState(
        id: String,
        title: String,
        artist: String,
        durMs: Long,
        isPlaying: Boolean,
        isBuffering: Boolean,
        canRescue: Boolean,
    ) {
        if (active.value) return
        if (id.isBlank()) {
            cancelWatches()
            return
        }

        if (id != lastCacheTrackId) {
            lastCacheTrackId = id
            bgCacheJob?.cancel()
            if (isPlaying && !DataSaver.effectiveOffline && AppStorage.fallbackCacheMb > 0 && !SongFallbackCache.hasPlayable(id)) {
                bgCacheJob = scope.launch {
                    delay(CACHE_DELAY_MS)
                    if (!active.value && !DataSaver.effectiveOffline && lastCacheTrackId == id) {
                        SongFallbackCache.cacheInBackground(id, title, artist, durMs)
                    }
                }
            }
        }

        if (canRescue && isPlaying && isBuffering && SongFallbackCache.hasPlayable(id) && switchedBackTrackId != id) {
            if (stallTrackId != id || stallJob?.isActive != true) {
                stallTrackId = id
                stallJob?.cancel()
                stallJob = scope.launch {
                    delay(STALL_RESCUE_MS)
                    if (!active.value && !rescueInProgress && stallTrackId == id &&
                        SongPlayer.isPlaying() && SongPlayer.isBuffering && SongFallbackCache.hasPlayable(id)
                    ) {
                        rescueCurrent(id, SongPlayer.getCurrentPosition(), durMs)
                    }
                }
            }
        } else {
            stallJob?.cancel()
            stallJob = null
        }
    }

    private suspend fun rescueCurrent(id: String, posMs: Long, durMs: Long) {
        rescueInProgress = true
        try {
            val p = ensurePlayer(handleFocus = false)
            p.volume = 0f
            p.setMediaItem(MediaItem.fromUri(mediaUriFor(id)), posMs.coerceAtLeast(0L))
            p.prepare()
            p.playWhenReady = true
            withTimeoutOrNull(1_500L) {
                while (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_IDLE) {
                    delay(20)
                }
            }
            if (p.playbackState != Player.STATE_READY) {
                p.stop()
                return
            }
            val api = app.myspoti.host.android.MyspotiRuntime.spotify
            runCatching { api.player.setLocalMute(true) }
            runCatching { api.player.pause() }
            active.value = true
            startedOffline = false
            trackId = id
            playing = true
            durationMs = durMs
            offlineSongs = emptyList()
            offlineIndex = -1
            onStateChanged?.invoke()
            fadeVolume(p, 0f, 1f)
            Log.i(TAG, "switched stalled track $id to fallback cache at ${posMs}ms")
            watchReconnect(id)
        } finally {
            rescueInProgress = false
        }
    }

    private fun watchReconnect(id: String) {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            var stableSince = 0L
            while (isActive && active.value && trackId == id && switchedBackTrackId != id) {
                if (!DataSaver.effectiveOffline) {
                    if (stableSince == 0L) stableSince = System.currentTimeMillis()
                    if (System.currentTimeMillis() - stableSince >= RECONNECT_STABLE_MS) {
                        if (trySwitchBackToSpotify(id)) return@launch
                        switchedBackTrackId = id
                        return@launch
                    }
                } else {
                    stableSince = 0L
                }
                delay(500)
            }
        }
    }

    private suspend fun trySwitchBackToSpotify(id: String): Boolean {
        val api = app.myspoti.host.android.MyspotiRuntime.spotify
        val p = exo ?: return false
        if (!active.value || trackId != id) return false
        switchingBack = true
        try {
            val targetPos = (p.currentPosition + 350L).coerceAtLeast(0L)
            runCatching { api.player.setLocalMute(true) }
            if (startedOffline) {
                val handover = onReconnectHandover ?: return false
                runCatching { handover(id, targetPos) }
            } else {
                runCatching { api.player.seek(targetPos) }
                runCatching { api.player.resume() }
            }

            val ready = withTimeoutOrNull(8_000L) {
                api.player.state.first { s ->
                    s != null && s.item?.uri?.endsWith(id) == true && !s.isPaused && !s.isBuffering
                }
            }
            if (ready == null || !active.value || trackId != id) {
                runCatching { api.player.pause() }
                runCatching { api.player.setLocalMute(false) }
                return false
            }
            if (startedOffline) {
                val livePos = ready.positionAt(System.currentTimeMillis())
                val desiredPos = (p.currentPosition + 250L).coerceAtLeast(0L)
                if (desiredPos > 2_000L && kotlin.math.abs(livePos - desiredPos) > 2_500L) {
                    runCatching { api.player.seek(desiredPos) }
                }
                runCatching { onReconnectQueue?.invoke() }
            }
            fadeVolume(p, p.volume, 0f)
            runCatching { api.player.setLocalMute(false) }
            p.stop()
            active.value = false
            startedOffline = false
            playing = false
            switchedBackTrackId = id
            onStateChanged?.invoke()
            Log.i(TAG, "switched back to Spotify for $id at ${targetPos}ms")
            return true
        } finally {
            switchingBack = false
        }
    }

    fun playOffline(song: SongsModel, songs: List<SongsModel>?, posMs: Long = 0L) {
        cancelWatches()
        switchedBackTrackId = ""
        val id = song.spotifyTrackId
        if (!SongFallbackCache.hasPlayable(id)) return
        offlineSongs = songs.orEmpty().filter { SongFallbackCache.hasPlayable(it.spotifyTrackId) }
        offlineIndex = offlineSongs.indexOfFirst { it.spotifyTrackId == id }

        val p = ensurePlayer(handleFocus = true)
        p.volume = 1f
        p.setMediaItem(MediaItem.fromUri(mediaUriFor(id)), posMs.coerceAtLeast(0L))
        p.prepare()
        p.playWhenReady = true
        active.value = true
        startedOffline = true
        trackId = id
        playing = true
        durationMs = song.durationMs.toLong().coerceAtLeast(0L)
        onStateChanged?.invoke()
        watchReconnect(id)
    }

    fun nextOffline(): SongsModel? {
        if (offlineSongs.isEmpty() || offlineIndex < 0) return null
        val nextIdx = offlineIndex + 1
        if (nextIdx >= offlineSongs.size) return null
        offlineIndex = nextIdx
        val song = offlineSongs[nextIdx]
        loadOfflineTrack(song, 0L)
        return song
    }

    fun prevOffline(): SongsModel? {
        if (offlineSongs.isEmpty() || offlineIndex <= 0) return null
        offlineIndex -= 1
        val song = offlineSongs[offlineIndex]
        loadOfflineTrack(song, 0L)
        return song
    }

    private fun loadOfflineTrack(song: SongsModel, posMs: Long) {
        val id = song.spotifyTrackId
        val p = ensurePlayer(handleFocus = true)
        p.volume = 1f
        p.setMediaItem(MediaItem.fromUri(mediaUriFor(id)), posMs.coerceAtLeast(0L))
        p.prepare()
        p.playWhenReady = true
        active.value = true
        startedOffline = true
        trackId = id
        playing = true
        durationMs = song.durationMs.toLong().coerceAtLeast(0L)
        onStateChanged?.invoke()
        watchReconnect(id)
    }

    fun pause() {
        exo?.playWhenReady = false
        playing = false
        onStateChanged?.invoke()
    }

    fun resume() {
        exo?.playWhenReady = true
        playing = true
        onStateChanged?.invoke()
    }

    fun seekTo(ms: Long) {
        exo?.seekTo(ms.coerceAtLeast(0L))
        onStateChanged?.invoke()
    }

    fun stop(unmuteSpotify: Boolean = true) {
        cancelWatches()
        fadeJob?.cancel()
        exo?.stop()
        active.value = false
        startedOffline = false
        switchingBack = false
        playing = false
        trackId = ""
        offlineSongs = emptyList()
        offlineIndex = -1
        if (unmuteSpotify) {
            scope.launch { runCatching { app.myspoti.host.android.MyspotiRuntime.spotify.player.setLocalMute(false) } }
        }
    }

    fun resetTrackGuards() {
        switchedBackTrackId = ""
    }

    private fun cancelWatches() {
        bgCacheJob?.cancel(); bgCacheJob = null
        stallJob?.cancel(); stallJob = null
        reconnectJob?.cancel(); reconnectJob = null
    }

    private suspend fun fadeVolume(player: ExoPlayer, from: Float, to: Float) {
        fadeJob?.cancel()
        val steps = 4
        val stepMs = FADE_MS / steps
        for (i in 1..steps) {
            player.volume = from + (to - from) * (i.toFloat() / steps)
            delay(stepMs)
        }
        player.volume = to
    }
}
