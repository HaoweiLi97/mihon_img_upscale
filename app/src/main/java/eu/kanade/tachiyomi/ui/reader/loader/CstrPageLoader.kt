package eu.kanade.tachiyomi.ui.reader.loader

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.CstrArchive

internal class CstrPageLoader(private val openArchive: () -> CstrArchive) : PageLoader() {
    constructor(file: UniFile) : this({ CstrArchive(file) })

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val archive = openArchive()
        return List(archive.pageCount) { index ->
            ReaderPage(index, stream = {
                check(!isRecycled)
                archive.openPage(index)
            }).apply {
                loadPreview = { if (isRecycled) null else archive.readPreview(index) }
                status = Page.State.Ready
            }
        }
    }
}
