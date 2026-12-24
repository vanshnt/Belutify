/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.data.offline

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.music.spotui.data.AppStorage
import com.music.spotui.data.DataSaver
import com.music.spotui.di.Graph
import com.music.spotui.video.YouTubeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.stream.AudioStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Dedicated LRU fallback cache for Spotify tracks (`cacheDir/song_fallback`), kept separate from
 * Canvas videos so video playback never evicts cached songs.
 *
 * When a track plays on Spotify's Web Player, [cacheInBackground] resolves a matching YouTube Music
 * art track via [YouTubeSource.findSong] and caches a low/normal-bitrate audio stream (~48-96 kbps
 * depending on [AppStorage.fallbackCacheMb]). When offline or stalled, playback can switch to
 * `fallback://track/<id>` seamlessly.
 */
@OptIn(UnstableApi::class)
object SongFallbackCache {
    private const val TAG = "SongFallbackCache"
    private const val KEY_PREFIX = "fb:"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
    const val SCHEME = "fallback"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Job>()
    private val cachedBacking = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile var onCached: ((String) -> Unit)? = null

    @Volatile private var simpleCache: SimpleCache? = null

    /** Compose-observable set of Spotify track IDs whose fallback audio is completely cached. */
    var cachedIds by mutableStateOf<Set<String>>(emptySet())
        private set

    private fun publishCachedIds() {
        val snap = cachedBacking.toSet()
        mainHandler.post { cachedIds = snap }
    }

    fun uriFor(trackId: String): Uri = Uri.parse("$SCHEME://track/$trackId")

    fun cacheKey(trackId: String): String = "$KEY_PREFIX$trackId"

    fun hasCached(trackId: String): Boolean = trackId.isNotBlank() && trackId in cachedIds

    fun isCaching(trackId: String): Boolean = trackId.isNotBlank() && inFlight.containsKey(trackId)

    fun hasPlayable(trackId: String): Boolean =
        trackId.isNotBlank() && (trackId in cachedIds || OfflineStore.isDownloaded(trackId))

