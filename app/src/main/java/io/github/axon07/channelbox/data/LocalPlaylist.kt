package io.github.axon07.channelbox.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Playlist files picked from the device (Downloads, a USB stick…). Each one is copied into the
 * app's own storage, so it keeps working after the original is moved or the permission to read it
 * lapses; the playlist then points at the copy with a file:// link.
 */
object LocalPlaylist {
    private const val DIR = "playlists"
    /** Bigger than any real playlist file; stops a wrong pick (a video) filling the device. */
    private const val MAX_BYTES = 200L * 1024 * 1024

    /** Copies [uri] for playlist [playlistId]; returns (file:// link, the file's own name). */
    suspend fun import(context: Context, uri: Uri, playlistId: String): Pair<String, String> = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "playlist.m3u"
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val target = File(dir, "$playlistId.m3u")
        val tmp = File(dir, "$playlistId.tmp")
        val input = resolver.openInputStream(uri) ?: throw IOException("Couldn't open that file")
        input.use { src ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_BYTES) throw IOException("That file is too big to be a playlist")
                    out.write(buf, 0, n)
                }
            }
        }
        // A quick look: an M3U starts with #EXTM3U (or at least has #EXTINF lines).
        val head = tmp.inputStream().use { raw ->
            val src = maybeGunzip(raw)
            val buf = ByteArray(64 * 1024)
            var n = 0
            while (n < buf.size) {
                val r = src.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            String(buf, 0, n, Charsets.UTF_8)
        }
        if (!head.contains("#EXTM3U", ignoreCase = true) && !head.contains("#EXTINF", ignoreCase = true)) {
            tmp.delete()
            throw IOException("That doesn't look like an M3U playlist")
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
        target.toURI().toString().replace("file:/", "file:///").replace("file:////", "file:///") to name
    }

    /** True for a copy made by [import]. */
    fun isLocal(url: String) = url.startsWith("file://") && url.contains("/$DIR/")

    /** Deletes the copy of a removed playlist. */
    fun delete(context: Context, url: String) {
        if (!isLocal(url)) return
        runCatching { File(Uri.parse(url).path ?: return).takeIf { it.parentFile?.name == DIR }?.delete() }
    }

    /** The file behind a file:// link. */
    fun file(url: String): File = File(Uri.parse(url).path ?: throw IOException("Not a valid file link"))
}
