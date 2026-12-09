package tachiyomi.source.local.io

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Reads the attributes used by the file browser in one query per document directory. */
class LocalBrowserFiles(private val context: Context) {

    suspend fun list(uri: Uri): List<Entry> = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            continuation.resume(list(uri, signal))
        } catch (error: Exception) {
            continuation.resumeWithException(error)
        }
    }

    internal fun list(uri: Uri, signal: CancellationSignal): List<Entry> {
        val entries = if (uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri)) {
            listDocuments(uri, signal)
        } else {
            val directory = UniFile.fromUri(context, uri) ?: throw IOException("Cannot open directory")
            listRawFiles(directory, signal)
        }
        return entries.sortedWith { first, second ->
            if (first.directory != second.directory) {
                second.directory.compareTo(first.directory)
            } else {
                first.name.compareToCaseInsensitiveNaturalOrder(second.name)
            }
        }
    }

    private fun listDocuments(uri: Uri, signal: CancellationSignal): List<Entry> {
        val documentId = if (uri.pathSegments.size == 2) {
            DocumentsContract.getTreeDocumentId(uri)
        } else {
            DocumentsContract.getDocumentId(uri)
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, documentId)
        return context.contentResolver.query(children, projection, null, null, null, signal)?.use { cursor ->
            val id = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val displayName = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val mime = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val modified = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
            val size = cursor.getColumnIndex(Document.COLUMN_SIZE)
            buildList {
                while (cursor.moveToNext()) {
                    signal.throwIfCanceled()
                    val name = cursor.getString(displayName) ?: continue
                    val directory = cursor.getString(mime) == Document.MIME_TYPE_DIR
                    val image = !directory && LocalBook.isImageName(name)
                    if (!visible(name, directory, image)) continue
                    add(
                        Entry(
                            name,
                            DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(id)),
                            directory,
                            image,
                            if (modified >= 0) cursor.getLong(modified) else 0,
                            if (size >= 0) cursor.getLong(size) else 0,
                        ),
                    )
                }
            }
        } ?: throw IOException("Cannot query document directory")
    }

    private fun listRawFiles(directory: UniFile, signal: CancellationSignal): List<Entry> {
        val children = directory.listFiles() ?: throw IOException("Cannot list directory")
        return children.mapNotNull { file ->
            signal.throwIfCanceled()
            val name = file.name ?: return@mapNotNull null
            val isDirectory = file.isDirectory
            val image = !isDirectory && LocalBook.isImageName(name)
            if (!visible(name, isDirectory, image)) return@mapNotNull null
            Entry(name, file.uri, isDirectory, image, file.lastModified(), if (isDirectory) 0 else file.length())
        }
    }

    private fun visible(name: String, directory: Boolean, image: Boolean): Boolean =
        !name.startsWith('.') && (directory || image || LocalBook.isComicName(name))

    data class Entry(
        val name: String,
        val uri: Uri,
        val directory: Boolean,
        val image: Boolean,
        val modified: Long,
        val size: Long,
    )

    private companion object {
        val projection = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
        )
    }
}
