package com.lostf1sh.pixelplayeross.data.deezload

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
class DeezLoadMediaSaver @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "DeezLoadMediaSaver"
        private const val BASE_MUSIC_SUBDIR = "DeezLoad"
        private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|]+""")
    }

    suspend fun saveAudioOrArchive(
        sourceFile: File,
        suggestedFileName: String?,
        albumFolderHint: String? = null
    ): List<String> = withContext(Dispatchers.IO) {
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return@withContext emptyList()
        }

        val resolvedName = suggestedFileName?.takeIf { it.isNotBlank() } ?: sourceFile.name
        val ext = resolvedName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val savedPaths = mutableListOf<String>()

        if (ext == "zip") {
            val folderName = sanitizePathSegment(
                resolvedName.substringBeforeLast('.').ifBlank { albumFolderHint ?: "Archive" }
            )
            extractAudioZip(sourceFile, folderName, savedPaths)
        } else {
            val finalExt = if (ext in DeezLoadFormats.AUDIO_EXTENSIONS) ext else "mp3"
            val displayName = sanitizeFileName(
                if (ext.isNotBlank()) resolvedName else "$resolvedName.$finalExt"
            )
            FileInputStream(sourceFile).use { input ->
                insertIntoMusicMediaStore(
                    input = input,
                    displayName = displayName,
                    subfolder = albumFolderHint?.let(::sanitizePathSegment)
                )?.let { saved -> savedPaths.add(saved) }
            }
        }

        if (savedPaths.isNotEmpty()) {
            runCatching { scanPaths(savedPaths) }
                .onFailure { Timber.tag(TAG).w(it, "MediaScanner failed") }
        }
        savedPaths
    }

    internal fun extractAudioZip(
        zipFile: File,
        archiveFolderName: String,
        savedOut: MutableList<String>
    ) {
        val tempExtractRoot = File(context.cacheDir, "deezload_unzip").canonicalFile
        ZipInputStream(FileInputStream(zipFile).buffered()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val rawEntryName = entry.name
                    val candidateFile = File(tempExtractRoot, rawEntryName).canonicalFile
                    // Zip Slip guard: verify canonical target stays inside our sandbox prefix.
                    if (!candidateFile.path.startsWith(tempExtractRoot.path + File.separator)) {
                        Timber.tag(TAG).w("Skipped unsafe zip entry: $rawEntryName")
                    } else {
                        val fileName = File(rawEntryName).name
                        val entryExt = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (entryExt in DeezLoadFormats.AUDIO_EXTENSIONS) {
                            val subfolder = File(rawEntryName).parent?.trim('/', '\\')
                                ?.takeIf { it.isNotBlank() }
                                ?.let(::sanitizePathSegment)
                                ?: archiveFolderName
                            val saved = insertIntoMusicMediaStore(
                                input = zis,
                                displayName = sanitizeFileName(fileName),
                                subfolder = subfolder
                            )
                            if (saved != null) {
                                savedOut.add(saved)
                            }
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun insertIntoMusicMediaStore(
        input: InputStream,
        displayName: String,
        subfolder: String?
    ): String? {
        val relativeDir = buildString {
            append(Environment.DIRECTORY_MUSIC)
            append('/')
            append(BASE_MUSIC_SUBDIR)
            if (!subfolder.isNullOrBlank()) {
                append('/')
                append(subfolder)
            }
        }
        val ext = displayName.substringAfterLast('.', "mp3").lowercase(Locale.ROOT)
        val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: when (ext) {
            "flac" -> "audio/flac"
            "opus" -> "audio/opus"
            "ogg", "oga" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            else -> "audio/mpeg"
        }

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativeDir)
            put(MediaStore.Audio.Media.IS_MUSIC, 1)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }

        val itemUri: Uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null

        return try {
            resolver.openOutputStream(itemUri)?.use { out ->
                input.copyTo(out, bufferSize = 64 * 1024)
            } ?: throw IllegalStateException("Cannot open output stream for $itemUri")

            val finalize = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(itemUri, finalize, null, null)

            queryFilePath(itemUri) ?: "$relativeDir/$displayName"
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Failed saving audio to MediaStore: $displayName")
            runCatching { resolver.delete(itemUri, null, null) }
            null
        }
    }

    private fun queryFilePath(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Audio.Media.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private suspend fun scanPaths(paths: List<String>) {
        val diskPaths = paths.filter { it.startsWith("/") }
        if (diskPaths.isEmpty()) return
        withTimeoutOrNull(15_000L) {
            suspendCancellableCoroutine { cont ->
                val remaining = AtomicInteger(diskPaths.size)
                MediaScannerConnection.scanFile(
                    context,
                    diskPaths.toTypedArray(),
                    null
                ) { _, _ ->
                    if (remaining.decrementAndGet() <= 0 && cont.isActive) {
                        cont.resume(Unit)
                    }
                }
            }
        }
    }

    private fun sanitizeFileName(name: String): String =
        name.replace(INVALID_FILENAME_CHARS, "_").trim().ifBlank { "track.mp3" }

    private fun sanitizePathSegment(segment: String): String =
        segment.replace(INVALID_FILENAME_CHARS, "_")
            .replace("..", "_")
            .trim('.', ' ', '_')
            .take(80)
            .ifBlank { "DeezLoad" }
}
