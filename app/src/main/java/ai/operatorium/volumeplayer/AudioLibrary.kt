package ai.operatorium.volumeplayer

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

object AudioLibrary {

    suspend fun import(context: Context, uris: List<Uri>): List<MediaItem> =
        withContext(Dispatchers.IO) {
            val directory = File(context.filesDir, "audio").apply { mkdirs() }
            val items = mutableListOf<MediaItem>()

            uris.forEachIndexed { index, uri ->
                val item = try {
                    runCatching {
                        @Suppress("TooGenericExceptionCaught")
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }

                    val rawName = displayName(context, uri) ?: "track ${index + 1}"
                    val safeName = safeFileName(rawName).ifBlank { "track ${index + 1}" }
                    val target = File(directory, "${UUID.randomUUID()}-$safeName")

                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("No stream for $uri")

                    mediaItemFromFile(target)
                } catch (e: Exception) {
                    null
                }
                item?.let(items::add)
            }

            items
        }

    fun mediaItemFromFile(file: File): MediaItem {
        val title = file.name
            .substringAfterLast('-', file.name)
            .substringBeforeLast('.')
            .ifBlank { file.name }

        return MediaItem.Builder()
            .setUri(Uri.fromFile(file))
            .setMediaId(file.absolutePath)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
            .build()
    }

    fun paths(items: List<MediaItem>): List<String> =
        items.mapNotNull { it.localConfiguration?.uri?.path }

    private fun displayName(context: Context, uri: Uri): String? {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                return cursor.getString(index)
            }
        }
        return if (uri.scheme == ContentResolver.SCHEME_CONTENT) null else uri.lastPathSegment
    }

    private fun safeFileName(name: String): String =
        name.map { char ->
            if (char.isLetterOrDigit() || char in "._- ") char else '_'
        }.joinToString("").take(80).trim()
}