    fun cache(context: Context): SimpleCache =
        simpleCache ?: synchronized(this) {
            simpleCache ?: SimpleCache(
                File(context.applicationContext.cacheDir, "song_fallback"),
                LeastRecentlyUsedCacheEvictor(AppStorage.fallbackCacheLimit()),
                StandaloneDatabaseProvider(context.applicationContext),
            ).apply {
                addListener("", object : Cache.Listener {
                    override fun onSpanAdded(cache: Cache, span: CacheSpan) = Unit
                    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
                        val id = span.key.removePrefix(KEY_PREFIX)
                        if (span.key.startsWith(KEY_PREFIX) && cache.getCachedBytes(span.key, 0, Long.MAX_VALUE) <= 32_768L) {
                            if (cachedBacking.remove(id)) publishCachedIds()
                        }
                    }
                    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) = Unit
                })
            }.also { c ->
                simpleCache = c
                val ids = c.keys.asSequence()
                    .filter { it.startsWith(KEY_PREFIX) && c.getCachedBytes(it, 0, Long.MAX_VALUE) > 32_768L }
                    .map { it.removePrefix(KEY_PREFIX) }
                    .toSet()
                cachedBacking.clear()
                cachedBacking.addAll(ids)
                publishCachedIds()
            }
        }

    fun init(context: Context) {
        if (AppStorage.fallbackCacheMb <= 0) return
        scope.launch { runCatching { cache(context) } }
    }

    fun playbackDataSourceFactory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        val localFactory = dataSourceFactory(app)
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(UA)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
        return DataSource.Factory {
            val local = localFactory.createDataSource()
            val remote = httpFactory.createDataSource()
            object : DataSource {
                private var active: DataSource? = null
                override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) {
                    local.addTransferListener(transferListener)
                    remote.addTransferListener(transferListener)
                }
                override fun open(dataSpec: DataSpec): Long {
                    val scheme = dataSpec.uri.scheme?.lowercase()
                    val ds = if (scheme == "http" || scheme == "https") remote else local
                    active = ds
                    return ds.open(dataSpec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    active?.read(buffer, offset, length) ?: -1
                override fun getUri(): Uri? = active?.uri
                override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
                override fun close() {
                    try { active?.close() } finally { active = null }
                }
            }
        }
    }

    fun dataSourceFactory(context: Context): DataSource.Factory {
        val app = context.applicationContext
        return CacheDataSource.Factory()
            .setCache(cache(app))
            .setUpstreamDataSourceFactory(OfflineCrypto.Factory(app))
            .setCacheKeyFactory { spec ->
                val id = spec.uri.lastPathSegment.orEmpty()
                if (spec.uri.scheme == SCHEME && id.isNotBlank()) cacheKey(id) else spec.key ?: spec.uri.toString()
            }
            .setCacheWriteDataSinkFactory(null)
    }

    fun clear(context: Context) {
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        val c = cache(context)
        c.keys.toList().forEach { runCatching { c.removeResource(it) } }
        cachedBacking.clear()
        publishCachedIds()
    }

    private fun resolveAudioStream(title: String, artist: String, durationMs: Long): AudioStream? {
        val hit = YouTubeSource.findSong(title, artist, durationMs)
            ?: YouTubeSource.findAudio(title, artist, durationMs)
            ?: return null
        val info = YouTubeSource.info(hit.url)
        return pickAudioStream(info.audioStreams, AppStorage.fallbackMaxBitrateKbps())
    }

    /**
     * Resolves a playable fallback stream URI for immediate playback (without waiting for full
     * disk download) when Spotify fails DRM/manifest checks. Call from an IO coroutine.
     */
    suspend fun resolveStreamUri(trackId: String, title: String, artist: String, durationMs: Long): Uri? =
        kotlinx.coroutines.withContext(Dispatchers.IO) {
            if (trackId.isBlank() || title.isBlank() || DataSaver.effectiveOffline) return@withContext null
            runCatching {
                resolveAudioStream(title, artist, durationMs)?.content?.takeIf { it.isNotBlank() }?.let(Uri::parse)
            }.onFailure {
                Log.w(TAG, "stream resolve failed for $trackId: ${it.message}")
            }.getOrNull()
        }

    /**
     * Resolves and caches a low/normal-bitrate fallback stream for [trackId] in the background.
     * Safe to call repeatedly; already-cached or in-flight tracks are skipped.
     */
    fun cacheInBackground(trackId: String, title: String, artist: String, durationMs: Long) {
        if (trackId.isBlank() || title.isBlank()) return
        if (AppStorage.fallbackCacheMb <= 0 || DataSaver.effectiveOffline) return
        if (hasPlayable(trackId)) return
        if (inFlight.containsKey(trackId)) return

        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val app = Graph.app
                val c = cache(app)
                val key = cacheKey(trackId)
                if (c.getCachedBytes(key, 0, Long.MAX_VALUE) > 32_768L) {
                    if (cachedBacking.add(trackId)) publishCachedIds()
                    return@launch
                }

                val stream = resolveAudioStream(title, artist, durationMs) ?: return@launch

                val httpFactory = DefaultHttpDataSource.Factory()
                    .setUserAgent(UA)
                    .setConnectTimeoutMs(15_000)
                    .setReadTimeoutMs(30_000)
                val cacheFactory = CacheDataSource.Factory()
                    .setCache(c)
                    .setUpstreamDataSourceFactory(httpFactory)
                    .setCacheKeyFactory { key }

                val spec = DataSpec.Builder()
                    .setUri(Uri.parse(stream.content))
                    .setKey(key)
                    .build()

                val writer = CacheWriter(cacheFactory.createDataSource(), spec, null) { _, _, _ -> }
                val watcher = launch {
                    while (isActive && !DataSaver.effectiveOffline) {
                        kotlinx.coroutines.delay(300)
                    }
                    writer.cancel()
                }
                try {
                    writer.cache()
                } finally {
                    watcher.cancel()
                }

                if (c.getCachedBytes(key, 0, Long.MAX_VALUE) > 32_768L) {
                    if (cachedBacking.add(trackId)) publishCachedIds()
                    onCached?.invoke(trackId)
                    Log.d(TAG, "cached fallback for $trackId (${stream.averageBitrate} kbps)")
                } else {
                    runCatching { c.removeResource(key) }
                }
            } catch (e: CancellationException) {
                runCatching { cache(Graph.app).removeResource(cacheKey(trackId)) }
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "fallback cache failed for $trackId: ${t.message}")
                runCatching { cache(Graph.app).removeResource(cacheKey(trackId)) }
            } finally {
                inFlight.remove(trackId)
            }
        }
        if (inFlight.putIfAbsent(trackId, job) == null) job.start() else job.cancel()
    }

    internal fun pickAudioStream(streams: List<AudioStream>, maxBitrateKbps: Int): AudioStream? {
        val supported = streams.filter {
            (it.format == MediaFormat.WEBMA_OPUS || it.format == MediaFormat.M4A) && it.content.isNotBlank()
        }
        val pool = supported.ifEmpty { streams.filter { it.content.isNotBlank() } }
        if (pool.isEmpty()) return null

        val withRate = pool.filter { it.averageBitrate > 0 }
        if (withRate.isEmpty()) return pool.firstOrNull()

        return if (maxBitrateKbps <= 0) {
            withRate.minWithOrNull(compareBy({ it.averageBitrate }, { if (it.format == MediaFormat.WEBMA_OPUS) 0 else 1 }))
        } else {
            withRate.filter { it.averageBitrate <= maxBitrateKbps }
                .maxWithOrNull(compareBy({ it.averageBitrate }, { if (it.format == MediaFormat.M4A) 1 else 0 }))
                ?: withRate.minByOrNull { it.averageBitrate }
        }
    }
}
