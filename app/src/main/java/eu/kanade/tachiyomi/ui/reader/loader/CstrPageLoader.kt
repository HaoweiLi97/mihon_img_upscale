package eu.kanade.tachiyomi.ui.reader.loader

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.archive.CstrArchive

internal class CstrPageLoader(private val file: UniFile) : PageLoader() {
    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> {
        val archive = CstrArchive(file)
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
