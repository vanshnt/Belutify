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
 * - Schedules background caching of the currently streaming Spotify track after 15 s of playback.
 * - If Spotify stalls (`isBuffering` >= 5 s) and the track is cached in [SongFallbackCache],
 *   swaps audio smoothly to [exo] while keeping Spotify's queue & UI intact.
 * - When internet returns and stabilizes, silently seeks & buffers Spotify in the
 *   background and smoothly swaps audio back (with retry/re-rescue if network drops again).
 * - Also plays cached tracks directly when the user taps them in a normal playlist while offline.
 */
@OptIn(UnstableApi::class)
internal object SongFallbackDeck {
    private const val TAG = "SongFallbackDeck"
    private const val CACHE_DELAY_MS = 15_000L
    private const val STALL_RESCUE_MS = 5_000L
    private const val HEALTHY_RESET_MS = 1_500L
    private const val RECONNECT_STABLE_MS = 5_000L
    private const val SWITCHBACK_RETRY_MS = 15_000L
    private const val SWITCHBACK_COOLDOWN_MS = 8_000L
    private const val FADE_MS = 120L

    val active = mutableStateOf(false)
    @Volatile var trackId: String = ""
        private set
    @Volatile var playing: Boolean = false
        private set
    @Volatile var buffering: Boolean = false
        private set
    @Volatile var durationMs: Long = 0L
        private set
    @Volatile var startedOffline: Boolean = false
        private set
    @Volatile var spotifyDrmBroken: Boolean = false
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
    private var onDemandJob: Job? = null
    private var switchedBackTrackId = ""
    private var switchedBackAtMs = 0L
    private var rescueInProgress = false

    @Volatile private var curId = ""
    @Volatile private var curTitle = ""
    @Volatile private var curArtist = ""
    @Volatile private var curDurMs = 0L
    @Volatile private var curPlaying = false
    @Volatile private var curBuffering = false
    @Volatile private var curCanRescue = false

