package eu.kanade.tachiyomi.ui.browse.source.local

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import coil3.compose.AsyncImage
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.category.components.ChangeCategoryDialog
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.TabContent
import eu.kanade.tachiyomi.ui.category.CategoryScreen
import eu.kanade.tachiyomi.ui.manga.MangaScreen
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.ArrowUpward
import mihon.icons.materialsymbols.rounded.Favorite
import mihon.icons.materialsymbols.rounded.Folder
import mihon.icons.materialsymbols.rounded.Image
import mihon.icons.materialsymbols.rounded.LocalLibrary
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.rounded.Settings
import tachiyomi.core.common.preference.mapAsCheckboxState
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.io.File

@Composable
fun filesTab(active: Boolean): TabContent {
    val navigator = LocalNavigator.currentOrThrow
    return TabContent(
        titleRes = MR.strings.local_browser_files,
        actions = listOf(
            AppBar.Action(
                title = stringResource(MR.strings.local_browser_settings),
                icon = MaterialSymbols.Rounded.Settings,
                onClick = { navigator.push(LocalBrowserSettingsScreen()) },
            ),
        ),
        content = { padding, snackbar -> LocalBrowserContent(padding, snackbar, active) },
    )
}

@Composable
private fun LocalBrowserContent(padding: PaddingValues, snackbar: SnackbarHostState, active: Boolean) {
    val viewModel = metroViewModel<LocalBrowserViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val thumbnails by viewModel.preferences.localBrowserThumbnails.collectAsState()
    val columns by viewModel.preferences.localBrowserColumns.collectAsState()
    val sort by viewModel.preferences.localBrowserSort.collectAsState()
    val navigator = LocalNavigator.currentOrThrow
    val context = LocalContext.current
    var query by rememberSaveable(state.rootKey, state.path) { mutableStateOf("") }
    var showingFavorites by rememberSaveable { mutableStateOf(false) }
    val scrollStates = rememberSaveableStateHolder()
    val entries = remember(state.entries, query, sort) {
        val matching = state.entries.filter { it.name.contains(query, ignoreCase = true) }
        if (sort == 1) matching.sortedWith(compareBy({ !it.directory }, { -it.modified })) else matching
    }
    val images = state.entries.count { it.image }
    val openError = stringResource(MR.strings.local_browser_open_error)
    val directoryError = state.error?.let { error ->
        stringResource(
            when {
                error == LocalBrowserViewModel.DirectoryError.Timeout -> MR.strings.local_browser_directory_timeout
                state.protocol == null -> MR.strings.local_browser_directory_error
                else -> MR.strings.local_browser_remote_directory_error
            },
        )
    }

    val inLibrary = stringResource(MR.strings.in_library)

    LaunchedEffect(viewModel, active) {
        if (!active) return@LaunchedEffect
        viewModel.events.collect { event ->
            when (event) {
                is LocalBrowserViewModel.Event.Read -> context.startActivity(
                    ReaderActivity.newIntent(context, event.mangaId, event.chapterId, event.pageIndex),
                )
                is LocalBrowserViewModel.Event.Details -> navigator.push(MangaScreen(event.mangaId, true))
                LocalBrowserViewModel.Event.OpenError -> snackbar.showSnackbar(openError)
                LocalBrowserViewModel.Event.AddedToLibrary -> snackbar.showSnackbar(inLibrary)
            }
        }
    }

    if (active) {
        state.categoryPicker?.let { picker ->
            ChangeCategoryDialog(
                initialSelection = picker.categories.mapAsCheckboxState { it.id in picker.selected },
                onDismissRequest = viewModel::dismissCategoryPicker,
                onEditCategories = { navigator.push(CategoryScreen()) },
                onConfirm = { ids, _ -> viewModel.confirmCategories(picker.mangaId, ids) },
            )
        }
    }

    BackHandler(enabled = active && (showingFavorites || state.path.isNotEmpty())) {
        if (showingFavorites) showingFavorites = false else viewModel.up()
    }

    Column(Modifier.fillMaxSize().padding(padding)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = showingFavorites,
                onClick = { showingFavorites = true },
                label = { Text(stringResource(MR.strings.local_browser_favorite_folders)) },
            )
            FilterChip(
                selected = !showingFavorites && state.protocol == null,
                onClick = {
                    showingFavorites = false
                    viewModel.selectRoot(null)
                },
                label = { Text(stringResource(MR.strings.local_browser_device)) },
            )
            state.connections.forEach { protocol ->
                FilterChip(
                    selected = !showingFavorites && state.protocol == protocol,
                    onClick = {
                        showingFavorites = false
                        viewModel.selectRoot(protocol)
                    },
                    label = { Text(protocol.label) },
                )
            }
        }
        if (showingFavorites) {
            FavoriteFolders(
                folders = state.folders,
                columns = columns,
                showThumbnails = active && thumbnails,
                loadThumbnail = viewModel::loadFavoriteThumbnail,
                onOpen = {
                    viewModel.openFavorite(it)
                    showingFavorites = false
                },
                onRemove = viewModel::removeFolderFavorite,
            )
            return@Column
        }
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(
                selected = state.path.isEmpty(),
                onClick = { viewModel.goTo(0) },
                label = { Text(state.rootName.ifBlank { stringResource(MR.strings.local_browser_root) }) },
            )
            state.path.forEachIndexed { index, name ->
                Text("/")
                FilterChip(
                    selected = index == state.path.lastIndex,
                    onClick = { viewModel.goTo(index + 1) },
                    label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(stringResource(MR.strings.local_browser_search)) },
                singleLine = true,
                modifier = Modifier.weight(1f).padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
            )
            IconButton(onClick = viewModel::refresh) {
                Icon(MaterialSymbols.Rounded.Refresh, stringResource(MR.strings.local_browser_refresh))
            }
        }
        if (images > 0 && !state.loading && directoryError == null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(MR.strings.local_browser_image_count, images))
                TextButton(onClick = { viewModel.open() }, enabled = !state.opening) {
                    Text(stringResource(MR.strings.local_browser_read_images))
                }
                IconButton(onClick = { viewModel.addToLibrary() }, enabled = !state.opening) {
                    Icon(MaterialSymbols.Rounded.Favorite, stringResource(MR.strings.add_to_library))
                }
            }
        }
        if (state.opening || state.loading && state.entries.isNotEmpty()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        if (directoryError != null && state.entries.isNotEmpty()) {
            Text(directoryError, modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        HorizontalDivider()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val gridColumns = fileGridColumns(columns, maxWidth)
            when {
                state.loading && state.entries.isEmpty() -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                directoryError != null && state.entries.isEmpty() -> Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(directoryError)
                    Button(onClick = { navigator.push(LocalBrowserSettingsScreen()) }) {
                        Text(stringResource(MR.strings.local_browser_settings))
                    }
                    if (state.path.isNotEmpty()) {
                        TextButton(onClick = viewModel::up) {
                            Text(stringResource(MR.strings.local_browser_parent))
                        }
                    }
                    TextButton(onClick = viewModel::refresh) { Text(stringResource(MR.strings.action_retry)) }
                }
                else -> {
                    scrollStates.SaveableStateProvider(state.rootKey + "/" + state.path.joinToString("/")) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridColumns),
                            state = rememberLazyGridState(),
                            contentPadding = PaddingValues(12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            if (state.path.isNotEmpty()) {
                                item(key = "parent") {
                                    LocalTile(
                                        name = stringResource(MR.strings.local_browser_parent),
                                        kind = stringResource(MR.strings.local_browser_parent_hint),
                                        icon = {
                                            Icon(MaterialSymbols.Rounded.ArrowUpward, null, Modifier.size(48.dp))
                                        },
                                        onClick = viewModel::up,
                                    )
                                }
                            }
                            items(entries, key = { it.key }) { entry ->
                                var showMenu by remember { mutableStateOf(false) }
                                val kind = when {
                                    entry.directory -> stringResource(MR.strings.local_browser_folder)
                                    entry.image -> stringResource(MR.strings.local_browser_image)
                                    else -> entry.name.substringAfterLast('.').uppercase()
                                }
                                LocalTile(
                                    name = entry.name,
                                    kind = kind,
                                    icon = {
                                        Icon(
                                            when {
                                                entry.directory -> MaterialSymbols.Rounded.Folder
                                                entry.image -> MaterialSymbols.Rounded.Image
                                                else -> MaterialSymbols.Rounded.LocalLibrary
                                            },
                                            null,
                                            Modifier.size(48.dp),
                                        )
                                    },
                                    thumbnail = {
                                        if (active && thumbnails && entry.hasThumbnail) {
                                            LocalThumbnail(entry.key, entry.modified) { viewModel.loadThumbnail(entry) }
                                        }
                                    },
                                    onClick = {
                                        if (entry.directory) viewModel.enter(entry) else viewModel.open(entry)
                                    },
                                    onLongClick = { showMenu = true },
                                    menu = {
                                        DropdownMenu(showMenu, onDismissRequest = { showMenu = false }) {
                                            if (entry.directory) {
                                                val saved = state.folderFavorite(entry.name) != null
                                                DropdownMenuItem(
                                                    text = {
                                                        val label = if (saved) {
                                                            MR.strings.local_browser_unfavorite_folder
                                                        } else {
                                                            MR.strings.local_browser_favorite_folder
                                                        }
                                                        Text(stringResource(label))
                                                    },
                                                    onClick = {
                                                        showMenu = false
                                                        viewModel.toggleFolder(entry)
                                                    },
                                                )
                                            } else {
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(MR.strings.add_to_library)) },
                                                    onClick = {
                                                        showMenu = false
                                                        viewModel.addToLibrary(entry)
                                                    },
                                                )
                                                DropdownMenuItem(
                                                    text = { Text(stringResource(MR.strings.local_browser_details)) },
                                                    onClick = {
                                                        showMenu = false
                                                        viewModel.open(entry, details = true)
                                                    },
                                                )
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                    if (entries.isEmpty()) {
                        Text(
                            text = stringResource(
                                if (query.isBlank()) {
                                    MR.strings.local_browser_empty
                                } else {
                                    MR.strings.local_browser_no_results
                                },
                            ),
                            modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoriteFolders(
    folders: List<LocalBrowserViewModel.FavoriteFolder>,
    columns: Int,
    showThumbnails: Boolean,
    loadThumbnail: suspend (LocalBrowserViewModel.FavoriteFolder) -> File?,
    onOpen: (LocalBrowserViewModel.FavoriteFolder) -> Unit,
    onRemove: (LocalBrowserViewModel.FavoriteFolder) -> Unit,
) {
    if (folders.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(MR.strings.local_browser_favorites_empty), modifier = Modifier.padding(24.dp))
        }
        return
    }
    val duplicateNames = remember(folders) {
        folders.groupingBy { it.name.lowercase() }.eachCount().filterValues { it > 1 }.keys
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(fileGridColumns(columns, maxWidth)),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(folders, key = { it.key }) { folder ->
                var showMenu by remember { mutableStateOf(false) }
                val showSource = folder.name.lowercase() in duplicateNames || !folder.available
                val source = folder.protocol?.label ?: stringResource(MR.strings.local_browser_device)
                val details = if (showSource) {
                    val location = (listOf(source) + folder.path.dropLast(1)).joinToString(" / ")
                    if (folder.available) location else stringResource(MR.strings.local_browser_favorite_unavailable, location)
                } else {
                    null
                }
                LocalTile(
                    name = folder.name,
                    kind = details,
                    wrapKind = true,
                    icon = { Icon(MaterialSymbols.Rounded.Folder, null, Modifier.size(48.dp)) },
                    thumbnail = {
                        if (showThumbnails && folder.available) {
                            LocalThumbnail(folder.key) { loadThumbnail(folder) }
                        }
                    },
                    onClick = {
                        if (folder.available) onOpen(folder) else showMenu = true
                    },
                    onLongClick = { showMenu = true },
                    menu = {
                        DropdownMenu(showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(MR.strings.local_browser_unfavorite_folder)) },
                                onClick = {
                                    showMenu = false
                                    onRemove(folder)
                                },
                            )
                        }
                    },
                )
            }
        }
    }
}

private fun fileGridColumns(columns: Int, width: Dp): Int =
    if (columns == 0) maxOf(3, (width / 180.dp).toInt()) else columns.coerceIn(2, 6)

@Composable
private fun LocalThumbnail(key: String, modified: Long = 0, load: suspend () -> File?) {
    val thumbnail by produceState<File?>(null, key, modified) {
        value = load()
    }
    thumbnail?.let {
        AsyncImage(
            model = it,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun LocalTile(
    name: String,
    kind: String?,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    thumbnail: @Composable () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    menu: @Composable () -> Unit = {},
    wrapKind: Boolean = false,
) {
    Column(
        modifier = Modifier.clip(MaterialTheme.shapes.medium).combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
        ),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        menu()
        Card {
            Box(
                modifier = Modifier.fillMaxWidth().aspectRatio(0.75f)
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                icon()
                thumbnail()
            }
        }
        Text(
            text = name,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (kind != null) {
            Text(
                text = kind,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (wrapKind) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}
