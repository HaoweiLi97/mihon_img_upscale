package eu.kanade.tachiyomi.data.download.model

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import kotlin.time.Duration.Companion.milliseconds

data class Download(
    val source: HttpSource,
    val manga: Manga,
    val chapter: Chapter,
    val automaticSyncTarget: String? = null,
    val explicitCloudSync: Boolean = false,
    val explicitSyncTarget: String? = null,
) {
    val isCloudSync get() = automaticSyncTarget != null || explicitCloudSync
    val cloudSyncTarget get() = automaticSyncTarget ?: explicitSyncTarget
    val queueKey: String get() = cloudSyncTarget?.let { "${chapter.id}:$it" } ?: chapter.id.toString()

    @Transient
    private val _pagesFlow = MutableStateFlow<List<Page>?>(null)

    @Transient
    val pagesFlow = _pagesFlow.asStateFlow()
    var pages: List<Page>?
        get() = _pagesFlow.value
        set(pages) {
            _pagesFlow.value = pages
        }

    val totalProgress: Int
        get() = pages?.sumOf(Page::progress) ?: 0

    val downloadedImages: Int
        get() = pages?.count { it.status == Page.State.Ready } ?: 0

    @Transient
    private val _uploadProgressFlow = MutableStateFlow(0)

    @Transient
    val uploadProgressFlow = _uploadProgressFlow.asStateFlow()
    var uploadProgress: Int
        get() = _uploadProgressFlow.value
        set(progress) {
            _uploadProgressFlow.value = progress.coerceIn(0, 100)
        }

    @Transient
    private val _statusFlow = MutableStateFlow(State.NOT_DOWNLOADED)

    @Transient
    val statusFlow = _statusFlow.asStateFlow()
    var status: State
        get() = _statusFlow.value
        set(status) {
            _statusFlow.value = status
        }

    @Transient
    val progressFlow = combine(
        statusFlow,
        uploadProgressFlow,
        _pagesFlow
            .flatMapLatest { pages ->
                if (pages == null) flowOf(0) else combine(pages.map(Page::progressFlow)) { it.average().toInt() }
            },
    ) { status, upload, pages -> if (status == State.UPLOADING) upload else pages }
        .distinctUntilChanged()
        .debounce(50.milliseconds)

    val progress: Int
        get() {
            if (status == State.UPLOADING) return uploadProgress
            val pages = pages ?: return 0
            return pages.map(Page::progress).average().toInt()
        }

    enum class State(val value: Int) {
        NOT_DOWNLOADED(0),
        QUEUE(1),
        DOWNLOADING(2),
        UPLOADING(3),
        DOWNLOADED(4),
        ERROR(5),
        PAUSED(6),
    }
}
