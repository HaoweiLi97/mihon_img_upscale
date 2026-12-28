package eu.kanade.tachiyomi.data.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StorageExplorerRulesTest {

    @Test
    fun `chapter directories and archives are chapters`() {
        assertEquals(
            StorageEntryKind.CHAPTER,
            StorageExplorerRules.entryKind("www.mangakakalot.gg_Chapter 115_19c9d6", isDirectory = true),
        )
        assertEquals(
            StorageEntryKind.CHAPTER,
            StorageExplorerRules.entryKind("Chapter 12.cbz", isDirectory = false),
        )
        assertEquals(
            StorageEntryKind.CHAPTER,
            StorageExplorerRules.entryKind("Chapter 12.cstr", isDirectory = false),
        )
    }

    @Test
    fun `tmp directories are temp`() {
        assertEquals(
            StorageEntryKind.TEMP,
            StorageExplorerRules.entryKind("www.mangagoku.com_Chapter 115_7e77a4_tmp", isDirectory = true),
        )
    }

    @Test
    fun `metadata and unknown files are ignored`() {
        assertEquals(StorageEntryKind.IGNORED, StorageExplorerRules.entryKind("meta.info", isDirectory = false))
        assertEquals(StorageEntryKind.IGNORED, StorageExplorerRules.entryKind(".nomedia", isDirectory = false))
        assertEquals(StorageEntryKind.IGNORED, StorageExplorerRules.entryKind("notes.txt", isDirectory = false))
        assertEquals(StorageEntryKind.IGNORED, StorageExplorerRules.entryKind("", isDirectory = true))
    }

    @Test
    fun `library title resolution matches by source and folder name case-insensitively`() {
        val index = mapOf(1L to mapOf("warrior grandpa and supreme granddaughter" to 259L))
        assertEquals(259L, StorageExplorerRules.resolveLibraryMangaId(index, 1L, "Warrior Grandpa And Supreme Granddaughter"))
        assertNull(StorageExplorerRules.resolveLibraryMangaId(index, 2L, "Warrior Grandpa And Supreme Granddaughter"))
        assertNull(StorageExplorerRules.resolveLibraryMangaId(index, 1L, "Other title"))
        assertNull(StorageExplorerRules.resolveLibraryMangaId(index, null, "Warrior Grandpa And Supreme Granddaughter"))
    }

    @Test
    fun `entry not matching any generated chapter name is a leftover`() {
        val valid = setOf(
            "www.mangagoku.com_Chapter 115_abc123",
            "www.mangagoku.com_Chapter 115_abc123.cbz",
        )
        assertFalse(StorageExplorerRules.isLeftoverChapter("www.mangagoku.com_Chapter 115_abc123", valid))
        assertFalse(StorageExplorerRules.isLeftoverChapter("www.mangagoku.com_Chapter 115_abc123.cbz", valid))
        assertTrue(StorageExplorerRules.isLeftoverChapter("www.mangakakalot.gg_Chapter 115_19c9d6", valid))
    }
}
