package eu.kanade.tachiyomi.ui.browse.source.local

import android.content.Context
import android.net.Uri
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
import eu.kanade.domain.manga.interactor.UpdateManga
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import mihon.domain.manga.model.toDomainManga
import mihon.domain.source.interactor.UpdateMangaFromRemote
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalThumbnailLoader
import tachiyomi.source.local.io.LocalBook
import tachiyomi.source.local.io.LocalBrowserFiles
import tachiyomi.source.local.io.LocalSourceFileSystem
import tachiyomi.source.local.io.RemoteComicBook
import tachiyomi.source.local.io.RemoteComicConnection
import tachiyomi.source.local.io.RemoteComicLibrary
import tachiyomi.source.local.io.RemoteComicProtocol
import java.io.File
import java.io.FileNotFoundException
import kotlin.time.Duration.Companion.seconds

@AssistedInject
class LocalBrowserViewModel(
    @Assisted private val savedState: SavedStateHandle,
    private val context: Context,
    private val fileSystem: LocalSourceFileSystem,
    val preferences: StoragePreferences,
    private val thumbnails: LocalThumbnailLoader,
    private val remoteComics: RemoteComicLibrary,
    private val localSource: LocalSource,
    private val mangaRepository: MangaRepository,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val getChapters: GetChaptersByMangaId,
    private val updateManga: UpdateManga,
    private val getCategories: GetCategories,
    private val libraryPreferences: LibraryPreferences,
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
    private val browserFiles = LocalBrowserFiles(context)
    private var loadJob: Job? = null
    private var localTrail = emptyList<LocalBrowserFiles.Entry>()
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

    fun refresh() = loadDirectory()

    private fun loadDirectory(favoritePath: List<String>? = null) {
        loadJob?.cancel()
        val connection = connections[protocol]
        val identity = connection?.let(::remoteRootKey) ?: localIdentity
        if (savedState.get<String>("local_browser_root") != identity) {
            path = emptyList()
            localTrail = emptyList()
        }
        if (favoritePath != null) path = favoritePath
        savedState["local_browser_root"] = identity
        savedState["local_browser_protocol"] = protocol?.id
        savedState["local_browser_path"] = ArrayList(path)
        val previous = state.value
        val sameDirectory = previous.rootKey == identity && previous.path == path
        mutableState.update {
            it.copy(
                loading = true,
                error = null,
                directory = if (sameDirectory) it.directory else null,
                entries = if (sameDirectory) it.entries else emptyList(),
                protocol = protocol,
                connections = connections.keys,
                rootName = protocol?.label ?: previous.rootName.takeIf { previous.rootKey == identity }.orEmpty(),
                rootKey = identity,
                path = path,
                folders = savedFolders(),
            )
        }
        val requestedPath = path
        val trail = localTrail
        loadJob = viewModelScope.launch {
            supervisorScope {
                val request = async(Dispatchers.IO) {
                    if (connection == null) listDevice(requestedPath, trail) else listRemote(connection, requestedPath)
                }
                try {
                    val listing = withTimeoutOrNull(20.seconds) { request.await() }
                    if (listing == null) {
                        mutableState.update { it.copy(loading = false, error = DirectoryError.Timeout) }
                    } else {
                        localTrail = listing.trail
                        mutableState.update {
                            it.copy(
                                loading = false,
                                directory = listing.directory,
                                rootName = listing.rootName,
                                entries = listing.entries,
                            )
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logcat(LogPriority.WARN, error) { "Unable to list ${connection?.protocol?.label ?: "device"} comic directory" }
                    mutableState.update { it.copy(loading = false, error = DirectoryError.Unavailable) }
                } finally {
                    request.cancel()
                }
            }
        }
    }

    private suspend fun listDevice(
        path: List<String>,
        previousTrail: List<LocalBrowserFiles.Entry>,
    ): DirectoryListing {
        val base = fileSystem.getBrowserDirectory() ?: error("Local directory is unavailable")
        val trail = resolveDeviceTrail(base.uri, path, previousTrail)
        val directory = trail.lastOrNull()?.let { checkNotNull(UniFile.fromUri(context, it.uri)) } ?: base
        val entries = browserFiles.list(directory.uri).map { file ->
            Entry(
                uri = file.uri,
                name = file.name,
                directory = file.directory,
                image = file.image,
                modified = file.modified,
                key = file.uri.toString(),
                size = file.size,
            )
        }
        return DirectoryListing(directory, base.name.orEmpty(), entries, trail)
    }

    private suspend fun resolveDeviceTrail(
        root: Uri,
        path: List<String>,
        previousTrail: List<LocalBrowserFiles.Entry>,
    ): List<LocalBrowserFiles.Entry> = buildList {
        val knownDepth = path.zip(previousTrail).takeWhile { (name, entry) -> name == entry.name }.size
        var parent = root
        for ((index, name) in path.withIndex()) {
            val child = if (index < knownDepth) {
                previousTrail[index]
            } else {
                browserFiles.list(parent).firstOrNull { it.directory && it.name == name }
                    ?: throw FileNotFoundException("Local subdirectory is unavailable")
            }
            add(child)
            parent = child.uri
        }
    }

    private suspend fun listRemote(connection: RemoteComicConnection, path: List<String>): DirectoryListing {
        val entries = remoteComics.list(connection, path).map { file ->
            Entry(
                name = file.name,
                directory = file.directory,
                image = file.image,
                modified = file.modified,
                key = remoteComics.bookUrl(connection, path + file.name, file.directory),
            )
        }
        return DirectoryListing(null, connection.protocol.label, entries)
    }

    private data class DirectoryListing(
        val directory: UniFile?,
        val rootName: String,
        val entries: List<Entry>,
        val trail: List<LocalBrowserFiles.Entry> = emptyList(),
    )

    fun enter(entry: Entry) {
        if (!entry.directory || state.value.loading || entry !in state.value.entries) return
        if (entry.uri != null) {
            localTrail = localTrail.take(path.size) +
                LocalBrowserFiles.Entry(entry.name, entry.uri, directory = true, image = false, entry.modified, entry.size)
        }
        path = path + entry.name
        refresh()
    }

    fun up() = goTo((path.size - 1).coerceAtLeast(0))

    fun goTo(depth: Int) {
        path = path.take(depth.coerceAtLeast(0))
        refresh()
    }

    private fun savedFolders(): List<FavoriteFolder> = preferences.localBrowserFolders.get()
        .mapNotNull { encoded ->
            runCatching {
                val item = JSONObject(encoded)
                val root = item.getString("root")
                val parts = item.getJSONArray("path")
                val path = List(parts.length(), parts::getString)
                if (path.isEmpty()) return@mapNotNull null
                val protocol = RemoteComicProtocol.entries.firstOrNull { root.startsWith("${it.id}:") }
                val currentRoot = if (protocol == null) {
                    localIdentity
                } else {
                    connections[protocol]?.let(::remoteRootKey)
                }
                FavoriteFolder(encoded, root, protocol, path, available = root == currentRoot)
            }.getOrNull()
        }
        .sortedWith { first, second ->
            val name = first.name.compareToCaseInsensitiveNaturalOrder(second.name)
            if (name != 0) name else compareValuesBy(first, second, { it.protocol?.id.orEmpty() }, { it.key })
        }

    private fun remoteRootKey(connection: RemoteComicConnection) = "${connection.protocol.id}:${connection.id}"

    fun openFavorite(folder: FavoriteFolder) {
        if (folder !in state.value.folders || !folder.available) return
        protocol = folder.protocol
        loadDirectory(favoritePath = folder.path)
    }

    fun toggleFolder(entry: Entry) {
        val current = state.value
        if (!entry.directory || entry !in current.entries) return
        val folder = current.folderFavorite(entry.name)
        if (folder != null) {
            removeFolderFavorite(folder)
        } else {
            val path = current.path + entry.name
            val encoded = JSONObject().put("root", current.rootKey).put("path", JSONArray(path)).toString()
            val preference = preferences.localBrowserFolders
            preference.set(preference.get() + encoded)
            mutableState.update { it.copy(folders = savedFolders()) }
        }
    }

    fun removeFolderFavorite(folder: FavoriteFolder) {
        val preference = preferences.localBrowserFolders
        preference.set(preference.get() - folder.key)
        mutableState.update { it.copy(folders = savedFolders()) }
    }

    suspend fun loadFavoriteThumbnail(folder: FavoriteFolder): File? {
        if (!folder.available) return null
        val protocol = folder.protocol
        if (protocol != null) {
            val connection = connections[protocol]?.takeIf { remoteRootKey(it) == folder.root } ?: return null
            val url = remoteComics.bookUrl(connection, folder.path, directory = true)
            val book = remoteComics.resolve(url) ?: return null
            return thumbnails.load(book)
        }

        if (folder.root != localIdentity) return null
        val trail = localTrail
        return withContext(Dispatchers.IO) {
            try {
                val root = fileSystem.getBrowserDirectory()?.uri ?: return@withContext null
                val directory = resolveDeviceTrail(root, folder.path, trail).lastOrNull()
                directory?.let { thumbnails.load(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Unable to load favorite folder thumbnail" }
                null
            }
        }
    }

    suspend fun loadThumbnail(entry: Entry): File? {
        val uri = entry.uri
        return if (uri != null) {
            thumbnails.load(LocalBrowserFiles.Entry(entry.name, uri, entry.directory, entry.image, entry.modified, entry.size))
        } else {
            val book = remoteComics.resolveThumbnail(entry.key) ?: return null
            thumbnails.load(book, entry.modified)
        }
    }

    fun addToLibrary(entry: Entry? = null) = openBook(entry, details = false, addToLibrary = true)

    fun open(entry: Entry? = null, details: Boolean = false) = openBook(entry, details, addToLibrary = false)

    private fun openBook(entry: Entry?, details: Boolean, addToLibrary: Boolean) {
        val current = state.value
        if (current.opening || current.loading) return
        if (entry != null && entry !in current.entries) return
        val connection = connections[current.protocol]
        val url = if (connection != null) {
            if (entry == null || entry.image) {
                remoteComics.bookUrl(connection, current.path, directory = true)
            } else {
                entry.key
            }
        } else {
            val uri = if (entry == null || entry.image) current.directory?.uri else entry.uri
            uri?.let { LocalBook.PREFIX + it.toString() } ?: return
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
                    title = if (connection == null) {
                        if (entry == null || entry.image) {
                            current.path.lastOrNull() ?: current.rootName
                        } else {
                            entry.name.substringBeforeLast('.')
                        }
                    } else {
                        checkNotNull(remoteComics.resolve(url)).title
                    }
                }
                val manga = mangaRepository.insertNetworkManga(listOf(remote.toDomainManga(LocalSource.ID))).single()
                if (connection != null || !details) {
                    updateMangaFromRemote(localSource, manga, fetchChapters = true)
                        .getOrThrow()
                }
                if (addToLibrary) {
                    if (manga.favorite) {
                        eventChannel.send(Event.AddedToLibrary)
                    } else {
                        val categories = getCategories.await()
                        val configured = libraryPreferences.defaultCategory.get()
                        val default = categories.find { it.id == configured.toLong() }
                        if (default != null || configured == 0 || categories.isEmpty()) {
                            saveToLibrary(manga.id, listOfNotNull(default?.id))
                        } else {
                            val selected = getCategories.await(manga.id).map { it.id }
                            mutableState.update {
                                it.copy(categoryPicker = CategoryPicker(manga.id, categories, selected))
                            }
                        }
                    }
                } else if (details) {
                    eventChannel.send(Event.Details(manga.id))
                } else {
                    val chapter = getChapters.await(manga.id).single()
                    eventChannel.send(Event.Read(manga.id, chapter.id, imageIndex))
                }
                if (entry?.hasThumbnail != false || entry.image) {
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

    fun dismissCategoryPicker() {
        mutableState.update { it.copy(categoryPicker = null) }
    }

    fun confirmCategories(mangaId: Long, categoryIds: List<Long>) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                saveToLibrary(mangaId, categoryIds)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                eventChannel.send(Event.OpenError)
            }
        }
    }

    private suspend fun saveToLibrary(mangaId: Long, categoryIds: List<Long>) {
        mangaRepository.setMangaCategories(mangaId, categoryIds)
        check(updateManga.awaitUpdateFavorite(mangaId, true))
        eventChannel.send(Event.AddedToLibrary)
    }

    data class CategoryPicker(val mangaId: Long, val categories: List<Category>, val selected: List<Long>)

    data class Entry(
        val uri: Uri? = null,
        val name: String,
        val directory: Boolean,
        val image: Boolean,
        val modified: Long,
        val key: String,
        val size: Long = 0,
    ) {
        val hasThumbnail: Boolean
            get() = uri != null || directory || image || RemoteComicBook.supportsThumbnail(name)
    }

    data class FavoriteFolder(
        val key: String,
        val root: String,
        val protocol: RemoteComicProtocol?,
        val path: List<String>,
        val available: Boolean,
    ) {
        val name: String get() = path.last()
    }

    enum class DirectoryError { Timeout, Unavailable }

    data class State(
        val loading: Boolean = true,
        val opening: Boolean = false,
        val error: DirectoryError? = null,
        val directory: UniFile? = null,
        val rootName: String = "",
        val rootKey: String = "",
        val protocol: RemoteComicProtocol? = null,
        val connections: Set<RemoteComicProtocol> = emptySet(),
        val path: List<String> = emptyList(),
        val entries: List<Entry> = emptyList(),
        val folders: List<FavoriteFolder> = emptyList(),
        val categoryPicker: CategoryPicker? = null,
    ) {
        fun folderFavorite(name: String): FavoriteFolder? {
            val entryPath = path + name
            return folders.firstOrNull { it.root == rootKey && it.path == entryPath }
        }
    }

    sealed interface Event {
        data class Read(val mangaId: Long, val chapterId: Long, val pageIndex: Int?) : Event
        data class Details(val mangaId: Long) : Event
        data object AddedToLibrary : Event
        data object OpenError : Event
    }
}
