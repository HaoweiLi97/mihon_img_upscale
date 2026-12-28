package eu.kanade.tachiyomi.data.storage

import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager

enum class StorageExplorerSection {
    DOWNLOADS,
    UPSCALE_ORIGINALS,
}

data class ScannedTitle(
    val name: String,
    val sourceName: String,
    val section: StorageExplorerSection,
    val file: UniFile,
    val chapterCount: Int,
    val tempCount: Int,
    val inLibrary: Boolean?,
    val mangaId: Long?,
)

data class ExplorerEntry(
    val name: String,
    val file: UniFile,
    val kind: StorageEntryKind,
    val isLeftover: Boolean,
    val sizeBytes: Long,
)

data class LoadedEntries(
    val entries: List<ExplorerEntry>,
    val leftoverCount: Int,
)

data class TitleTempCleanup(
    val removedCount: Int,
    val bytes: Long,
    val removedNames: Set<String>,
)

data class TempCleanupResult(
    val removedCount: Int,
    val failedCount: Int,
    val perTitle: Map<String, TitleTempCleanup>,
)

/**
 * Disk-first view of the storage root: scans `downloads/` and `upscale-originals/` directly so
 * leftovers that no longer match the database are still visible and deletable.
 */
@Inject
@SingleIn(AppScope::class)
class StorageExplorer(
    private val storageManager: StorageManager,
    private val downloadProvider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val getLibraryManga: GetLibraryManga,
    private val getChaptersByMangaId: GetChaptersByMangaId,
) {

    private data class LibraryLookup(
        val sourceIdsByDir: Map<String, Long>,
        val mangaIdsByTitleDir: Map<Long, Map<String, Long>>,
    )

    suspend fun scanDownloads(): List<ScannedTitle> = withContext(Dispatchers.IO) {
        val root = storageManager.getDownloadsDirectory() ?: return@withContext emptyList()
        val lookup = buildLibraryLookup()
        buildList {
            dirsOf(root).forEach { sourceDir ->
                ensureActive()
                val sourceName = sourceDir.name.orEmpty()
                val sourceId = lookup.sourceIdsByDir[sourceName.lowercase()]
                val mangaIdsByDir = sourceId?.let { lookup.mangaIdsByTitleDir[it] }.orEmpty()
                dirsOf(sourceDir).forEach { titleDir ->
                    val (chapters, temps) = countEntries(titleDir)
                    val titleName = titleDir.name.orEmpty()
                    val mangaId = StorageExplorerRules.resolveLibraryMangaId(
                        lookup.mangaIdsByTitleDir,
                        sourceId,
                        titleName,
                    )
                    add(
                        ScannedTitle(
                            name = titleName,
                            sourceName = sourceName,
                            section = StorageExplorerSection.DOWNLOADS,
                            file = titleDir,
                            chapterCount = chapters,
                            tempCount = temps,
                            inLibrary = mangaId != null,
                            mangaId = mangaId,
                        ),
                    )
                }
            }
        }
    }

    suspend fun scanOriginals(): List<ScannedTitle> = withContext(Dispatchers.IO) {
        val root = storageManager.getUpscaleOriginalsDirectory() ?: return@withContext emptyList()
        buildList {
            dirsOf(root).forEach { sourceDir ->
                ensureActive()
                val sourceName = sourceDir.name.orEmpty()
                dirsOf(sourceDir).forEach { titleDir ->
                    val (chapters, temps) = countEntries(titleDir)
                    add(
                        ScannedTitle(
                            name = titleDir.name.orEmpty(),
                            sourceName = sourceName,
                            section = StorageExplorerSection.UPSCALE_ORIGINALS,
                            file = titleDir,
                            chapterCount = chapters,
                            tempCount = temps,
                            inLibrary = null,
                            mangaId = null,
                        ),
                    )
                }
            }
        }
    }

    suspend fun loadEntries(file: UniFile, section: StorageExplorerSection, mangaId: Long?): LoadedEntries =
        withContext(Dispatchers.IO) {
            val validNames: Set<String>? = if (section == StorageExplorerSection.DOWNLOADS && mangaId != null) {
                getChaptersByMangaId.await(mangaId)
                    .flatMapTo(mutableSetOf()) { chapter ->
                        downloadProvider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
                    }
            } else {
                null
            }
            val entries = file.listFiles().orEmpty().mapNotNull { child ->
                val name = child.name ?: return@mapNotNull null
                val kind = StorageExplorerRules.entryKind(name, child.isDirectory)
                if (kind == StorageEntryKind.IGNORED) return@mapNotNull null
                val leftover = validNames != null &&
                    kind == StorageEntryKind.CHAPTER &&
                    StorageExplorerRules.isLeftoverChapter(name, validNames)
                ExplorerEntry(
                    name = name,
                    file = child,
                    kind = kind,
                    isLeftover = leftover,
                    sizeBytes = recursiveSize(child),
                )
            }.sortedWith(
                compareBy<ExplorerEntry>(
                    { it.kind == StorageEntryKind.TEMP },
                    { it.kind == StorageEntryKind.IGNORED },
                    { it.name.lowercase() },
                ),
            )
            LoadedEntries(entries = entries, leftoverCount = entries.count { it.isLeftover })
        }

    suspend fun sizeOf(file: UniFile): Long = withContext(Dispatchers.IO) { recursiveSize(file) }

    suspend fun delete(file: UniFile): Boolean = withContext(Dispatchers.IO) { file.delete() }

    suspend fun deleteTempFolders(titles: List<Pair<String, UniFile>>): TempCleanupResult =
        withContext(Dispatchers.IO) {
            var removedCount = 0
            var failedCount = 0
            val perTitle = mutableMapOf<String, TitleTempCleanup>()
            titles.forEach { (key, titleDir) ->
                ensureActive()
                val temps = titleDir.listFiles().orEmpty().filter { child ->
                    StorageExplorerRules.entryKind(child.name.orEmpty(), child.isDirectory) == StorageEntryKind.TEMP
                }
                if (temps.isEmpty()) return@forEach
                val removedNames = mutableSetOf<String>()
                var bytes = 0L
                temps.forEach { temp ->
                    val size = recursiveSize(temp)
                    val name = temp.name.orEmpty()
                    if (temp.delete()) {
                        removedCount++
                        removedNames += name
                        bytes += size
                    } else {
                        failedCount++
                    }
                }
                if (removedNames.isNotEmpty()) {
                    perTitle[key] = TitleTempCleanup(
                        removedCount = removedNames.size,
                        bytes = bytes,
                        removedNames = removedNames,
                    )
                }
            }
            TempCleanupResult(removedCount = removedCount, failedCount = failedCount, perTitle = perTitle)
        }

    private suspend fun buildLibraryLookup(): LibraryLookup {
        val sources: List<Source> = sourceManager.getOnlineSources() + sourceManager.getStubSources()
        val sourceIdsByDir = sources.associate { downloadProvider.getSourceDirName(it).lowercase() to it.id }
        val mangaIdsByTitleDir = getLibraryManga.await()
            .groupBy({ it.manga.source }) { manga ->
                downloadProvider.getMangaDirName(manga.manga.title).lowercase() to manga.id
            }
            .mapValues { (_, pairs) -> pairs.toMap() }
        return LibraryLookup(sourceIdsByDir = sourceIdsByDir, mangaIdsByTitleDir = mangaIdsByTitleDir)
    }

    private fun dirsOf(parent: UniFile): List<UniFile> = parent.listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.isNullOrBlank() }

    private fun countEntries(titleDir: UniFile): Pair<Int, Int> {
        var chapters = 0
        var temps = 0
        titleDir.listFiles().orEmpty().forEach { child ->
            when (StorageExplorerRules.entryKind(child.name.orEmpty(), child.isDirectory)) {
                StorageEntryKind.CHAPTER -> chapters++
                StorageEntryKind.TEMP -> temps++
                StorageEntryKind.IGNORED -> Unit
            }
        }
        return chapters to temps
    }

    private fun recursiveSize(file: UniFile): Long {
        if (file.isDirectory) {
            return file.listFiles().orEmpty().sumOf { recursiveSize(it) }
        }
        return file.length().coerceAtLeast(0)
    }
}