    private var offlineSongs: List<SongsModel> = emptyList()
    private var offlineIndex: Int = -1
    var onEnded: (() -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null
    var onReconnectHandover: (suspend (id: String, posMs: Long) -> Unit)? = null
    var onReconnectQueue: (suspend (onlyNew: Boolean) -> Unit)? = null
    var onSwitchBackComplete: ((app.myspoti.api.PlayerState) -> Unit)? = null
    var onRescueFailed: (() -> Unit)? = null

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
            .setMediaSourceFactory(DefaultMediaSourceFactory(SongFallbackCache.playbackDataSourceFactory(Graph.app)))
            .build()
            .also { p ->
                p.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (active.value) {
                            playing = p.playWhenReady && p.playerError == null && p.playbackState != Player.STATE_IDLE
                            onStateChanged?.invoke()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!active.value) return
                        buffering = playbackState == Player.STATE_BUFFERING
                        onStateChanged?.invoke()
                        if (playbackState == Player.STATE_ENDED) {
                            onEnded?.invoke()
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        Log.w(TAG, "fallback playback error: ${error.message}")
                        if (active.value) {
                            buffering = false
                            playing = false
                            onStateChanged?.invoke()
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
            curPlaying = false
            curBuffering = false
            curCanRescue = false
            if (curId.isBlank()) cancelWatches()
            return
        }
        curId = id
        curTitle = title
        curArtist = artist
        curDurMs = durMs
        curPlaying = isPlaying
        curBuffering = isBuffering
        curCanRescue = canRescue

        if (id != lastCacheTrackId) {
            lastCacheTrackId = id
            bgCacheJob?.cancel()
            stallJob?.cancel(); stallJob = null; stallTrackId = ""
            if (switchedBackTrackId != id) switchedBackAtMs = 0L
        }

        if (bgCacheJob?.isActive != true && !DataSaver.effectiveOffline && AppStorage.fallbackCacheMb > 0 && !SongFallbackCache.hasPlayable(id)) {
            bgCacheJob = scope.launch {
                var playedMs = 0L
                while (isActive && !active.value && curId == id && !DataSaver.effectiveOffline &&
                    AppStorage.fallbackCacheMb > 0 && !SongFallbackCache.hasPlayable(id)
                ) {
                    delay(500)
                    if (curPlaying && !curBuffering && curCanRescue && curId == id) {
                        playedMs += 500L
                        if (playedMs >= CACHE_DELAY_MS) {
                            SongFallbackCache.cacheInBackground(id, curTitle, curArtist, curDurMs)
                            return@launch
                        }
                    }
                }
            }
        }

        if (canRescue && isPlaying && isBuffering && (stallTrackId != id || stallJob?.isActive != true)) {
            stallTrackId = id
            stallJob?.cancel()
            stallJob = scope.launch {
                var stalledMs = 0L
                var pausedMs = 0L
                var healthyMs = 0L
                while (isActive && !active.value && curId == id) {
                    delay(250)
                    if (!curPlaying) {
                        pausedMs += 250L
                        if (pausedMs >= 2_000L) {
                            stallTrackId = ""
                            return@launch
                        }
                        continue
                    }
                    pausedMs = 0L
                    if (curBuffering && curCanRescue) {
                        healthyMs = 0L
                        val inCooldown = switchedBackTrackId == id &&
                            (android.os.SystemClock.elapsedRealtime() - switchedBackAtMs) < SWITCHBACK_COOLDOWN_MS
                        if (!inCooldown) stalledMs += 250L
                    } else if (curPlaying && !curBuffering) {
                        healthyMs += 250L
                        if (healthyMs >= HEALTHY_RESET_MS) {
                            if (switchedBackTrackId == id) switchedBackTrackId = ""
                            stallTrackId = ""
                            return@launch
                        }
                    }
                    val rescueAfter = if (DataSaver.effectiveOffline) 0L else STALL_RESCUE_MS
                    if (stalledMs >= rescueAfter && !rescueInProgress && curPlaying && curBuffering && curCanRescue) {
                        if (SongFallbackCache.hasPlayable(id)) {
                            rescueCurrent(id, SongPlayer.getCurrentPosition(), curDurMs)
                            return@launch
                        } else if (!SongFallbackCache.isCaching(id) && curTitle.isNotBlank() && !DataSaver.effectiveOffline && AppStorage.fallbackCacheMb > 0) {
                            SongFallbackCache.cacheInBackground(id, curTitle, curArtist, curDurMs)
                        }
                    }
                }
            }
        }
    }

    fun onUserPause() {
        curPlaying = false
        curBuffering = false
        stallJob?.cancel(); stallJob = null; stallTrackId = ""
    }

    /**
     * Proactively hands playback of the active Spotify track to the cached fallback audio as
     * soon as the device goes offline so there is no audible stall when Spotify's buffer drains.
     */
    fun onOfflineChanged(offline: Boolean) {
        if (!offline || active.value || rescueInProgress) return
        val id = curId
        if (id.isBlank() || !curPlaying || !curCanRescue) return
        if (!SongFallbackCache.hasPlayable(id)) return
        scope.launch {
            if (!active.value && !rescueInProgress && DataSaver.effectiveOffline && curId == id && curPlaying && curCanRescue) {
                rescueCurrent(id, SongPlayer.getCurrentPosition(), curDurMs)
            }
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
                while ((p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_IDLE) && p.playerError == null) {
                    delay(20)
                }
            }
            if (p.playbackState != Player.STATE_READY || p.playerError != null) {
                p.stop()
                return
            }
            val api = app.myspoti.host.android.MyspotiRuntime.spotify
            runCatching { api.player.setLocalMute(true) }
            runCatching { api.player.pause() }
            p.setAudioAttributes(audioAttrs, true)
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
        if (spotifyDrmBroken) return
        reconnectJob = scope.launch {
            var stableSince = 0L
            while (isActive && active.value && trackId == id && !spotifyDrmBroken) {
                val stalledNow = runCatching { app.myspoti.host.android.MyspotiRuntime.spotify.player.stalled.value }.getOrDefault(false)
                if (!DataSaver.effectiveOffline && (startedOffline || !stalledNow)) {
                    if (stableSince == 0L) stableSince = System.currentTimeMillis()
                    if (System.currentTimeMillis() - stableSince >= RECONNECT_STABLE_MS) {
                        if (trySwitchBackToSpotify(id)) return@launch
                        // Failed to switch back smoothly (still slow/buffering): keep playing cached audio and retry later.
                        stableSince = 0L
                        delay(SWITCHBACK_RETRY_MS)
                        continue
                    }
                } else {
                    stableSince = 0L
                }
                delay(500)
            }
        }
    }

    private suspend fun trySwitchBackToSpotify(id: String): Boolean {
        val spotify = app.myspoti.host.android.MyspotiRuntime.spotify
        val api = spotify
        val p = exo ?: return false
        if (!active.value || trackId != id || !playing) return false
        switchingBack = true
        suspend fun abortHandover(): Boolean {
            p.setAudioAttributes(audioAttrs, true)
            runCatching { api.player.pause() }
            runCatching { api.player.setLocalMute(false) }
            return false
        }
        try {
            if (!api.ready.value) {
                val cameReady = withTimeoutOrNull(15_000L) { api.ready.first { it } } != null
                if (!cameReady || !active.value || trackId != id || !playing) return false
            }
            // Drop ExoPlayer's audio focus listener before starting WebView playback so WebView's
            // focus request while still muted does not pause ExoPlayer mid-handover.
            p.setAudioAttributes(audioAttrs, false)
            val targetPos = (p.currentPosition + 1_200L).coerceAtLeast(0L)
            runCatching { api.player.cancelRecovery() }
            runCatching { api.player.setLocalMute(true) }
            val needsHandover = startedOffline || api.player.state.value?.item?.uri?.endsWith(id) != true
            if (needsHandover) {
                val handover = onReconnectHandover ?: return abortHandover()
                val ok = runCatching { handover(id, targetPos) }.isSuccess
                if (!ok) return abortHandover()
            } else {
                runCatching { api.player.seek(targetPos) }
                runCatching { api.player.resume() }
            }

            val ready = withTimeoutOrNull(8_000L) {
                api.player.state.first { s ->
                    s != null && s.item?.uri?.endsWith(id) == true && !s.isPaused && !s.isBuffering
                }
            }
            if (ready == null || !active.value || trackId != id || !playing) return abortHandover()

            // Wait until Spotify's <audio> element actually buffers and advances so cutting over
            // never leaves the user staring at a spinner or triggers a silent-stall seek pause.
            val audioReady = withTimeoutOrNull(6_000L) {
                while (isActive && active.value && trackId == id && playing && !DataSaver.effectiveOffline) {
                    if (api.player.isLocalAudioPlaying()) return@withTimeoutOrNull true
                    delay(200L)
                }
                false
            } == true
            if (!audioReady || !active.value || trackId != id || !playing || DataSaver.effectiveOffline) {
                return abortHandover()
            }

            // Re-align Spotify position tightly with ExoPlayer right before fading over.
            val sBeforeCut = api.player.state.value
            val livePos = sBeforeCut?.positionAt(System.currentTimeMillis()) ?: 0L
            val desiredPos = (p.currentPosition + 300L).coerceAtLeast(0L)
            if (desiredPos > 1_500L && kotlin.math.abs(livePos - desiredPos) > 1_200L) {
                runCatching { api.player.seek(desiredPos) }
                val resynced = withTimeoutOrNull(3_000L) {
                    while (isActive && active.value && trackId == id && playing && !DataSaver.effectiveOffline) {
                        if (api.player.isLocalAudioPlaying()) return@withTimeoutOrNull true
                        delay(150L)
                    }
                    false
                } == true
                if (!resynced) return abortHandover()
            }

            val sNow = api.player.state.value
            val stillOk = active.value && trackId == id && playing && sNow != null &&
                sNow.item?.uri?.endsWith(id) == true && !sNow.isPaused && !sNow.isBuffering &&
                !spotify.player.stalled.value
            if (!stillOk) return abortHandover()

            runCatching { onReconnectQueue?.invoke(!startedOffline) }
            val cutPos = p.currentPosition
            fadeVolume(p, p.volume, 0f)
            runCatching { api.player.setLocalMute(false) }
            p.stop()
            active.value = false
            startedOffline = false
            playing = false
            switchedBackTrackId = id
            switchedBackAtMs = android.os.SystemClock.elapsedRealtime()
            sNow?.let { onSwitchBackComplete?.invoke(it) }
            onStateChanged?.invoke()
            Log.i(TAG, "switched back to Spotify for $id at ${cutPos}ms")
            return true
        } finally {
            switchingBack = false
        }
    }

    /**
     * Immediately takes over playback when Spotify refuses/500s audio licences or manifests or
     * skips songs in a chain. Plays from local cache if available, otherwise streams directly
     * via [SongFallbackCache.resolveStreamUri] while caching in the background.
     */
    fun rescueOnDemand(id: String, title: String, artist: String, durMs: Long, posMs: Long = 0L, drmBroken: Boolean = true) {
        if (id.isBlank()) return
        onDemandJob?.cancel()
        cancelWatches()
        switchedBackTrackId = ""
        val api = app.myspoti.host.android.MyspotiRuntime.spotify
        runCatching { api.player.cancelRecovery() }
        if (SongFallbackCache.hasPlayable(id)) {
            val p = ensurePlayer(handleFocus = true)
            p.volume = 1f
            p.setMediaItem(MediaItem.fromUri(mediaUriFor(id)), posMs.coerceAtLeast(0L))
            p.prepare()
            p.playWhenReady = true
            scope.launch {
                runCatching { api.player.setLocalMute(true) }
                runCatching { api.player.pause() }
            }
            active.value = true
            startedOffline = false
            spotifyDrmBroken = drmBroken
            trackId = id
            playing = true
            buffering = p.playbackState == Player.STATE_BUFFERING
            durationMs = durMs.coerceAtLeast(0L)
            onStateChanged?.invoke()
            if (!drmBroken) watchReconnect(id)
            return
        }
        exo?.stop()
        active.value = true
        startedOffline = false
        spotifyDrmBroken = drmBroken
        trackId = id
        playing = true
        buffering = true
        durationMs = durMs.coerceAtLeast(0L)
        onStateChanged?.invoke()
        onDemandJob = scope.launch {
            runCatching { api.player.setLocalMute(true) }
            runCatching { api.player.pause() }
            val streamUri = SongFallbackCache.resolveStreamUri(id, title, artist, durMs)
            if (!isActive || !active.value || trackId != id) return@launch
            if (streamUri == null) {
                Log.w(TAG, "on-demand stream fallback could not resolve $id ($title)")
                buffering = false
                playing = false
                active.value = false
                spotifyDrmBroken = false
                runCatching { api.player.setLocalMute(false) }
                onStateChanged?.invoke()
                onRescueFailed?.invoke()
                return@launch
            }
            val p = ensurePlayer(handleFocus = true)
            p.volume = 1f
            p.setMediaItem(MediaItem.fromUri(streamUri), posMs.coerceAtLeast(0L))
            p.prepare()
            p.playWhenReady = true
            buffering = p.playbackState == Player.STATE_BUFFERING
            onStateChanged?.invoke()
            SongFallbackCache.cacheInBackground(id, title, artist, durMs)
            if (!drmBroken) watchReconnect(id)
        }
    }

    fun playStreamFallback(song: SongsModel, posMs: Long = 0L, drmBroken: Boolean = true) {
        rescueOnDemand(
            id = song.spotifyTrackId,
            title = song.title,
            artist = song.singer,
            durMs = song.durationMs.toLong(),
            posMs = posMs,
            drmBroken = drmBroken,
        )
    }

    fun playOffline(song: SongsModel, songs: List<SongsModel>?, posMs: Long = 0L) {
        onDemandJob?.cancel()
        cancelWatches()
        spotifyDrmBroken = false
        switchedBackTrackId = ""
        runCatching { app.myspoti.host.android.MyspotiRuntime.spotify.player.cancelRecovery() }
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
        buffering = p.playbackState == Player.STATE_BUFFERING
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
        runCatching { app.myspoti.host.android.MyspotiRuntime.spotify.player.cancelRecovery() }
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
        val p = exo ?: return
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0L)
        p.playWhenReady = true
        playing = true
        onStateChanged?.invoke()
    }

    fun seekTo(ms: Long) {
        exo?.seekTo(ms.coerceAtLeast(0L))
        onStateChanged?.invoke()
    }

    fun stop(unmuteSpotify: Boolean = true) {
        onDemandJob?.cancel(); onDemandJob = null
        cancelWatches()
        exo?.stop()
        active.value = false
        startedOffline = false
        spotifyDrmBroken = false
        switchingBack = false
        playing = false
        buffering = false
        trackId = ""
        offlineSongs = emptyList()
        offlineIndex = -1
        if (unmuteSpotify) {
            scope.launch { runCatching { app.myspoti.host.android.MyspotiRuntime.spotify.player.setLocalMute(false) } }
        }
    }

    fun resetTrackGuards() {
        switchedBackTrackId = ""
        switchedBackAtMs = 0L
        curId = ""
        curTitle = ""
        curArtist = ""
        curDurMs = 0L
        curPlaying = false
        curBuffering = false
        curCanRescue = false
    }

    private fun cancelWatches() {
        bgCacheJob?.cancel(); bgCacheJob = null
        stallJob?.cancel(); stallJob = null
        reconnectJob?.cancel(); reconnectJob = null
    }

    private suspend fun fadeVolume(player: ExoPlayer, from: Float, to: Float) {
        val steps = 4
        val stepMs = FADE_MS / steps
        for (i in 1..steps) {
            player.volume = from + (to - from) * (i.toFloat() / steps)
            delay(stepMs)
        }
        player.volume = to
    }
}
