package eu.kanade.tachiyomi.ui.storage

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.storage.ExplorerEntry
import eu.kanade.tachiyomi.data.storage.StorageEntryKind
import eu.kanade.tachiyomi.data.storage.StorageExplorerSection
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.DeleteSweep
import mihon.icons.materialsymbols.rounded.KeyboardArrowDown
import mihon.icons.materialsymbols.rounded.KeyboardArrowRight
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

object StorageExplorerScreen : Screen() {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val viewModel = metroViewModel<StorageExplorerViewModel>()
        val state by viewModel.state.collectAsStateWithLifecycle()
        var pendingDelete by remember { mutableStateOf<DeleteTarget?>(null) }

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(MR.strings.storage_explorer),
                    navigateUp = navigator::pop,
                )
            },
        ) { contentPadding ->
            when {
                state.loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(contentPadding),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                }
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(contentPadding),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    item(key = "header_downloads") {
                        SectionHeader(
                            title = stringResource(MR.strings.storage_explorer_downloads),
                            total = state.downloadsTotal,
                            computing = !state.downloadsDone && state.downloads.isNotEmpty(),
                            tempCount = state.downloads.sumOf { it.tempCount },
                            onDeleteTemps = { pendingDelete = DeleteTarget.AllTemp(it) },
                        )
                    }
                    if (state.downloads.isEmpty()) {
                        item(key = "empty_downloads") { EmptyRow() }
                    } else {
                        items(state.downloads, key = { it.key }) { title ->
                            TitleRow(
                                title = title,
                                expanded = title.key in state.expanded,
                                onToggle = { viewModel.toggleExpand(title.key) },
                                onDelete = {
                                    pendingDelete = DeleteTarget.Title(title.key, title.name, title.section)
                                },
                                onDeleteEntry = { entry ->
                                    pendingDelete = DeleteTarget.Entry(title.key, entry, title.section)
                                },
                            )
                        }
                    }

                    item(key = "gap") { Spacer(Modifier.size(12.dp)) }

                    item(key = "header_originals") {
                        SectionHeader(
                            title = stringResource(MR.strings.storage_explorer_originals),
                            total = state.originalsTotal,
                            computing = !state.originalsDone && state.originals.isNotEmpty(),
                            tempCount = 0,
                            onDeleteTemps = {},
                        )
                    }
                    if (state.originals.isEmpty()) {
                        item(key = "empty_originals") { EmptyRow() }
                    } else {
                        items(state.originals, key = { it.key }) { title ->
                            TitleRow(
                                title = title,
                                expanded = title.key in state.expanded,
                                onToggle = { viewModel.toggleExpand(title.key) },
                                onDelete = {
                                    pendingDelete = DeleteTarget.Title(title.key, title.name, title.section)
                                },
                                onDeleteEntry = { entry ->
                                    pendingDelete = DeleteTarget.Entry(title.key, entry, title.section)
                                },
                            )
                        }
                    }
                }
            }
        }

        pendingDelete?.let { target ->
            ConfirmDeleteDialog(
                target = target,
                onDismissRequest = { pendingDelete = null },
                onConfirm = {
                    when (target) {
                        is DeleteTarget.Title -> viewModel.deleteTitle(target.key)
                        is DeleteTarget.Entry -> viewModel.deleteEntry(target.titleKey, target.entry.name)
                        is DeleteTarget.AllTemp -> viewModel.deleteAllTempFolders()
                    }
                    pendingDelete = null
                },
            )
        }
    }
}

private sealed interface DeleteTarget {
    data class Title(val key: String, val name: String, val section: StorageExplorerSection) : DeleteTarget
    data class Entry(val titleKey: String, val entry: ExplorerEntry, val section: StorageExplorerSection) : DeleteTarget
    data class AllTemp(val count: Int) : DeleteTarget
}

@Composable
private fun SectionHeader(
    title: String,
    total: Long?,
    computing: Boolean,
    tempCount: Int,
    onDeleteTemps: (Int) -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            when {
                total != null -> Text(
                    text = stringResource(
                        MR.strings.storage_explorer_total,
                        Formatter.formatShortFileSize(context, total),
                    ),
                    style = MaterialTheme.typography.labelLarge,
                )
                computing -> CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            }
        }
        if (tempCount > 0) {
            TextButton(
                onClick = { onDeleteTemps(tempCount) },
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.DeleteSweep,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(stringResource(MR.strings.storage_explorer_delete_all_temp, tempCount))
            }
        }
    }
    HorizontalDivider()
}

