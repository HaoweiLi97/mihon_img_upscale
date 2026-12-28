package eu.kanade.tachiyomi.data.storage

import java.util.Locale

enum class StorageEntryKind {
    CHAPTER,
    TEMP,
    IGNORED,
}

/**
 * Pure classification rules for the on-disk storage explorer.
 */
object StorageExplorerRules {
    const val TMP_SUFFIX = "_tmp"

    private val IGNORED_FILES = setOf("meta.info")

    /**
     * Classifies an entry inside a title directory (downloads or upscale originals).
     */
    fun entryKind(name: String, isDirectory: Boolean): StorageEntryKind {
        if (name.isBlank() || name in IGNORED_FILES || name.startsWith(".")) {
            return StorageEntryKind.IGNORED
        }
        if (isDirectory) {
            return if (name.endsWith(TMP_SUFFIX)) StorageEntryKind.TEMP else StorageEntryKind.CHAPTER
        }
        val isArchive = name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".cstr", ignoreCase = true)
        return if (isArchive) StorageEntryKind.CHAPTER else StorageEntryKind.IGNORED
    }

    /**
     * Resolves a title folder to a library manga id using the generated folder names.
     */
    fun resolveLibraryMangaId(
        mangaIdsByTitleDir: Map<Long, Map<String, Long>>,
        sourceId: Long?,
        titleDirName: String,
    ): Long? = sourceId?.let { mangaIdsByTitleDir[it]?.get(titleDirName.lowercase()) }

    /**
     * A chapter entry is a leftover when it does not match any chapter's generated folder names.
     */
    fun isLeftoverChapter(entryName: String, validChapterDirNames: Set<String>): Boolean =
        entryName !in validChapterDirNames

    /**
     * Splits sized entries into at most [maxSlices] title slices plus an "Other" slice holding the
     * remainder. Zero-sized entries are dropped; slices are ordered largest first.
     */
    fun buildPieSlices(entries: List<Pair<String, Long>>, maxSlices: Int = 6): List<StoragePieSlice> {
        val sorted = entries.filter { it.second > 0 }.sortedByDescending { it.second }
        if (sorted.size <= maxSlices) {
            return sorted.map { StoragePieSlice(label = it.first, bytes = it.second) }
        }
        val top = sorted.take(maxSlices)
        val rest = sorted.drop(maxSlices)
        return top.map { StoragePieSlice(label = it.first, bytes = it.second) } +
            StoragePieSlice(label = "", bytes = rest.sumOf { it.second }, isOther = true, otherCount = rest.size)
    }

    /**
     * Share of [part] in [total] as a percentage, or null when there is nothing to divide by.
     */
    fun sharePercent(part: Long, total: Long): Double? = if (total <= 0L) null else part * 100.0 / total

    /**
     * Formats a share for display, e.g. "12.4%", "0.0%" or "<0.1%" for tiny slices.
     */
    fun formatSharePercent(part: Long, total: Long): String? {
        val percent = sharePercent(part, total) ?: return null
        return when {
            part <= 0L -> "0.0%"
            percent >= 0.1 -> String.format(Locale.US, "%.1f%%", percent)
            else -> "<0.1%"
        }
    }
}

data class StoragePieSlice(
    val label: String,
    val bytes: Long,
    val isOther: Boolean = false,
    val otherCount: Int = 0,
)
