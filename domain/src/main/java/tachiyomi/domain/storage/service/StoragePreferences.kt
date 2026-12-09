package tachiyomi.domain.storage.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.storage.FolderProvider

@Inject
@SingleIn(AppScope::class)
class StoragePreferences(
    folderProvider: FolderProvider,
    private val preferenceStore: PreferenceStore,
) {

    val baseStorageDirectory: Preference<String> = preferenceStore.getString(
        Preference.appStateKey("storage_dir"),
        folderProvider.path(),
    )

    // Empty uses local/ under the configured storage directory without moving downloads or backups.
    val localComicDirectory: Preference<String> = preferenceStore.getString(
        Preference.appStateKey("local_comic_directory"),
        "",
    )

    val localBrowserThumbnails = preferenceStore.getBoolean("local_browser_thumbnails", true)
    val localComicWebDav = preferenceStore.getString(Preference.appStateKey("local_comic_webdav"), "")
    val localComicSmb = preferenceStore.getString(Preference.appStateKey("local_comic_smb"), "")
    val localBrowserColumns = preferenceStore.getInt("local_browser_columns", 0)
    val localBrowserFolders = preferenceStore.getStringSet(Preference.appStateKey("local_browser_folders"), emptySet())
    val localBrowserSort = preferenceStore.getInt("local_browser_sort", 0)
}