@Composable
private fun EmptyRow() {
    Text(
        text = stringResource(MR.strings.storage_explorer_empty),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

@Composable
private fun TitleRow(
    title: ExplorerTitleUi,
    expanded: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onDeleteEntry: (ExplorerEntry) -> Unit,
) {
    val context = LocalContext.current
    val sizeText = title.sizeBytes
        ?.let { Formatter.formatShortFileSize(context, it) }
        ?: stringResource(MR.strings.storage_explorer_calculating)
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (expanded) MaterialSymbols.Rounded.KeyboardArrowDown else MaterialSymbols.Rounded.KeyboardArrowRight,
                contentDescription = null,
            )
            Column(modifier = Modifier.weight(1f).padding(start = 4.dp)) {
                Text(
                    text = title.name,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${title.sourceName} · ${stringResource(MR.strings.storage_explorer_chapters, title.chapterCount)} · $sizeText",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TitleTags(title)
            }
            IconButton(onClick = onDelete) {
                Icon(
                    imageVector = MaterialSymbols.Rounded.Delete,
                    contentDescription = stringResource(MR.strings.action_delete),
                )
            }
        }
        if (expanded) {
            if (title.entriesLoading) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 40.dp, top = 4.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = stringResource(MR.strings.storage_explorer_loading),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            } else {
                val entries = title.entries.orEmpty()
                if (entries.isEmpty()) {
                    Text(
                        text = stringResource(MR.strings.storage_explorer_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 40.dp, bottom = 8.dp),
                    )
                }
                entries.forEach { entry ->
                    EntryRow(entry = entry, onDelete = { onDeleteEntry(entry) })
                }
            }
        }
        HorizontalDivider()
    }
}

@Composable
private fun TitleTags(title: ExplorerTitleUi) {
    val tags = buildList {
        if (title.inLibrary == false) add(stringResource(MR.strings.storage_explorer_not_in_library))
        title.leftoverCount?.takeIf { it > 0 }?.let {
            add(stringResource(MR.strings.storage_explorer_leftovers, it))
        }
        title.tempCount.takeIf { it > 0 }?.let {
            add(stringResource(MR.strings.storage_explorer_temp_count, it))
        }
    }
    if (tags.isEmpty()) return
    Row(
        modifier = Modifier.padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tags.forEach { tag -> TagChip(tag) }
    }
}

@Composable
private fun EntryRow(
    entry: ExplorerEntry,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 40.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(
                text = entry.name,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = Formatter.formatShortFileSize(context, entry.sizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (entry.kind == StorageEntryKind.TEMP) {
                    TagChip(
                        text = stringResource(MR.strings.storage_explorer_temp_tag),
                        container = MaterialTheme.colorScheme.tertiaryContainer,
                        content = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
                if (entry.isLeftover) {
                    TagChip(
                        text = stringResource(MR.strings.storage_explorer_leftover_tag),
                        container = MaterialTheme.colorScheme.errorContainer,
                        content = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
        IconButton(onClick = onDelete) {
            Icon(
                imageVector = MaterialSymbols.Rounded.Delete,
                contentDescription = stringResource(MR.strings.action_delete),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun TagChip(
    text: String,
    container: Color = MaterialTheme.colorScheme.secondaryContainer,
    content: Color = MaterialTheme.colorScheme.onSecondaryContainer,
) {
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.small) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ConfirmDeleteDialog(
    target: DeleteTarget,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = when (target) {
        is DeleteTarget.Title -> stringResource(MR.strings.storage_explorer_delete_title, target.name)
        is DeleteTarget.Entry -> stringResource(MR.strings.storage_explorer_delete_title, target.entry.name)
        is DeleteTarget.AllTemp -> stringResource(
            MR.strings.storage_explorer_delete_all_temp_confirm,
            target.count,
        )
    }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = title) },
        text = { Text(text = stringResource(MR.strings.storage_explorer_delete_desc)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(text = stringResource(MR.strings.action_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
    )
}
