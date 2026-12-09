/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.data.offline

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Exports a downloaded song from private encrypted storage (`files/offline/audio`) into the
 * public `Music/Belutify` folder via [MediaStore], updates [OfflineStore] to point at the
 * `content://` URI, and deletes the private encrypted copy so storage is not duplicated.
 */
object MediaStoreExport {
    private const val FOLDER = "Belutify"
    private val inFlight = ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    suspend fun moveToMusic(context: Context, trackId: String): Boolean = withContext(Dispatchers.IO) {
        val mutex = inFlight.computeIfAbsent(trackId) { kotlinx.coroutines.sync.Mutex() }
        mutex.lock()
        try {
            val app = context.applicationContext
            val t = OfflineStore.tracks[trackId] ?: return@withContext false
            if (t.isPublicFile) return@withContext true
            if (t.isEpisode) return@withContext false
            val src = OfflineStore.audioFile(t)
            if (!src.isFile) return@withContext false

            val ext = src.extension.lowercase().ifBlank { "m4a" }
            val mime = when (ext) {
                "flac" -> "audio/flac"
                "mp3" -> "audio/mpeg"
                "ogg", "opus" -> "audio/ogg"
                else -> "audio/mp4"
            }
            val base = buildString {
                if (t.artist.isNotBlank()) append(t.artist).append(" - ")
                append(t.title.ifBlank { t.trackId })
            }.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(120).ifBlank { t.trackId }
            val displayName = "$base.$ext"

            val resolver = app.contentResolver
            val collection = if (Build.VERSION.SDK_INT >= 29) {
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.TITLE, t.title.ifBlank { base })
                if (t.artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, t.artist)
                if (t.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, t.album)
                if (t.durationMs > 0L) put(MediaStore.Audio.Media.DURATION, t.durationMs)
                put(MediaStore.Audio.Media.MIME_TYPE, mime)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                if (Build.VERSION.SDK_INT >= 29) {
                    put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/$FOLDER")
                    put(MediaStore.Audio.Media.IS_PENDING, 1)
                }
            }

            var uri: Uri? = null
            try {
                uri = resolver.insert(collection, values) ?: return@withContext false
                resolver.openOutputStream(uri)?.use { out ->
                    OfflineStore.withFileLock {
                        if (!src.isFile) throw IllegalStateException("Source file missing")
                        writeDecrypted(app, src, out)
                    }
                } ?: throw IllegalStateException("Could not open MediaStore output stream")

                if (Build.VERSION.SDK_INT >= 29) {
                    val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
                    resolver.update(uri, done, null, null)
                }
                if (!OfflineStore.replaceWithPublicUri(trackId, uri.toString())) {
                    runCatching { resolver.delete(uri, null, null) }
                    return@withContext false
                }
                src.delete()
                true
            } catch (_: Throwable) {
                uri?.let { runCatching { resolver.delete(it, null, null) } }
                false
            }
        } finally {
            mutex.unlock()
            if (!mutex.isLocked) inFlight.remove(trackId, mutex)
        }
    }

    private fun writeDecrypted(context: Context, src: File, out: OutputStream) {
        if (!OfflineCrypto.isEncrypted(src)) {
            src.inputStream().buffered(256 * 1024).use { it.copyTo(out) }
            return
        }
        val key = OfflineCrypto.key(context)
        src.inputStream().buffered(256 * 1024).use { input ->
            val header = ByteArray(OfflineCrypto.HEADER)
            var read = 0
            while (read < header.size) {
                val n = input.read(header, read, header.size - read)
                if (n < 0) throw IllegalStateException("Truncated encrypted header")
                read += n
            }
            val iv = header.copyOfRange(4, OfflineCrypto.HEADER)
            val cipher = OfflineCrypto.cipher(key, iv, 0L)
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val dec = cipher.update(buf, 0, n)
                if (dec != null && dec.isNotEmpty()) out.write(dec)
            }
            val tail = cipher.doFinal()
            if (tail != null && tail.isNotEmpty()) out.write(tail)
        }
    }
}
