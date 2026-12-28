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
    fun `pie slices keep the top entries and group the remainder as other`() {
        val entries = (1..8).map { "Title $it" to it * 100L }
        val slices = StorageExplorerRules.buildPieSlices(entries, maxSlices = 6)
        assertEquals(7, slices.size)
        assertEquals((8 downTo 3).map { "Title $it" }, slices.dropLast(1).map { it.label })
        val other = slices.last()
        assertTrue(other.isOther)
        assertEquals(2, other.otherCount)
        assertEquals(300L, other.bytes)
    }

    @Test
    fun `pie slices skip zero sized entries and do not add other when everything fits`() {
        val slices = StorageExplorerRules.buildPieSlices(
            listOf("A" to 50L, "Empty" to 0L, "B" to 20L),
            maxSlices = 6,
        )
        assertEquals(listOf("A", "B"), slices.map { it.label })
        assertEquals(listOf(50L, 20L), slices.map { it.bytes })
        assertTrue(slices.none { it.isOther })
    }

    @Test
    fun `share percentages are relative to the given total`() {
        assertEquals("25.0%", StorageExplorerRules.formatSharePercent(50L, 200L))
        assertEquals("0.0%", StorageExplorerRules.formatSharePercent(0L, 200L))
        assertEquals("<0.1%", StorageExplorerRules.formatSharePercent(1L, 5_000_000L))
        assertNull(StorageExplorerRules.formatSharePercent(10L, 0L))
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
