package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

class CloudSyncChapterActionTest {
    @Test
    fun `cloud directory uses stable source and work identity`() {
        val owned = ownedCloudMangaDirectory("/books", 42, "/title/one")
        assertEquals(owned, ownedCloudMangaDirectory("/books/", 42, "/title/one"))
        assertNotEquals(owned, ownedCloudMangaDirectory("/books", 43, "/title/one"))
        assertNotEquals(owned, ownedCloudMangaDirectory("/books", 42, "/title/two"))
    }

    @Test
    fun `categorized cloud directory names the work and separates identical titles`() {
        val path = categorizedCloudMangaDirectory("/books/", "My shelf", "Comic", 42, "/comic")
        assertEquals("/books/My shelf", path.substringBeforeLast('/'))
        assertEquals("Comic", path.substringAfterLast('/').substringBefore(" ("))
        assertEquals(path, categorizedCloudMangaDirectory("/books", "My shelf", "Comic", 42, "/comic"))
        assertNotEquals(path, categorizedCloudMangaDirectory("/books", "My shelf", "Comic", 43, "/comic"))
        assertNotEquals(path, categorizedCloudMangaDirectory("/books", "My shelf", "Comic", 42, "/other"))
    }

    @Test
    fun `cover distinguishes active transfers from stored copies`() {
        assertEquals(CloudCoverStatus.Unsynced, cloudCoverStatus(synced = false, local = true, running = false))
        assertEquals(CloudCoverStatus.CloudOnly, cloudCoverStatus(synced = true, local = false, running = false))
        assertEquals(CloudCoverStatus.LocalCopy, cloudCoverStatus(synced = true, local = true, running = false))
        assertEquals(CloudCoverStatus.Syncing, cloudCoverStatus(synced = false, local = false, running = true))
    }

    @Test
    fun `cloud directory includes category when category layout is enabled`() {
        val path = cloudRemoteDirectoryPath(
            destination = "/Mihon/",
            categoryDirName = "Favorites",
            sourceDirName = "Test source",
            mangaDirName = "Test manga",
        )

        assertEquals("/Mihon/Favorites/Test manga", path)
    }

    @Test
    fun `cloud directory keeps legacy layout when category layout is disabled`() {
        val path = cloudRemoteDirectoryPath(
            destination = "/Mihon/",
            categoryDirName = null,
            sourceDirName = "Test source",
            mangaDirName = "Test manga",
        )

        assertEquals("/Mihon/Test source/Test manga", path)
    }

    @Test
    fun `already uploaded chapter is skipped`() {
        val action = cloudSyncChapterAction(
            isUploaded = true,
            hasLocalDownload = false,
            isLocalArchive = false,
        )

        assertEquals(CloudSyncChapterAction.Skip, action)
    }

    @Test
    fun `missing local chapter is downloaded`() {
        val action = cloudSyncChapterAction(
            isUploaded = false,
            hasLocalDownload = false,
            isLocalArchive = false,
        )

        assertEquals(CloudSyncChapterAction.Download, action)
    }

    @Test
    fun `existing local cbz is uploaded directly`() {
        val action = cloudSyncChapterAction(
            isUploaded = false,
            hasLocalDownload = true,
            isLocalArchive = true,
        )

        assertEquals(CloudSyncChapterAction.Upload, action)
    }

    @Test
    fun `existing non cbz chapter cannot be uploaded`() {
        val action = cloudSyncChapterAction(
            isUploaded = false,
            hasLocalDownload = true,
            isLocalArchive = false,
        )

        assertEquals(CloudSyncChapterAction.UnsupportedLocalDownload, action)
    }
}
