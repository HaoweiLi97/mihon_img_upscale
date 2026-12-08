package tachiyomi.source.local.io

import com.hippo.unifile.UniFile
import tachiyomi.core.common.storage.extension

object Archive {

    private val SUPPORTED_ARCHIVE_TYPES = listOf("zip", "cbz", "rar", "cbr", "7z", "cb7", "tar", "cbt")

    fun isSupported(file: UniFile): Boolean = file.extension?.lowercase() in SUPPORTED_ARCHIVE_TYPES

    internal fun isSupportedName(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in SUPPORTED_ARCHIVE_TYPES
}
