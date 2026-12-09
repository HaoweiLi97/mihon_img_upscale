package tachiyomi.domain.download.service

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import java.security.MessageDigest

enum class ChapterArchiveFormat(val extension: String?) {
    NONE(null),
    CBZ("cbz"),
    CSTR("cstr"),
}

@Inject
@SingleIn(AppScope::class)
class DownloadPreferences(
    private val preferenceStore: PreferenceStore,
) {

    val downloadOnlyOverWifi: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_download_only_over_wifi_key",
        true,
    )

    private val legacySaveChaptersAsCbz = preferenceStore.getBoolean("save_chapter_as_cbz", true)

    fun chapterArchiveFormat(): Preference<ChapterArchiveFormat> = preferenceStore.getEnum(
        "chapter_archive_format",
        if (legacySaveChaptersAsCbz.get()) ChapterArchiveFormat.CBZ else ChapterArchiveFormat.NONE,
    )

    val showIdleTransferNotification: Preference<Boolean> =
        preferenceStore.getBoolean("show_idle_transfer_notification", true)

    fun organizeDownloadsByCategory() = preferenceStore.getBoolean("organize_downloads_by_category", false)

    fun addRandomNonceToCBZ() = preferenceStore.getBoolean("add_random_nonce_to_cbz", false)

    fun cloudSyncEnabled() = preferenceStore.getBoolean("cloud_sync_enabled", false)

    fun cloudSyncUrl() = preferenceStore.getString(CLOUD_SYNC_URL_PREF_KEY, "")

    fun cloudSyncUsername() = preferenceStore.getString(CLOUD_SYNC_USERNAME_PREF_KEY, "")

    fun cloudSyncPassword() = preferenceStore.getString(CLOUD_SYNC_PASSWORD_PREF_KEY, "")

    @Synchronized
    fun saveCloudSyncWebDavConnection(url: String, username: String, password: String) {
        val sameAccount = cloudSyncUrl().get().trim().trimEnd('/') == url.trim().trimEnd('/') &&
            cloudSyncUsername().get() == username
        if (!sameAccount) {
            cloudSyncEnabled().set(false)
            cloudSyncDestination(CloudSyncStorage.WebDav).delete()
            cloudSyncUrl().set(url)
            cloudSyncUsername().set(username)
        }
        cloudSyncPassword().set(password)
        cloudSyncEnabled().set(true)
    }

    fun cloudSyncStorage() = preferenceStore.getEnum("cloud_sync_storage", CloudSyncStorage.WebDav)

    fun cloudSyncOneDriveId() = preferenceStore.getString(Preference.appStateKey("cloud_sync_onedrive_id"), "")

    fun cloudSyncOneDriveAccountFingerprint() = preferenceStore.getString("cloud_sync_onedrive_account_fingerprint", "")

    fun cloudSyncDestination(storage: CloudSyncStorage = cloudSyncStorage().get()) = when (storage) {
        CloudSyncStorage.WebDav -> preferenceStore.getString("cloud_sync_destination", "")
        CloudSyncStorage.OneDrive -> preferenceStore.getString("cloud_sync_onedrive_destination", "")
    }

    fun cloudSyncPreferRemoteDownloads() = preferenceStore.getBoolean("cloud_sync_prefer_webdav_downloads", true)
    fun cloudSyncOverwriteUploads() = preferenceStore.getBoolean("cloud_sync_overwrite_uploads", false)

    fun cloudSyncDeleteAfterUpload() = preferenceStore.getBoolean("cloud_sync_delete_after_upload", false)

    fun cloudSyncCategories() = preferenceStore.getStringSet(CLOUD_SYNC_CATEGORIES_PREF_KEY, emptySet())

    fun remoteSyncCategories() = preferenceStore.getStringSet(REMOTE_SYNC_CATEGORIES_PREF_KEY, emptySet())

    fun remoteSyncScanFailures() = preferenceStore.getStringSet(
        Preference.appStateKey("remote_sync_scan_failures"),
        emptySet(),
    )

    fun remoteSyncMangaFolders() = preferenceStore.getStringSet(
        Preference.appStateKey("remote_sync_manga_folders"),
        emptySet(),
    )

    @Synchronized
    fun markRemoteSyncMangaFolder(mangaId: Long, targetId: String, folder: String) {
        val preference = remoteSyncMangaFolders()
        val key = "$targetId:$mangaId:$folder"
        val folders = preference.get()
        if (key !in folders) preference.set(folders + key)
    }

    @Synchronized
    fun clearRemoteSyncManga(mangaId: Long, targetId: String, chapterIds: Collection<Long>) {
        val chapters = cloudUploadedChapterIds()
        chapters.set(chapters.get() - chapterIds.map { "$targetId:$it" }.toSet())
        val prefix = "$targetId:$mangaId:"
        cloudChapterUploadPreference(mangaId, targetId).delete()
        val folders = remoteSyncMangaFolders()
        folders.set(folders.get().filterNot { it.startsWith(prefix) }.toSet())
        val metadata = cloudUploadedMetaInfoHashes()
        metadata.set(metadata.get().filterNot { it.startsWith(prefix) || it.startsWith("$mangaId:") }.toSet())
    }

    @Synchronized
    fun migrateRemoteSyncScope() {
        val categories = remoteSyncCategories()
        if (categories.isSet()) return
        val legacySources = preferenceStore.getStringSet("cloud_sync_sources", emptySet())
        val remoteSources = preferenceStore.getStringSet("remote_sync_sources", emptySet())
        when {
            remoteSources.isSet() -> categories.set(emptySet())
            organizeDownloadsByCategory().get() && cloudSyncCategories().isSet() ->
                categories.set(cloudSyncCategories().get())
            !organizeDownloadsByCategory().get() && legacySources.isSet() -> categories.set(emptySet())
        }
    }

    fun cloudSyncAutomaticPaused() = preferenceStore.getBoolean("cloud_sync_automatic_paused", false)

    fun cloudSyncPausedCategories() = preferenceStore.getStringSet(CLOUD_SYNC_PAUSED_CATEGORIES_PREF_KEY, emptySet())

    fun parallelCloudUploadLimit() = preferenceStore.getInt("cloud_sync_parallel_upload_limit", 5)

    fun cloudUploadedChapterIds() = preferenceStore.getStringSet(CLOUD_UPLOADED_CHAPTER_IDS_PREF_KEY, emptySet())
    fun cloudUploadedMetaInfoHashes() = preferenceStore.getStringSet(
        CLOUD_UPLOADED_META_INFO_HASHES_PREF_KEY,
        emptySet(),
    )

    fun cloudSyncTargetId(
        storage: CloudSyncStorage = cloudSyncStorage().get(),
        account: String = when (storage) {
            CloudSyncStorage.WebDav -> cloudSyncUsername().get()
            CloudSyncStorage.OneDrive -> cloudSyncOneDriveId().get()
        },
        destination: String = cloudSyncDestination(storage).get(),
        url: String = cloudSyncUrl().get(),
    ): String? {
        if (account.isBlank() || destination.isBlank()) return null
        val path = destination.replace('\\', '/').split('/').filter { it.isNotBlank() }.joinToString("/")
        val endpoint = when (storage) {
            CloudSyncStorage.WebDav -> url.trim().trimEnd('/').takeIf { it.isNotBlank() } ?: return null
            CloudSyncStorage.OneDrive -> "\u0000onedrive"
        }
        return MessageDigest.getInstance("SHA-256")
            .digest("$endpoint\u0000$account\u0000$path".toByteArray())
            .toHexString()
    }

    fun isChapterUploadedToCloud(chapterId: Long, targetId: String?): Boolean {
        return targetId != null && "$targetId:$chapterId" in cloudUploadedChapterIds().get()
    }

    @Synchronized
    fun markChaptersUploadedToCloud(chapterIds: Collection<Long>, targetId: String) {
        if (chapterIds.isEmpty()) return
        cloudUploadedChapterIds().set(cloudUploadedChapterIds().get() + chapterIds.map { "$targetId:$it" })
    }

    private fun cloudChapterUploadPreference(mangaId: Long, targetId: String) = preferenceStore.getStringSet(
        Preference.appStateKey("cloud_chapter_uploads_${targetId}_$mangaId"),
        emptySet(),
    )

    fun cloudChapterUploads(mangaId: Long, targetId: String): Map<Long, CloudChapterUpload> {
        return cloudChapterUploadPreference(mangaId, targetId).get().asSequence()
            .mapNotNull { entry ->
                val parts = entry.split(':', limit = 3)
                if (parts.size != 3) return@mapNotNull null
                val chapterId = parts[0].toLongOrNull() ?: return@mapNotNull null
                val digest = parts[1].substringAfter(',', "").takeIf { it.length == 64 }
                val size = parts[1].substringBefore(',').toLongOrNull()?.takeIf { it > 0 }
                val path = parts[2]
                chapterId to CloudChapterUpload(path.substringBeforeLast('/'), path.substringAfterLast('/'), size, digest)
            }
            .toMap()
    }

    @Synchronized
    fun recordCloudChapterUpload(mangaId: Long, chapterId: Long, targetId: String, upload: CloudChapterUpload) {
        val prefix = "$chapterId:"
        val preference = cloudChapterUploadPreference(mangaId, targetId)
        val version = upload.sha256?.let { ",$it" }.orEmpty()
        val entry = "$prefix${upload.size ?: 0}$version:${upload.directory.trimEnd('/')}/${upload.fileName}"
        val uploads = preference.get()
        if (entry !in uploads) preference.set(uploads.filterNot { it.startsWith(prefix) }.toSet() + entry)
    }

    @Synchronized
    fun forgetMissingCloudChapter(
        mangaId: Long,
        chapterId: Long,
        targetId: String,
        previousUpload: CloudChapterUpload?,
    ) {
        if (cloudChapterUploads(mangaId, targetId)[chapterId] != previousUpload) return
        val uploads = cloudChapterUploadPreference(mangaId, targetId)
        val prefix = "$chapterId:"
        uploads.set(uploads.get().filterNot { it.startsWith(prefix) }.toSet())
        val uploaded = cloudUploadedChapterIds()
        uploaded.set(uploaded.get() - "$targetId:$chapterId")
    }

    fun uploadedMetaInfoHash(mangaId: Long, targetId: String): String? {
        val prefix = "$targetId:$mangaId:"
        return cloudUploadedMetaInfoHashes().get()
            .firstOrNull { it.startsWith(prefix) }
            ?.removePrefix(prefix)
            ?.takeIf { it.isNotBlank() }
    }

    @Synchronized
    fun markMetaInfoUploadedToCloud(mangaId: Long, contentHash: String, targetId: String) {
        val prefix = "$targetId:$mangaId:"
        val updated = cloudUploadedMetaInfoHashes().get()
            .filterNot { it.startsWith(prefix) }
            .toSet() + "$prefix$contentHash"
        cloudUploadedMetaInfoHashes().set(updated)
    }

    val splitTallImages: Preference<Boolean> = preferenceStore.getBoolean("split_tall_images", true)

    val autoDownloadWhileReading: Preference<Int> = preferenceStore.getInt("auto_download_while_reading", 0)

    val removeAfterReadSlots: Preference<Int> = preferenceStore.getInt("remove_after_read_slots", -1)

    val removeAfterMarkedAsRead: Preference<Boolean> = preferenceStore.getBoolean(
        "pref_remove_after_marked_as_read_key",
        false,
    )

    val removeBookmarkedChapters: Preference<Boolean> = preferenceStore.getBoolean("pref_remove_bookmarked", false)

    val removeExcludeCategories: Preference<Set<String>> = preferenceStore.getStringSet(
        REMOVE_EXCLUDE_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    val downloadNewChapters: Preference<Boolean> = preferenceStore.getBoolean("download_new", false)

    val downloadNewChapterCategories: Preference<Set<String>> = preferenceStore.getStringSet(
        DOWNLOAD_NEW_CATEGORIES_PREF_KEY,
        emptySet(),
    )

    val downloadNewChapterCategoriesExclude: Preference<Set<String>> = preferenceStore.getStringSet(
        DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY,
        emptySet(),
    )

    val downloadNewUnreadChaptersOnly: Preference<Boolean> = preferenceStore.getBoolean(
        "download_new_unread_chapters_only",
        false,
    )

    val lowPowerMode: Preference<Boolean> = preferenceStore.getBoolean("download_low_power_mode", true)

    val parallelSourceLimit: Preference<Int> = preferenceStore.getInt("download_parallel_source_limit", 5)

    val parallelPageLimit: Preference<Int> = preferenceStore.getInt("download_parallel_page_limit", 5)

    companion object {
        const val LOW_POWER_CLOUD_UPLOAD_LIMIT = 2
        private const val REMOVE_EXCLUDE_CATEGORIES_PREF_KEY = "remove_exclude_categories"
        const val CLOUD_SYNC_URL_PREF_KEY = "cloud_sync_url"
        private const val CLOUD_SYNC_USERNAME_PREF_KEY = "cloud_sync_username"
        const val CLOUD_SYNC_PASSWORD_PREF_KEY = "cloud_sync_password"
        val cloudStorageLoginPreferenceKeys = setOf(CLOUD_SYNC_USERNAME_PREF_KEY, CLOUD_SYNC_PASSWORD_PREF_KEY)
        private const val DOWNLOAD_NEW_CATEGORIES_PREF_KEY = "download_new_categories"
        private const val DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY = "download_new_categories_exclude"
        private const val CLOUD_UPLOADED_CHAPTER_IDS_PREF_KEY = "cloud_uploaded_chapter_ids"
        private const val CLOUD_UPLOADED_META_INFO_HASHES_PREF_KEY = "cloud_uploaded_meta_info_hashes"
        private const val CLOUD_SYNC_CATEGORIES_PREF_KEY = "cloud_sync_categories"
        private const val CLOUD_SYNC_PAUSED_CATEGORIES_PREF_KEY = "cloud_sync_paused_categories"
        private const val REMOTE_SYNC_CATEGORIES_PREF_KEY = "remote_sync_categories"
        val cloudSyncRecordPreferenceKeys = setOf(
            CLOUD_UPLOADED_CHAPTER_IDS_PREF_KEY,
            CLOUD_UPLOADED_META_INFO_HASHES_PREF_KEY,
        )
        val cloudSyncCategoryPreferenceKeys = setOf(
            CLOUD_SYNC_CATEGORIES_PREF_KEY,
            CLOUD_SYNC_PAUSED_CATEGORIES_PREF_KEY,
            REMOTE_SYNC_CATEGORIES_PREF_KEY,
        )
        val categoryPreferenceKeys = cloudSyncCategoryPreferenceKeys + setOf(
            REMOVE_EXCLUDE_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_CATEGORIES_PREF_KEY,
            DOWNLOAD_NEW_CATEGORIES_EXCLUDE_PREF_KEY,
        )
    }
}

data class CloudChapterUpload(val directory: String, val fileName: String, val size: Long?, val sha256: String? = null)
