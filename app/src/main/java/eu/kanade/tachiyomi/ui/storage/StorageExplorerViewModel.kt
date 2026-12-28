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
    val sizeBytes: Long? = null,
    val entries: List<ExplorerEntry>? = null,
    val entriesLoading: Boolean = false,
    val leftoverCount: Int? = null,
)

data class StorageExplorerUiState(
    val loading: Boolean = true,
    val downloads: List<ExplorerTitleUi> = emptyList(),
    val originals: List<ExplorerTitleUi> = emptyList(),
    val downloadsTotal: Long? = null,
    val downloadsDone: Boolean = false,
    val originalsTotal: Long? = null,
    val originalsDone: Boolean = false,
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
        _state.update {
            it.copy(
                loading = true,
                downloads = emptyList(),
                originals = emptyList(),
                downloadsTotal = null,
                downloadsDone = false,
                originalsTotal = null,
                originalsDone = false,
                expanded = emptySet(),
            )
        }
        scanJob = viewModelScope.launch {
            val downloads = withContext(Dispatchers.IO) { storageExplorer.scanDownloads() }
            val originals = withContext(Dispatchers.IO) { storageExplorer.scanOriginals() }
            _state.update {
                it.copy(
                    loading = false,
                    downloads = downloads.map { title -> title.toUi() },
                    originals = originals.map { title -> title.toUi() },
                )
            }
            computeSizes(StorageExplorerSection.DOWNLOADS)
            computeSizes(StorageExplorerSection.UPSCALE_ORIGINALS)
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
                val size = title.sizeBytes ?: storageExplorer.sizeOf(title.file)
                storageExplorer.delete(title.file) to size
            }
            if (!deleted) return@launch
            onSectionChanged(title.section)
            _state.update { s ->
                val expanded = s.expanded - key
                when (title.section) {
                    StorageExplorerSection.DOWNLOADS -> s.copy(
                        downloads = s.downloads.filterNot { it.key == key },
                        downloadsTotal = totalAfterRemoving(s.downloadsTotal, removedBytes),
                        expanded = expanded,
                    )
                    StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(
                        originals = s.originals.filterNot { it.key == key },
                        originalsTotal = totalAfterRemoving(s.originalsTotal, removedBytes),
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
                    sizeBytes = t.sizeBytes?.let { (it - entry.sizeBytes).coerceAtLeast(0) },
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
                            sizeBytes = t.sizeBytes?.let { (it - cleaned.bytes).coerceAtLeast(0) },
                        )
                    },
                    downloadsTotal = totalAfterRemoving(s.downloadsTotal, result.perTitle.values.sumOf { it.bytes }),
                )
            }
        }
    }

    private suspend fun computeSizes(section: StorageExplorerSection) = coroutineScope {
        val initial = titlesOf(section)
        if (initial.isEmpty()) {
            setProgress(section, 0L, done = true)
            return@coroutineScope
        }
        val mutex = Mutex()
        val permits = Semaphore(SIZE_PARALLELISM)
        var total = 0L
        var processed = 0
        initial.map { title ->
            launch {
                permits.withPermit {
                    val size = storageExplorer.sizeOf(title.file)
                    mutex.withLock {
                        total += size
                        processed++
                        val done = processed == initial.size
                        val current = titlesOf(section).firstOrNull { it.key == title.key }
                        if (current != null) {
                            updateSection(section) { list ->
                                list.map { t -> if (t.key == title.key) t.copy(sizeBytes = size) else t }
                                    .sortedWith(SIZE_COMPARATOR)
                            }
                        }
                        setProgress(section, total, done)
                    }
                }
            }
        }.joinAll()
    }

    private fun titlesOf(section: StorageExplorerSection): List<ExplorerTitleUi> = when (section) {
        StorageExplorerSection.DOWNLOADS -> _state.value.downloads
        StorageExplorerSection.UPSCALE_ORIGINALS -> _state.value.originals
    }

    private fun updateSection(
        section: StorageExplorerSection,
        transform: (List<ExplorerTitleUi>) -> List<ExplorerTitleUi>,
    ) = _state.update { s ->
        when (section) {
            StorageExplorerSection.DOWNLOADS -> s.copy(downloads = transform(s.downloads))
            StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(originals = transform(s.originals))
        }
    }

    private fun setProgress(section: StorageExplorerSection, total: Long, done: Boolean) = _state.update { s ->
        when (section) {
            StorageExplorerSection.DOWNLOADS -> s.copy(downloadsTotal = total, downloadsDone = done)
            StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(originalsTotal = total, originalsDone = done)
        }
    }

    private fun adjustTotal(section: StorageExplorerSection, delta: Long) = _state.update { s ->
        when (section) {
            StorageExplorerSection.DOWNLOADS -> s.copy(
                downloadsTotal = totalAfterRemoving(s.downloadsTotal, delta),
            )
            StorageExplorerSection.UPSCALE_ORIGINALS -> s.copy(
                originalsTotal = totalAfterRemoving(s.originalsTotal, delta),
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
    )

    private fun totalAfterRemoving(total: Long?, removedSize: Long?): Long? {
        if (total == null || removedSize == null) return total
        return (total - removedSize).coerceAtLeast(0)
    }

    companion object {
        private const val SIZE_PARALLELISM = 4
        private val SIZE_COMPARATOR = compareBy<ExplorerTitleUi>(
            { it.sizeBytes == null },
            { -(it.sizeBytes ?: 0L) },
            { it.name.lowercase() },
        )
    }
}
