package eu.kanade.tachiyomi.ui.browse.source.local

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.CreationExtras
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ViewModelAssistedFactoryKey
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalThumbnailLoader
import tachiyomi.source.local.io.LocalBook
import tachiyomi.source.local.io.LocalSourceFileSystem
import tachiyomi.source.local.io.RemoteComicConnection
import tachiyomi.source.local.io.RemoteComicLibrary
import tachiyomi.source.local.io.RemoteComicProtocol
import java.io.File
import kotlin.coroutines.coroutineContext

@AssistedInject
class LocalBrowserViewModel(
    @Assisted private val savedState: SavedStateHandle,
    private val fileSystem: LocalSourceFileSystem,
    val preferences: StoragePreferences,
    private val thumbnails: LocalThumbnailLoader,
    private val remoteComics: RemoteComicLibrary,
    private val localSource: LocalSource,
    private val mangaRepository: MangaRepository,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val getChapters: GetChaptersByMangaId,
) : ViewModel() {
    @AssistedFactory
    @ViewModelAssistedFactoryKey(LocalBrowserViewModel::class)
    @ContributesIntoMap(AppScope::class)
    fun interface Factory : ViewModelAssistedFactory {
        override fun create(extras: CreationExtras): LocalBrowserViewModel = create(extras.createSavedStateHandle())

        fun create(@Assisted savedState: SavedStateHandle): LocalBrowserViewModel
    }

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState
    private val eventChannel = Channel<Event>(Channel.BUFFERED)
    val events = eventChannel.receiveAsFlow()
    private var loadJob: Job? = null
    private var path = savedState.get<ArrayList<String>>("local_browser_path")?.toList().orEmpty()
    private var protocol = RemoteComicProtocol.entries.firstOrNull {
        it.id == savedState.get<String>("local_browser_protocol")
    }
    private var localIdentity = ""
    private var connections = emptyMap<RemoteComicProtocol, RemoteComicConnection>()

    init {
        viewModelScope.launch {
            combine(
                preferences.localComicDirectory.changes(),
                preferences.baseStorageDirectory.changes(),
                remoteComics.changes(RemoteComicProtocol.WebDav),
                remoteComics.changes(RemoteComicProtocol.Smb),
            ) { local, base, webDav, smb ->
                local.ifBlank { base } to listOfNotNull(webDav, smb)
            }.collect { (local, remote) ->
                localIdentity = local
                connections = remote.associateBy { it.protocol }
                if (protocol !in connections) protocol = null
                refresh()
            }
        }
    }

    fun selectRoot(root: RemoteComicProtocol?) {
        if (root == protocol || (root != null && root !in connections)) return
        protocol = root
        refresh()
    }

    fun refresh() {
        loadJob?.cancel()
        val connection = connections[protocol]
        val identity = connection?.let { "${it.protocol.id}:${it.id}" } ?: localIdentity
        if (savedState.get<String>("local_browser_root") != identity) path = emptyList()
        savedState["local_browser_root"] = identity
        savedState["local_browser_protocol"] = protocol?.id
        savedState["local_browser_path"] = ArrayList(path)
        mutableState.update {
            it.copy(
                loading = true,
                error = false,
                directory = null,
                entries = emptyList(),
                protocol = protocol,
                connections = connections.keys,
                rootName = protocol?.label.orEmpty(),
                rootKey = identity,
                path = path,
            )
        }
        val requestedPath = path.toList()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                if (connection != null) {
                    val entries = remoteComics.list(connection, requestedPath).map { file ->
                        Entry(
                            name = file.name,
                            directory = file.directory,
                            image = file.image,
                            modified = file.modified,
                            key = remoteComics.bookUrl(connection, requestedPath + file.name, file.directory),
                        )
                    }
                    coroutineContext.ensureActive()
                    withContext(Dispatchers.Main) {
                        mutableState.update { it.copy(loading = false, entries = entries) }
                    }
                    return@launch
                }
                val base = fileSystem.getBrowserDirectory()
                    ?.takeIf { it.isDirectory && it.exists() && it.canRead() }
                    ?: error("Local directory is unavailable")
                var directory = base
                for (name in requestedPath) {
                    directory = directory.findFile(name)?.takeIf { it.isDirectory && it.canRead() }
                        ?: error("Local subdirectory is unavailable")
                }
                val files = directory.listFiles()?.toList() ?: error("Cannot list local directory")
                val entries = LocalBook.visibleFiles(files).map { file ->
                    Entry(
                        file = file,
                        name = file.name.orEmpty(),
                        directory = file.isDirectory,
                        image = LocalBook.isImage(file),
                        modified = file.lastModified(),
                        key = file.uri.toString(),
                    )
                }
                coroutineContext.ensureActive()
                withContext(Dispatchers.Main) {
                    mutableState.update {
                        it.copy(
                            loading = false,
                            directory = directory,
                            rootName = base.name.orEmpty(),
                            entries = entries,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { mutableState.update { it.copy(loading = false, error = true) } }
            }
        }
    }

    fun enter(entry: Entry) {
        if (!entry.directory || state.value.loading || entry !in state.value.entries) return
        path = path + entry.name
        refresh()
    }

    fun up() = goTo((path.size - 1).coerceAtLeast(0))

    fun goTo(depth: Int) {
        path = path.take(depth.coerceAtLeast(0))
        refresh()
    }

    suspend fun loadThumbnail(entry: Entry): File? {
        val file = entry.file
        return if (file != null) {
            withContext(Dispatchers.IO) { thumbnails.load(file) }
        } else {
            val book = remoteComics.resolve(entry.key) ?: return null
            thumbnails.load(book, entry.modified)
        }
    }

    fun open(entry: Entry? = null, details: Boolean = false) {
        val current = state.value
        if (current.opening || current.loading) return
        if (entry != null && entry !in current.entries) return
        val connection = connections[current.protocol]
        val file = when {
            entry == null || entry.image -> current.directory
            else -> entry.file
        }
        val url = if (connection != null) {
            if (entry == null || entry.image) {
                remoteComics.bookUrl(connection, current.path, directory = true)
            } else {
                entry.key
            }
        } else {
            file?.let(LocalBook::url) ?: return
        }
        // The full image list, independent of the search/sort UI, defines reader page indices.
        val imageIndex = if (entry?.image == true) {
            current.entries.filter { it.image }.indexOfFirst { it.key == entry.key }.takeIf { it >= 0 }
        } else {
            null
        }
        mutableState.update { it.copy(opening = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val remote = SManga.create().apply {
                    this.url = url
                    title = if (file != null) {
                        (if (file.isDirectory) file.name else file.nameWithoutExtension).orEmpty()
                    } else {
                        checkNotNull(remoteComics.resolve(url)).title
                    }
                }
                val manga = mangaRepository.insertNetworkManga(listOf(remote.toDomainManga(LocalSource.ID))).single()
                if (connection != null || !details) {
                    updateMangaFromRemote(localSource, manga, fetchDetails = connection == null, fetchChapters = true)
                        .getOrThrow()
                }
                if (details) {
                    eventChannel.send(Event.Details(manga.id))
                } else {
                    val chapter = getChapters.await(manga.id).single()
                    eventChannel.send(Event.Read(manga.id, chapter.id, imageIndex))
                }
                if (connection != null && entry?.hasThumbnail == true) {
                    viewModelScope.launch(Dispatchers.IO) {
                        updateMangaFromRemote(localSource, manga, fetchDetails = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                eventChannel.send(Event.OpenError)
            } finally {
                mutableState.update { it.copy(opening = false) }
            }
        }
    }

    data class Entry(
        val file: UniFile? = null,
        val name: String,
        val directory: Boolean,
        val image: Boolean,
        val modified: Long,
        val key: String,
    ) {
        val hasThumbnail: Boolean get() = file != null || (!directory && name.endsWith(".cstr", ignoreCase = true))
    }

    data class State(
        val loading: Boolean = true,
        val opening: Boolean = false,
        val error: Boolean = false,
        val directory: UniFile? = null,
        val rootName: String = "",
        val rootKey: String = "",
        val protocol: RemoteComicProtocol? = null,
        val connections: Set<RemoteComicProtocol> = emptySet(),
        val path: List<String> = emptyList(),
        val entries: List<Entry> = emptyList(),
    )

    sealed interface Event {
        data class Read(val mangaId: Long, val chapterId: Long, val pageIndex: Int?) : Event
        data class Details(val mangaId: Long) : Event
        data object OpenError : Event
    }
}
