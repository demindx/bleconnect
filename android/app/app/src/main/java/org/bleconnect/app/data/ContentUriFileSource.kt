package org.bleconnect.app.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bleconnect.app.transfer.FileSource

/*
Pattern: Adapter (SAF picker integration)
Where: data/ContentUriFileSource.kt (this file); the OpenDocument launcher
       lives in ui/BleConnectUi.kt (FilesScreen) and hands its URI here.
Why: the Storage Access Framework grants read access to one user-picked
     document without any storage permission, so the app needs no
     READ_EXTERNAL_STORAGE/All-files access; resolving name and size through
     ContentResolver keeps the file metadata path in one place and the picked
     URI flows straight into the pure FileSource port.
Rejected alternative: ACTION_GET_CONTENT plus direct file paths - scoped
     storage blocks raw path access to other directories, and a permission
     dialog would be required for no benefit.
*/

/** File metadata resolved from a Storage Access Framework URI. */
data class SelectedFile(val uri: Uri, val name: String, val size: Long)

/**
 * Resolves display name and size of a picked document through
 * [ContentResolver]; no storage permission is required for the SAF URI.
 */
object SafFiles {
    fun resolve(resolver: ContentResolver, uri: Uri): SelectedFile? {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)
                } else {
                    uri.lastPathSegment
                }
                val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    cursor.getLong(sizeIndex)
                } else {
                    -1L
                }
                if (name.isNullOrEmpty() || size < 0) return null
                return SelectedFile(uri, name, size)
            }
        return null
    }
}

/**
 * [FileSource] over one SAF document URI. The stream is opened lazily on the
 * IO dispatcher and closed at end of file, on failure, and on cancellation.
 */
class ContentUriFileSource(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
    override val size: Long,
) : FileSource, Closeable {
    private var stream: java.io.InputStream? = null

    override suspend fun readChunk(chunkSize: Int): ByteArray? = try {
        withContext(Dispatchers.IO) { readChunkBlocking(chunkSize) }
    } catch (error: java.util.concurrent.CancellationException) {
        closeQuietly()
        throw error
    } catch (error: IOException) {
        closeQuietly()
        throw error
    }

    private fun readChunkBlocking(chunkSize: Int): ByteArray? {
        val input = stream ?: resolver.openInputStream(uri)
            ?.also { stream = it }
            ?: throw IOException("could not open the selected file")
        val buffer = ByteArray(chunkSize)
        var read = 0
        while (read < chunkSize) {
            val count = input.read(buffer, read, chunkSize - read)
            if (count < 0) break
            read += count
        }
        if (read == 0) {
            closeQuietly()
            return null
        }
        return buffer.copyOf(read)
    }

    override fun close() {
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { stream?.close() }
        stream = null
    }
}
