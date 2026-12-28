package eu.kanade.tachiyomi.data.storage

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
}
