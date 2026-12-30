package eu.kanade.tachiyomi.data.upscale

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.finalizeDownloadFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.waifu2x.BatchImageUpscaler
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import mihon.core.archive.archiveReader
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.updates.model.UpdatesWithRelations
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Batch upscales downloaded chapters in place using the reader's image enhancement model.
 *
 * Works on the two download layouts: a chapter directory of image files and a chapter `.cbz`
 * archive. The original is backed up under `<storage>/upscale-originals/` before the first page is
 * overwritten, and the rewritten chapter carries [UPSCALE_MARKER_NAME] so the reader skips its
 * on-the-fly enhancement for it.
 */
@Inject
@SingleIn(AppScope::class)
class UpscaleManager(
    private val context: Context,
    private val downloadProvider: DownloadProvider,
    private val storageManager: StorageManager,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val sourceManager: SourceManager,
    private val preferences: ReaderPreferences,
) {

    private val _changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Emits after a chapter is rewritten or restored, so chapter lists can refresh. */
    val changes: SharedFlow<Unit> = _changes.asSharedFlow()

    private val _activeProgress = MutableStateFlow<Map<Long, Progress>>(emptyMap())

    /** Chapters currently being batch-upscaled, keyed by chapter id. */
    val activeProgress: StateFlow<Map<Long, Progress>> = _activeProgress.asStateFlow()

    /** Notifies observers that original backups were changed on disk outside an upscale job. */
    fun notifyOriginalsChanged() {
        _changes.tryEmit(Unit)
    }

    data class Progress(
        val chapterIndex: Int,
        val chapterTotal: Int,
        val chapterId: Long,
        val chapterName: String,
        val pageIndex: Int,
        val pageTotal: Int,
    ) {
        val percent: Int
            get() = if (pageTotal <= 0) 0 else ((pageIndex.coerceIn(0, pageTotal) * 100) / pageTotal)
    }

    sealed interface Outcome {
        data object Upscaled : Outcome
        data object AlreadyUpscaled : Outcome
        data object NotDownloaded : Outcome
        data object Unsupported : Outcome
        data class Skipped(val reason: String) : Outcome
        data class Failed(val message: String) : Outcome
    }

    suspend fun upscaleChapters(
        mangaId: Long,
        chapterIds: List<Long>,
        method: UpscaleMethod,
        onProgress: suspend (Progress) -> Unit = {},
    ): Map<Long, Outcome> {
        val manga = getManga.await(mangaId) ?: return emptyMap()
        val source = sourceManager.getOrStub(manga.source)
        val chapters = chapterIds.distinct().mapNotNull { getChapter.await(it) }
        val outcomes = linkedMapOf<Long, Outcome>()
        try {
            chapters.forEachIndexed { index, chapter ->
                currentCoroutineContext().ensureActive()
                val started = Progress(index, chapters.size, chapter.id, chapter.name, 0, 0)
                publishProgress(started)
                onProgress(started)
                val outcome = try {
                    upscaleChapter(manga, source, chapter, method) { pageIndex, pageTotal ->
                        val progress = Progress(
                            index,
                            chapters.size,
                            chapter.id,
                            chapter.name,
                            pageIndex + 1,
                            pageTotal,
                        )
                        publishProgress(progress)
                        onProgress(progress)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "UpscaleManager: failed to upscale ${chapter.name}" }
                    Outcome.Failed(e.message ?: e.javaClass.simpleName)
                } finally {
                    _activeProgress.update { it - chapter.id }
                }
                outcomes[chapter.id] = outcome
            }
        } finally {
            val ids = chapterIds.toSet()
            _activeProgress.update { current -> current - ids }
        }
        if (outcomes.values.any { it == Outcome.Upscaled }) _changes.tryEmit(Unit)
        return outcomes
    }

    private fun publishProgress(progress: Progress) {
        _activeProgress.update { it + (progress.chapterId to progress) }
    }

    suspend fun upscaleChapter(
        manga: Manga,
        source: Source,
        chapter: Chapter,
        method: UpscaleMethod,
        onPage: suspend (Int, Int) -> Unit = { _, _ -> },
    ): Outcome = withContext(Dispatchers.IO) {
        val entry = downloadProvider.findChapterDir(chapter, manga, source)
            ?: return@withContext Outcome.NotDownloaded
        val backupDir = originalsDirectoryFor(manga, source)
            ?: return@withContext Outcome.Failed("no backup directory")
        when {
            entry.isDirectory -> upscaleDirectory(entry, backupDir, chapter, method, onPage)
            entry.isFile && entry.name.orEmpty().endsWith(".cbz", ignoreCase = true) ->
                upscaleCbz(entry, backupDir, chapter, method, onPage)
            entry.isFile && entry.name.orEmpty().endsWith(".cstr", ignoreCase = true) -> Outcome.Unsupported
            else -> Outcome.Unsupported
        }
    }

    private suspend fun originalsDirectoryFor(manga: Manga, source: Source): UniFile? {
        val root = storageManager.getUpscaleOriginalsDirectory() ?: return null
        val sourceName = downloadProvider.getSourceDirName(source)
        val mangaName = downloadProvider.getMangaDirName(manga.title)
        return root.createDirectory(sourceName)?.createDirectory(mangaName)
    }

    private fun existingOriginalsDirectoryFor(manga: Manga, source: Source): UniFile? {
        val root = storageManager.getUpscaleOriginalsDirectory() ?: return null
        return root.findFile(downloadProvider.getSourceDirName(source))
            ?.findFile(downloadProvider.getMangaDirName(manga.title))
    }

    /**
     * Ids of chapters of [manga] that currently have an original backup, i.e. are batch-upscaled.
     */
    suspend fun enhancedChapterIds(manga: Manga, source: Source, chapters: List<Chapter>): Set<Long> {
        if (chapters.isEmpty()) return emptySet()
        val backupDir = existingOriginalsDirectoryFor(manga, source) ?: return emptySet()
        val names = withContext(Dispatchers.IO) {
            backupDir.listFiles().orEmpty().mapNotNull { it.name }.toSet()
        }
        if (names.isEmpty()) return emptySet()
        return chapters.filter { chapter ->
            downloadProvider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
                .any { it in names }
        }.mapTo(mutableSetOf()) { it.id }
    }

    /**
     * Ids of the given update rows whose chapter has an original backup (is enhanced).
     */
    suspend fun enhancedChapterIdsForUpdates(updates: List<UpdatesWithRelations>): Set<Long> =
        withContext(Dispatchers.IO) {
            val enhanced = mutableSetOf<Long>()
            updates.groupBy { it.mangaId }.forEach { (mangaId, mangaUpdates) ->
                val manga = getManga.await(mangaId) ?: return@forEach
                val source = sourceManager.getOrStub(manga.source)
                val backupDir = existingOriginalsDirectoryFor(manga, source) ?: return@forEach
                val names = backupDir.listFiles().orEmpty().mapNotNull { it.name }.toSet()
                if (names.isEmpty()) return@forEach
                mangaUpdates
                    .filter { update ->
                        downloadProvider.getValidChapterDirNames(
                            update.chapterName,
                            update.scanlator,
                            update.chapterUrl,
                        ).any { it in names }
                    }
                    .mapTo(enhanced) { it.chapterId }
            }
            enhanced
        }

    /**
     * Removes the backed-up originals of chapters that were deleted from downloads, so deleting an
     * enhanced chapter does not leave its original images behind in `upscale-originals/`.
     */
    suspend fun deleteOriginals(manga: Manga, source: Source, chapters: List<Chapter>): Unit =
        withContext(Dispatchers.IO) {
            if (chapters.isEmpty()) return@withContext
            val backupDir = existingOriginalsDirectoryFor(manga, source) ?: return@withContext
            var removed = false
            for (chapter in chapters) {
                var chapterRemoved = false
                val names = downloadProvider.getValidChapterDirNames(
                    chapter.name,
                    chapter.scanlator,
                    chapter.url,
                )
                for (name in names) {
                    val backup = backupDir.findFile(name) ?: continue
                    if (backup.exists()) {
                        deleteBackupAndPrune(backup)
                        chapterRemoved = true
                        removed = true
                    }
                }
                if (chapterRemoved) clearEnhancementCache(chapter)
            }
            if (removed) _changes.tryEmit(Unit)
        }

    /** Removes all backed-up originals of a manga whose downloads were deleted. */
    suspend fun deleteOriginalsForManga(manga: Manga, source: Source): Unit =
        withContext(Dispatchers.IO) {
            val root = storageManager.getUpscaleOriginalsDirectory() ?: return@withContext
            val sourceDir = root.findFile(downloadProvider.getSourceDirName(source)) ?: return@withContext
            val mangaDir = sourceDir.findFile(downloadProvider.getMangaDirName(manga.title))
                ?: return@withContext
            if (!mangaDir.exists()) return@withContext
            val deleted = runCatching { mangaDir.delete() }.getOrDefault(false)
            if (deleted) {
                if (sourceDir.listFiles().orEmpty().isEmpty()) sourceDir.delete()
                _changes.tryEmit(Unit)
            } else {
                logcat(LogPriority.WARN) { "UpscaleManager: failed to delete originals for ${manga.title}" }
            }
        }

    /**
     * Restores the backed-up original over a batch-upscaled chapter and removes the backup.
     */
    suspend fun restoreChapter(manga: Manga, source: Source, chapter: Chapter): Boolean = withContext(Dispatchers.IO) {
        val entry = downloadProvider.findChapterDir(chapter, manga, source) ?: return@withContext false
        val backupDir = existingOriginalsDirectoryFor(manga, source) ?: return@withContext false
        val name = entry.name ?: return@withContext false
        val backup = backupDir.findFile(name) ?: return@withContext false
        try {
            when {
                entry.isDirectory && backup.isDirectory -> {
                    entry.listFiles().orEmpty().forEach { it.delete() }
                    if (!copyDirectory(backup, entry)) throw IOException("incomplete restore")
                    backup.delete()
                }
                entry.isFile && backup.isFile -> {
                    val parent = entry.parentFile ?: return@withContext false
                    val tempName = "$name.restore"
                    parent.findFile(tempName)?.delete()
                    val temp = parent.createFile(tempName) ?: return@withContext false
                    backup.openInputStream().use { input ->
                        temp.openOutputStream().use { output -> input.copyTo(output) }
                    }
                    if (!entry.delete()) {
                        temp.delete()
                        return@withContext false
                    }
                    finalizeDownloadFile(temp, parent, name)
                    backup.delete()
                }
                else -> return@withContext false
            }
            clearEnhancementCache(chapter)
            _changes.tryEmit(Unit)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "UpscaleManager: restore failed for ${chapter.name}" }
            false
        }
    }

    private suspend fun upscaleDirectory(
        entry: UniFile,
        backupDir: UniFile,
        chapter: Chapter,
        method: UpscaleMethod,
        onPage: suspend (Int, Int) -> Unit,
    ): Outcome {
        if (entry.findFile(UPSCALE_MARKER_NAME) != null) return Outcome.AlreadyUpscaled
        val files = entry.listFiles().orEmpty()
            .filter { it.isFile && isUpscaleSourceImage(it.name.orEmpty()) }
            .sortedBy { it.name }
        if (files.isEmpty()) return Outcome.Skipped("no images")

        val backup = ensureDirectoryBackup(entry, backupDir)
            ?: return Outcome.Failed("backup failed")
        var upscaledAny = false
        try {
            files.forEachIndexed { index, file ->
                currentCoroutineContext().ensureActive()
                onPage(index, files.size)
                val sourceName = file.name.orEmpty()
                val bytes = file.openInputStream().use { it.readBytes() }
                val rewritten = upscalePageBytes(bytes, sourceName, index, method)
                if (rewritten != null) {
                    replaceFile(entry, file, rewritten)
                    upscaledAny = true
                }
            }
            if (upscaledAny) writeMarker(entry)
        } catch (e: CancellationException) {
            if (restoreEntry(entry, backup)) deleteBackupAndPrune(backup)
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "UpscaleManager: directory upscale failed for ${chapter.name}" }
            if (restoreEntry(entry, backup)) deleteBackupAndPrune(backup)
            return Outcome.Failed(e.message ?: e.javaClass.simpleName)
        }
        if (!upscaledAny) {
            deleteBackupAndPrune(backup)
            return Outcome.Skipped("no pages upscaled")
        }

        clearEnhancementCache(chapter)
        return Outcome.Upscaled
    }

    private suspend fun upscaleCbz(
        entry: UniFile,
        backupDir: UniFile,
        chapter: Chapter,
        method: UpscaleMethod,
        onPage: suspend (Int, Int) -> Unit,
    ): Outcome {
        val name = entry.name.orEmpty()
        val parent = entry.parentFile ?: return Outcome.Failed("no parent directory")

        val tempName = name + Downloader.TMP_DIR_SUFFIX
        parent.findFile(tempName)?.delete()
        val temp = parent.createFile(tempName) ?: return Outcome.Failed("could not create temp archive")
        var backup: UniFile? = null
        try {
            val outcome = entry.archiveReader(context).use { reader ->
                val entryNames = reader.useEntries { sequence ->
                    sequence.filter { it.isFile }.map { it.name }.toList()
                }
                if (entryNames.any { it == UPSCALE_MARKER_NAME }) return@use Outcome.AlreadyUpscaled
                val pageTotal = entryNames.count(::isUpscaleSourceImage)
                if (pageTotal == 0) return@use Outcome.Skipped("no images")
                var pageIndex = 0
                var upscaledAny = false
                ZipWriter(context, temp).use { writer ->
                    entryNames.forEach { entryName ->
                        currentCoroutineContext().ensureActive()
                        val bytes = reader.getInputStream(entryName)?.use { it.readBytes() }
                            ?: throw IOException("Cannot read archive entry $entryName")
                        if (isUpscaleSourceImage(entryName)) {
                            onPage(pageIndex, pageTotal)
                            val rewritten = upscalePageBytes(bytes, entryName, pageIndex, method)
                            if (rewritten != null) upscaledAny = true
                            writer.writeBytes(entryName, rewritten ?: bytes)
                            pageIndex++
                        } else {
                            writer.writeBytes(entryName, bytes)
                        }
                    }
                    if (upscaledAny) {
                        writer.writeBytes(UPSCALE_MARKER_NAME, UPSCALE_MARKER_CONTENT.toByteArray())
                    }
                }
                if (upscaledAny) Outcome.Upscaled else Outcome.Skipped("no pages upscaled")
            }
            if (outcome != Outcome.Upscaled) {
                temp.delete()
                return outcome
            }
            backup = ensureFileBackup(entry, backupDir)
            if (backup == null) {
                temp.delete()
                return Outcome.Failed("backup failed")
            }
            if (!entry.delete()) {
                temp.delete()
                deleteBackupAndPrune(backup)
                return Outcome.Failed("could not replace chapter archive")
            }
            finalizeDownloadFile(temp, parent, name)
            clearEnhancementCache(chapter)
            return Outcome.Upscaled
        } catch (e: CancellationException) {
            temp.delete()
            backup?.let { if (restoreEntry(entry, it)) deleteBackupAndPrune(it) }
            throw e
        } catch (e: Exception) {
            temp.delete()
            logcat(LogPriority.ERROR, e) { "UpscaleManager: CBZ upscale failed for ${chapter.name}" }
            backup?.let { if (restoreEntry(entry, it)) deleteBackupAndPrune(it) }
            return Outcome.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    private suspend fun upscalePageBytes(
        bytes: ByteArray,
        entryName: String,
        pageId: Int,
        method: UpscaleMethod,
    ): ByteArray? {
        val format = upscaleImageFormatFor(entryName) ?: return null
        val bitmap = try {
            BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
            )
        } catch (e: OutOfMemoryError) {
            logcat(LogPriority.ERROR, e) { "UpscaleManager: out of memory decoding $entryName" }
            null
        } ?: return null
        var upscaled: Bitmap? = null
        try {
            val result = try {
                BatchImageUpscaler.upscale(context, preferences, method, bitmap, pageId)
            } catch (e: BatchImageUpscaler.SkippedException) {
                logcat(LogPriority.INFO) { "UpscaleManager: skipped $entryName (${e.message})" }
                return null
            } catch (e: OutOfMemoryError) {
                logcat(LogPriority.WARN, e) { "UpscaleManager: out of memory upscaling $entryName" }
                return null
            }
            upscaled = result
            return encodeBitmap(result, format)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
            if (upscaled != null && !upscaled.isRecycled) upscaled.recycle()
        }
    }

    private fun encodeBitmap(bitmap: Bitmap, format: UpscaleImageFormat): ByteArray {
        val out = ByteArrayOutputStream()
        val (compressFormat, quality) = when (format) {
            UpscaleImageFormat.JPEG -> Bitmap.CompressFormat.JPEG to 92
            UpscaleImageFormat.PNG -> Bitmap.CompressFormat.PNG to 100
            UpscaleImageFormat.WEBP -> webpFormat() to 95
        }
        if (!bitmap.compress(compressFormat, quality, out)) {
            throw IOException("Failed to encode ${format.extension} image")
        }
        return out.toByteArray()
    }

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            Bitmap.CompressFormat.WEBP
        }

    private fun replaceFile(dir: UniFile, file: UniFile, bytes: ByteArray) {
        val name = file.name ?: throw IOException("Chapter file has no name")
        val tempName = "$name.upscale"
        dir.findFile(tempName)?.delete()
        val temp = dir.createFile(tempName) ?: throw IOException("Cannot create $tempName")
        temp.openOutputStream().use { it.write(bytes) }
        if (!file.delete()) {
            temp.delete()
            throw IOException("Cannot replace $name")
        }
        finalizeDownloadFile(temp, dir, name)
    }

    private fun writeMarker(dir: UniFile) {
        dir.findFile(UPSCALE_MARKER_NAME)?.delete()
        val marker = dir.createFile(UPSCALE_MARKER_NAME) ?: throw IOException("Cannot create upscale marker")
        marker.openOutputStream().use { it.write(UPSCALE_MARKER_CONTENT.toByteArray()) }
    }

    private fun ensureFileBackup(entry: UniFile, backupDir: UniFile): UniFile? {
        val name = entry.name ?: return null
        val existing = backupDir.findFile(name)
        if (existing != null && existing.exists()) return existing
        val dest = backupDir.createFile(name) ?: return null
        return try {
            entry.openInputStream().use { input ->
                dest.openOutputStream().use { output -> input.copyTo(output) }
            }
            dest
        } catch (e: Exception) {
            dest.delete()
            logcat(LogPriority.ERROR, e) { "UpscaleManager: failed to back up $name" }
            null
        }
    }

    private fun ensureDirectoryBackup(entry: UniFile, backupDir: UniFile): UniFile? {
        val name = entry.name ?: return null
        val existing = backupDir.findFile(name)
        if (existing != null && existing.exists()) return existing
        val dest = backupDir.createDirectory(name) ?: return null
        return try {
            if (!copyDirectory(entry, dest)) throw IOException("incomplete backup")
            dest
        } catch (e: Exception) {
            dest.delete()
            logcat(LogPriority.ERROR, e) { "UpscaleManager: failed to back up $name" }
            null
        }
    }

    private fun copyDirectory(source: UniFile, dest: UniFile): Boolean {
        val children = source.listFiles().orEmpty()
        for (child in children) {
            val name = child.name ?: return false
            if (child.isDirectory) {
                val sub = dest.createDirectory(name) ?: return false
                if (!copyDirectory(child, sub)) return false
            } else if (child.isFile) {
                val out = dest.createFile(name) ?: return false
                child.openInputStream().use { input ->
                    out.openOutputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        return true
    }

    private fun restoreEntry(entry: UniFile, backup: UniFile): Boolean {
        return try {
            if (entry.isDirectory) {
                entry.listFiles().orEmpty().forEach { it.delete() }
                if (!copyDirectory(backup, entry)) throw IOException("incomplete rollback")
            } else {
                val parent = entry.parentFile
                val name = entry.name
                if (parent != null && name != null) {
                    entry.delete()
                    val target = parent.createFile(name) ?: throw IOException("cannot recreate $name")
                    backup.openInputStream().use { input ->
                        target.openOutputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "UpscaleManager: rollback failed" }
            false
        }
    }

    /** Deletes a backup file/directory and prunes empty manga/source folders it leaves behind. */
    private fun deleteBackupAndPrune(backup: UniFile) {
        runCatching {
            if (backup.exists()) backup.delete()
            val mangaDir = backup.parentFile
            if (mangaDir != null && mangaDir.listFiles().orEmpty().isEmpty()) {
                mangaDir.delete()
                val sourceDir = mangaDir.parentFile
                if (sourceDir != null && sourceDir.listFiles().orEmpty().isEmpty()) {
                    sourceDir.delete()
                }
            }
        }.onFailure { logcat(LogPriority.WARN, it) { "UpscaleManager: failed to remove backup" } }
    }

    private fun clearEnhancementCache(chapter: Chapter) {
        runCatching {
            ImageEnhancementCache.init(context)
            ImageEnhancementCache.clearChapterCache(chapter.mangaId, chapter.id)
        }
    }
}
