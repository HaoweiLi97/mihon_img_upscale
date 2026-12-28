package eu.kanade.tachiyomi.ui.storage

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.storage.ExplorerEntry
import eu.kanade.tachiyomi.data.storage.ScannedTitle
import eu.kanade.tachiyomi.data.storage.StorageEntryKind
import eu.kanade.tachiyomi.data.storage.StorageExplorer
import eu.kanade.tachiyomi.data.storage.StorageExplorerSection
import eu.kanade.tachiyomi.data.upscale.UpscaleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.MangaCover

data class ExplorerTitleUi(
    val key: String,
    val file: UniFile,
    val name: String,
    val sourceName: String,
    val section: StorageExplorerSection,
    val chapterCount: Int,
    val tempCount: Int,
    val inLibrary: Boolean?,
    val mangaId: Long?,
    val cover: MangaCover?,
    val sizeBytes: Long = 0L,
    val entries: List<ExplorerEntry>? = null,
    val entriesLoading: Boolean = false,
    val leftoverCount: Int? = null,
)

data class StorageExplorerUiState(
    val loading: Boolean = true,
    val downloads: List<ExplorerTitleUi> = emptyList(),
    val originals: List<ExplorerTitleUi> = emptyList(),
    val downloadsTotal: Long = 0L,
    val originalsTotal: Long = 0L,
    val expanded: Set<String> = emptySet(),
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class)
class StorageExplorerViewModel(
    private val storageExplorer: StorageExplorer,
    private val downloadCache: DownloadCache,
    private val upscaleManager: UpscaleManager,
) : ViewModel() {

    private val _state = MutableStateFlow(StorageExplorerUiState())
    val state: StateFlow<StorageExplorerUiState> = _state.asStateFlow()

    private var scanJob: Job? = null

    init {
        refresh()
    }

    fun refresh() {
        scanJob?.cancel()
        _state.value = StorageExplorerUiState(loading = true)
        scanJob = viewModelScope.launch {
            val (downloads, downloadsTotal) = loadSection { storageExplorer.scanDownloads() }
            val (originals, originalsTotal) = loadSection { storageExplorer.scanOriginals() }
            _state.update {
                it.copy(
                    loading = false,
                    downloads = downloads,
                    originals = originals,
                    downloadsTotal = downloadsTotal,
                    originalsTotal = originalsTotal,
                )
            }
        }
    }

    fun toggleExpand(key: String) {
        val current = _state.value
        if (key in current.expanded) {
            _state.update { it.copy(expanded = it.expanded - key) }
            return
        }
        val title = findTitle(key) ?: return
        _state.update { it.copy(expanded = it.expanded + key) }
        if (title.entries != null || title.entriesLoading) return
        updateTitle(key) { it.copy(entriesLoading = true) }
        viewModelScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    storageExplorer.loadEntries(title.file, title.section, title.mangaId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            updateTitle(key) { t ->
                t.copy(
                    entries = loaded?.entries ?: emptyList(),
                    leftoverCount = loaded?.leftoverCount,
                    entriesLoading = false,
                )
            }
        }
    }

    fun deleteTitle(key: String) {
        val title = findTitle(key) ?: return
        viewModelScope.launch {
            val (deleted, removedBytes) = withContext(Dispatchers.IO) {
                val size = if (title.sizeBytes > 0L) title.sizeBytes else storageExplorer.sizeOf(title.file)
                storageExplorer.delete(title.file) to size
            }
            if (!deleted) return@launch
            onSectionChanged(title.section)
            _state.update { s ->
                val expanded = s.expanded - key
                when (title.section) {
                    StorageExplorerSection.DOWNLOADS -> s.copy(
                        downloads = s.downloads.filterNot { it.key == key },
                        downloadsTotal = s.downloadsTotal.subtractClamped(removedBytes),
                        expanded = expanded,
                    )
                    StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(
                        originals = s.originals.filterNot { it.key == key },
                        originalsTotal = s.originalsTotal.subtractClamped(removedBytes),
                        expanded = expanded,
                    )
                }
            }
        }
    }

    fun deleteEntry(titleKey: String, entryName: String) {
        val title = findTitle(titleKey) ?: return
        val entry = title.entries?.firstOrNull { it.name == entryName } ?: return
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) { storageExplorer.delete(entry.file) }
            if (!deleted) return@launch
            onSectionChanged(title.section)
            updateTitle(titleKey) { t ->
                t.copy(
                    entries = t.entries?.filterNot { it.name == entryName },
                    chapterCount = if (entry.kind == StorageEntryKind.CHAPTER) {
                        (t.chapterCount - 1).coerceAtLeast(0)
                    } else {
                        t.chapterCount
                    },
                    tempCount = if (entry.kind == StorageEntryKind.TEMP) {
                        (t.tempCount - 1).coerceAtLeast(0)
                    } else {
                        t.tempCount
                    },
                    leftoverCount = if (entry.isLeftover) {
                        t.leftoverCount?.minus(1)?.coerceAtLeast(0)
                    } else {
                        t.leftoverCount
                    },
                    sizeBytes = t.sizeBytes.subtractClamped(entry.sizeBytes),
                )
            }
            adjustTotal(title.section, entry.sizeBytes)
        }
    }

    fun deleteAllTempFolders() {
        val titles = _state.value.downloads.filter { it.tempCount > 0 }
        if (titles.isEmpty()) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                storageExplorer.deleteTempFolders(titles.map { it.key to it.file })
            }
            if (result.removedCount > 0) onSectionChanged(StorageExplorerSection.DOWNLOADS)
            _state.update { s ->
                s.copy(
                    downloads = s.downloads.map { t ->
                        val cleaned = result.perTitle[t.key] ?: return@map t
                        t.copy(
                            tempCount = (t.tempCount - cleaned.removedCount).coerceAtLeast(0),
                            entries = t.entries?.filterNot { entry ->
                                entry.kind == StorageEntryKind.TEMP && entry.name in cleaned.removedNames
                            },
                            sizeBytes = t.sizeBytes.subtractClamped(cleaned.bytes),
                        )
                    },
                    downloadsTotal = s.downloadsTotal.subtractClamped(
                        result.perTitle.values.sumOf { it.bytes },
                    ),
                )
            }
        }
    }

    /**
     * Scans a section and sums every title's size off the main thread; the UI stays on its loading
     * screen until both sections are complete.
     */
    private suspend fun loadSection(scan: suspend () -> List<ScannedTitle>): Pair<List<ExplorerTitleUi>, Long> =
        coroutineScope {
            val scanned = scan()
            val sizes = LongArray(scanned.size)
            val mutex = Mutex()
            val permits = Semaphore(SIZE_PARALLELISM)
            scanned.mapIndexed { index, title ->
                launch(Dispatchers.IO) {
                    permits.withPermit {
                        val size = storageExplorer.sizeOf(title.file)
                        mutex.withLock { sizes[index] = size }
                    }
                }
            }.joinAll()
            val titles = scanned.mapIndexed { index, title ->
                title.toUi().copy(sizeBytes = sizes[index])
            }.sortedWith(SIZE_COMPARATOR)
            titles to sizes.sum()
        }

    private fun adjustTotal(section: StorageExplorerSection, delta: Long) = _state.update { s ->
        when (section) {
            StorageExplorerSection.DOWNLOADS -> s.copy(
                downloadsTotal = s.downloadsTotal.subtractClamped(delta),
            )
            StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(
                originalsTotal = s.originalsTotal.subtractClamped(delta),
            )
        }
    }

    private fun findTitle(key: String): ExplorerTitleUi? {
        val state = _state.value
        return (state.downloads + state.originals).firstOrNull { it.key == key }
    }

    private fun updateTitle(key: String, transform: (ExplorerTitleUi) -> ExplorerTitleUi) = _state.update { s ->
        s.copy(
            downloads = s.downloads.map { if (it.key == key) transform(it) else it },
            originals = s.originals.map { if (it.key == key) transform(it) else it },
        )
    }

    private fun onSectionChanged(section: StorageExplorerSection) {
        when (section) {
            StorageExplorerSection.DOWNLOADS -> downloadCache.invalidateCache()
            StorageExplorerSection.UPSCALE_ORIGINALS -> upscaleManager.notifyOriginalsChanged()
        }
    }

    private fun ScannedTitle.toUi(): ExplorerTitleUi = ExplorerTitleUi(
        key = "${section.name}:${file.uri}",
        file = file,
        name = name,
        sourceName = sourceName,
        section = section,
        chapterCount = chapterCount,
        tempCount = tempCount,
        inLibrary = inLibrary,
        mangaId = mangaId,
        cover = cover,
    )

    private fun Long.subtractClamped(delta: Long?): Long {
        if (delta == null) return this
        return (this - delta).coerceAtLeast(0)
    }

    companion object {
        private const val SIZE_PARALLELISM = 8
        private val SIZE_COMPARATOR = compareBy<ExplorerTitleUi>(
            { -(it.sizeBytes) },
            { it.name.lowercase() },
        )
    }
}
