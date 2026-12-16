package org.bleconnect.app.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bleconnect.app.transfer.FileSink
import org.bleconnect.app.transfer.FileSinkFactory
import org.bleconnect.app.transfer.sanitizeFileName
import org.bleconnect.app.transfer.uniqueFileName

/*
Pattern: Adapter + pending-item lifecycle (Ports and Adapters)
Where: data/MediaStoreFileStore.kt (this file)
Why: specification 12.2 requires MediaStore Downloads with
     RELATIVE_PATH = Download/bleconnect and IS_PENDING = 1 until SHA-256
     verification succeeds, so a failed or aborted transfer never leaves a
     partial file under its final name. The adapter implements the pure
     FileSinkFactory port, so the state machine tests never touch MediaStore.
Rejected alternative: writing to a private app directory and copying later -
     an extra full-file copy for every receive, and files would be invisible
     to the user until a second transfer step that can itself fail.
*/
class MediaStoreFileStore(private val context: Context) : FileSinkFactory {

    override suspend fun create(name: String, size: Long): FileSink =
        withContext(Dispatchers.IO) {
            if (size < 0) {
                throw IllegalArgumentException("file size is invalid")
            }
            val safeName = sanitizeFileName(name)
            val unique = uniqueFileName(existingNames(), safeName)
                ?: throw IOException("could not find a free destination name")

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, unique)
                put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(unique))
                put(MediaStore.MediaColumns.RELATIVE_PATH, downloadDir())
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values,
            ) ?: throw IOException("could not create a download entry")
            MediaStoreSink(context.contentResolver, uri, size)
        }

    private fun downloadDir(): String =
        Environment.DIRECTORY_DOWNLOADS + "/bleconnect"

    private fun existingNames(): Set<String> {
        val names = mutableSetOf<String>()
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(downloadDir() + "/"),
            null,
        )?.use { cursor ->
            val column = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (cursor.moveToNext()) {
                cursor.getString(column)?.let { names.add(it) }
            }
        }
        return names
    }

    private fun guessMimeType(name: String): String {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return "application/octet-stream"
        val mime = android.webkit.MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(extension)
        return mime ?: "application/octet-stream"
    }

    private class MediaStoreSink(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val size: Long,
    ) : FileSink {
        private var stream: java.io.OutputStream? = null
        private var written: Long = 0
        private var finished = false
        private var aborted = false

        override suspend fun write(data: ByteArray) = withContext(Dispatchers.IO) {
            if (finished || aborted) throw IOException("file sink is already finished")
            if (data.isEmpty()) return@withContext
            val output = stream ?: resolver.openOutputStream(uri, "w")
                ?.also { stream = it }
                ?: throw IOException("could not open the download stream")
            output.write(data)
            written += data.size
        }

        override suspend fun finish(sha256: String) = withContext(Dispatchers.IO) {
            if (finished || aborted) throw IOException("file sink is already finished")
            if (written != size) {
                abortInternal()
                throw IOException("received size does not match the offer")
            }
            if (stream == null && size == 0L) {
                resolver.openOutputStream(uri, "w")?.use { /* materialize 0-byte file */ }
            }
            stream?.flush()
            stream?.close()
            stream = null
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, values, null, null)
            finished = true
        }

        override suspend fun abort() {
            withContext(Dispatchers.IO) { abortInternal() }
        }

        private fun abortInternal() {
            if (finished || aborted) return
            aborted = true
            runCatching { stream?.close() }
            stream = null
            runCatching { resolver.delete(uri, null, null) }
        }
    }
}
