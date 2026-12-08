package eu.kanade.tachiyomi.ui.reader.viewer.webtoon

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updateMargins
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.presentation.util.formattedMessage
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderCstrStrip
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderProgressIndicator
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.dpToPx
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import okio.BufferedSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Holder of the webtoon reader for a single page of a chapter.
 *
 * @param frame the root view for this holder.
 * @param viewer the webtoon viewer.
 * @constructor creates a new webtoon holder.
 */
class WebtoonPageHolder(
    internal val frame: ReaderPageImageView,
    viewer: WebtoonViewer,
) : WebtoonBaseHolder(frame, viewer) {

    private data class DisplaySegment(
        val bytes: ByteArray,
        val isAnimated: Boolean,
        val enhancementVariant: String,
    )

    private class MountedCstrStrip(val view: FrameLayout) {
        var job: Job? = null
        var image: ReaderPageImageView? = null
    }

    /**
     * Loading progress bar to indicate the current progress.
     */
    private val progressIndicator = createProgressIndicator()

    /**
     * Progress bar container. Needed to keep a minimum height size of the holder, otherwise the
     * adapter would create more views to fill the screen, which is not wanted.
     */
    private lateinit var progressContainer: ViewGroup

    /**
     * Error layout to show when the image fails to load.
     */
    private var errorLayout: ReaderErrorBinding? = null

    /**
     * Getter to retrieve the height of the recycler view.
     */
    private val parentHeight
        get() = viewer.recycler.height

    private val pageContainer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }

    private val segmentFrames = mutableListOf<ReaderPageImageView>()
    private val loadedSegments = linkedSetOf<Int>()
    private var cstrStripLayout: CstrStripLayout? = null
    private val mountedCstrStrips = mutableMapOf<Int, MountedCstrStrip>()
    private var pendingSelectionSequence: Int? = null
    private var lastSelectionSequence = -1

    /**
     * Page of a chapter.
     */
    private var page: ReaderPage? = null

    private val scope = MainScope()

    /**
     * Job for loading the page.
     */
    private var loadJob: Job? = null

    init {
        frame.addView(pageContainer, 0, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        frame.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    if (cstrStripLayout != null) viewer.recycler.post { updateCstrStripViewport() }
                }

                override fun onViewDetachedFromWindow(view: View) {
                    if (cstrStripLayout != null) {
                        scope.launch {
                            if (!frame.isAttachedToWindow) releaseCstrStrips()
                        }
                    }
                }
            },
        )
        refreshLayoutParams()
    }

    /**
     * Binds the given [page] with this view holder, subscribing to its state.
     */
    fun bind(page: ReaderPage) {
        loadJob?.cancel()
        if (cstrStripLayout != null) {
            clearCstrDisplay()
            progressContainer.isVisible = true
        }
        this.page = page
        frame.pageIndex = page.index
        frame.mangaId = viewer.activity.viewModel.manga?.id ?: -1L
        frame.chapterId = page.chapter.chapter.id ?: -1L
        frame.readerPage = page
        frame.controlsCurrentPageSelection = false
        pendingSelectionSequence = null
        lastSelectionSequence = -1
        loadJob = scope.launch { loadPageAndProcessStatus() }
        refreshLayoutParams()
    }

    fun boundPage(): ReaderPage? = page

    fun notifyPageSelected(selectionSequence: Int) {
        if (lastSelectionSequence == selectionSequence) return
        pendingSelectionSequence = selectionSequence
        val imageFrames = if (cstrStripLayout == null) segmentFrames else mountedCstrStrips.values.mapNotNull { it.image }
        if (imageFrames.isEmpty()) return

        lastSelectionSequence = selectionSequence
        imageFrames.forEach { it.onPageSelected(true) }
        pendingSelectionSequence = null
    }

    fun preloadLeadingSegment() {
        val leading = segmentFrames.firstOrNull() ?: mountedCstrStrips[0]?.image
        leading?.promoteEnhancementRequest(highPriority = true)
    }

    private fun refreshLayoutParams() {
        frame.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            if (!viewer.isContinuous) {
                bottomMargin = 15.dpToPx
            }

            marginEnd = viewer.recycler.sidePaddingPixels
            marginStart = viewer.recycler.sidePaddingPixels
        }
    }

    /**
     * Called when the view is recycled and added to the view pool.
     */
    override fun recycle() {
        loadJob?.cancel()
        loadJob = null

        clearCstrDisplay()
        removeErrorLayout()
        loadedSegments.clear()
        pendingSelectionSequence = null
        lastSelectionSequence = -1
        segmentFrames.forEach { it.recycle() }
        progressIndicator.setProgress(0)
        progressContainer.isVisible = true
    }

    /**
     * Loads the page and processes changes to the page's status.
     *
     * Returns immediately if there is no page or the page has no PageLoader.
     * Otherwise, this function does not return. It will continue to process status changes until
     * the Job is cancelled.
     */
    private suspend fun loadPageAndProcessStatus() {
        val page = page ?: return
        val loader = page.chapter.pageLoader ?: return
        supervisorScope {
            launch(Dispatchers.IO) {
                loader.loadPage(page)
            }
            page.statusFlow.collectLatest { state ->
                when (state) {
                    Page.State.Queue -> setQueued()
                    Page.State.LoadPage -> setLoading()
                    Page.State.DownloadImage -> {
                        setDownloading()
                        page.progressFlow.collectLatest { value ->
                            progressIndicator.setProgress(value)
                        }
                    }
                    Page.State.Ready -> setImage()
                    is Page.State.Error -> setError(state.error)
                }
            }
        }
    }

    /**
     * Called when the page is queued.
     */
    private fun setQueued() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is loading.
     */
    private fun setLoading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is downloading
     */
    private fun setDownloading() {
        progressContainer.isVisible = true
        progressIndicator.show()
        removeErrorLayout()
    }

    /**
     * Called when the page is ready.
     */
    private suspend fun setImage() {
        progressIndicator.setProgress(0)

        val page = page ?: return
        val strips = page.cstrStrips
        if (!strips.isNullOrEmpty() && !viewer.config.imageCropBorders) {
            val needsWholePageTransform = strips.first().width.toLong() > strips.sumOf { it.height.toLong() } &&
                (viewer.config.dualPageRotateToFit || viewer.config.dualPageSplit)
            if (!needsWholePageTransform) {
                bindCstrStrips(page, strips)
                return
            }
        }
        val streamFn = page.stream ?: return

        try {
            val segments = withIOContext {
                val source = streamFn().use { process(Buffer().readFrom(it)) }
                buildDisplaySegments(page, source)
            }
            withUIContext {
                bindDisplaySegments(page, segments)
                removeErrorLayout()
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e)
            withContext(Dispatchers.Main) {
                setError(e)
            }
        }
    }

    private fun buildDisplaySegments(page: ReaderPage, source: BufferedSource): List<DisplaySegment> {
        val isAnimated = ImageUtil.isAnimatedAndSupported(source)
        if (isAnimated) {
            return listOf(
                DisplaySegment(
                    bytes = source.readByteArray(),
                    isAnimated = true,
                    enhancementVariant = page.enhancementKeySuffix,
                ),
            )
        }

        val splitSegments = ImageUtil.splitTallImageForReader(source.peek())
        if (splitSegments.isNullOrEmpty()) {
            return listOf(
                DisplaySegment(
                    bytes = source.readByteArray(),
                    isAnimated = false,
                    enhancementVariant = page.enhancementKeySuffix,
                ),
            )
        }

        // The loader cannot know that Webtoon will split this source, so it may already have
        // queued a full-page request. Segment variants are the only results displayed here;
        // cancel the redundant full-page work as soon as splitting is confirmed.
        cancelWholePageEnhancement(page)

        return splitSegments.mapIndexed { index, bytes ->
            DisplaySegment(
                bytes = bytes,
                isAnimated = false,
                enhancementVariant = segmentVariant(page, index),
            )
        }
    }

    private fun cancelWholePageEnhancement(page: ReaderPage) {
        val mangaId = page.chapter.chapter.mangaId ?: return
        val chapterId = page.chapter.chapter.id ?: return
        ImageEnhancer.cancel(mangaId, chapterId, page.index, page.enhancementKeySuffix)
    }

    private fun bindCstrStrips(page: ReaderPage, strips: List<ReaderCstrStrip>) {
        clearCstrDisplay()
        ensureSegmentFrames(0)
        loadedSegments.clear()
        if (strips.size > 1) cancelWholePageEnhancement(page)
        val layout = CstrStripLayout(context, strips)
        cstrStripLayout = layout
        pageContainer.addView(layout, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        progressContainer.isVisible = false
        removeErrorLayout()
        layout.doOnLayout { viewer.recycler.post { updateCstrStripViewport() } }
    }

    internal fun updateCstrStripViewport() {
        val layout = cstrStripLayout ?: return
        val boundPage = page ?: return
        if (!frame.isAttachedToWindow || !layout.isLaidOut || layout.height == 0) return

        val recycler = viewer.recycler
        val layoutTop = frame.top + pageContainer.top + layout.top
        val viewportTop = recycler.paddingTop - layoutTop
        val viewportBottom = recycler.height - recycler.paddingBottom - layoutTop
        val visible = layout.intersectingStrips(viewportTop, viewportBottom)
        val desired = when {
            visible != null -> visible.first..minOf(visible.last + 2, layout.strips.lastIndex)
            viewportBottom in -320.dpToPx..0 -> 0..minOf(1, layout.strips.lastIndex)
            else -> IntRange.EMPTY
        }

        val keep = if (desired.isEmpty()) desired else (desired.first - 1).coerceAtLeast(0)..desired.last
        mountedCstrStrips.keys.filterNot { it in keep }.forEach(::unmountCstrStrip)
        desired.forEach { index -> mountCstrStrip(boundPage, layout, index) }
    }

    private fun mountCstrStrip(page: ReaderPage, layout: CstrStripLayout, index: Int) {
        if (index in mountedCstrStrips) return
        val strip = layout.strips[index]
        val mount = MountedCstrStrip(FrameLayout(context))
        mountedCstrStrips[index] = mount
        layout.addStrip(index, mount.view)
        val progress = ReaderProgressIndicator(context)
        mount.view.addView(progress)

        mount.job = scope.launch {
            try {
                val segment = runInterruptible(Dispatchers.IO) {
                    val bytes = strip.open().use { it.readBytes() }
                    DisplaySegment(bytes, isAnimated = false, enhancementVariant = cstrStripVariant(page, index))
                }
                if (mountedCstrStrips[index] !== mount) return@launch
                val image = ReaderPageImageView(context, isWebtoon = true)
                mount.image = image
                mount.view.addView(image, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                bindSegmentFrame(
                    image,
                    page,
                    index,
                    segment,
                    cropBorders = false,
                    onLoaded = { progress.hide() },
                    onError = { error -> mount.view.post { showCstrStripError(page, layout, index, mount, error) } },
                )
                pendingSelectionSequence?.let(::notifyPageSelected)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                logcat(LogPriority.ERROR, error)
                showCstrStripError(page, layout, index, mount, error)
            }
        }
    }

    private fun showCstrStripError(
        page: ReaderPage,
        layout: CstrStripLayout,
        index: Int,
        mount: MountedCstrStrip,
        error: Throwable?,
    ) {
        if (mountedCstrStrips[index] !== mount) return
        mount.image?.recycle()
        mount.image = null
        mount.view.removeAllViews()
        ReaderErrorBinding.inflate(LayoutInflater.from(context), mount.view, true).apply {
            actionOpenInWebView.isVisible = false
            errorMessage.text = with(context) { error?.formattedMessage }
                ?: context.stringResource(MR.strings.decode_image_error)
            actionRetry.setOnClickListener {
                unmountCstrStrip(index)
                mountCstrStrip(page, layout, index)
            }
        }
    }

    private fun unmountCstrStrip(index: Int) {
        val mount = mountedCstrStrips.remove(index) ?: return
        mount.job?.cancel()
        mount.image?.recycle()
        cstrStripLayout?.removeView(mount.view)
    }

    private fun releaseCstrStrips() {
        mountedCstrStrips.keys.toList().forEach(::unmountCstrStrip)
    }

    private fun clearCstrDisplay() {
        val layout = cstrStripLayout ?: return
        releaseCstrStrips()
        pageContainer.removeView(layout)
        cstrStripLayout = null
    }

    private fun cstrStripVariant(page: ReaderPage, index: Int): String =
        listOf(page.enhancementKeySuffix, "cstr_strip_${index + 1}").filter(String::isNotEmpty).joinToString("__")

    private fun bindDisplaySegments(page: ReaderPage, segments: List<DisplaySegment>) {
        clearCstrDisplay()
        ensureSegmentFrames(segments.size)
        loadedSegments.clear()

        segments.forEachIndexed { index, segment ->
            bindSegmentFrame(
                segmentFrames[index],
                page,
                index,
                segment,
                cropBorders = viewer.config.imageCropBorders,
                onLoaded = { onSegmentImageLoaded(index, segments.size) },
                onError = ::setError,
            )
        }

        pendingSelectionSequence?.let { notifyPageSelected(it) }
    }

    private fun bindSegmentFrame(
        segmentFrame: ReaderPageImageView,
        page: ReaderPage,
        index: Int,
        segment: DisplaySegment,
        cropBorders: Boolean,
        onLoaded: () -> Unit,
        onError: (Throwable?) -> Unit,
    ) {
        val streamFactory = { segment.bytes.inputStream() }
        segmentFrame.recycle()
        segmentFrame.pageIndex = page.index
        segmentFrame.mangaId = viewer.activity.viewModel.manga?.id ?: -1L
        segmentFrame.chapterId = page.chapter.chapter.id ?: -1L
        segmentFrame.readerPage = page
        // Only the first segment claims the logical page's enhancement focus.
        segmentFrame.controlsCurrentPageSelection = index == 0
        segmentFrame.enhancementVariantOverride = segment.enhancementVariant
        segmentFrame.enhancementStreamOverride = streamFactory
        segmentFrame.suppressDefaultStatus = false
        segmentFrame.onImageLoaded = onLoaded
        segmentFrame.onImageLoadError = onError
        segmentFrame.onScaleChanged = { viewer.activity.hideMenu() }
        segmentFrame.onViewClicked = {}
        segmentFrame.setImage(
            Buffer().write(segment.bytes),
            segment.isAnimated,
            ReaderPageImageView.Config(
                zoomDuration = viewer.config.doubleTapAnimDuration,
                minimumScaleType = SubsamplingScaleImageView.SCALE_TYPE_FIT_WIDTH,
                cropBorders = cropBorders,
            ),
            streamFactory,
        )
    }

    private fun ensureSegmentFrames(targetCount: Int) {
        while (segmentFrames.size < targetCount) {
            val segmentFrame = ReaderPageImageView(context, isWebtoon = true).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            segmentFrames += segmentFrame
            pageContainer.addView(segmentFrame)
        }

        while (segmentFrames.size > targetCount) {
            val removed = segmentFrames.removeLast()
            removed.recycle()
            pageContainer.removeView(removed)
        }
    }

    private fun onSegmentImageLoaded(index: Int, segmentCount: Int) {
        loadedSegments += index
        if (loadedSegments.size >= segmentCount) {
            onImageDecoded()
        }
    }

    private fun segmentVariant(page: ReaderPage, index: Int): String {
        val segmentSuffix = "webtoon_seg_${index + 1}"
        val baseVariant = page.enhancementKeySuffix
        return if (baseVariant.isBlank()) {
            segmentSuffix
        } else {
            "${baseVariant}__$segmentSuffix"
        }
    }

    private fun process(imageSource: BufferedSource): BufferedSource {
        if (viewer.config.dualPageRotateToFit) {
            return rotateDualPage(imageSource)
        }

        if (viewer.config.dualPageSplit) {
            val isDoublePage = ImageUtil.isWideImage(imageSource)
            if (isDoublePage) {
                val upperSide = if (viewer.config.dualPageInvert) ImageUtil.Side.LEFT else ImageUtil.Side.RIGHT
                return ImageUtil.splitAndMerge(imageSource, upperSide)
            }
        }

        return imageSource
    }

    private fun rotateDualPage(imageSource: BufferedSource): BufferedSource {
        val isDoublePage = ImageUtil.isWideImage(imageSource)
        return if (isDoublePage) {
            val rotation = if (viewer.config.dualPageRotateToFitInvert) -90f else 90f
            ImageUtil.rotateImage(imageSource, rotation)
        } else {
            imageSource
        }
    }

    /**
     * Called when the page has an error.
     */
    private fun setError(error: Throwable?) {
        progressContainer.isVisible = false
        initErrorLayout(error)
    }

    /**
     * Called when the image is decoded and going to be displayed.
     */
    private fun onImageDecoded() {
        progressContainer.isVisible = false
        removeErrorLayout()
    }

    /**
     * Creates a new progress bar.
     */
    private fun createProgressIndicator(): ReaderProgressIndicator {
        progressContainer = FrameLayout(context)
        frame.addView(progressContainer, MATCH_PARENT, parentHeight)

        val progress = ReaderProgressIndicator(context).apply {
            updateLayoutParams<FrameLayout.LayoutParams> {
                updateMargins(top = parentHeight / 4)
            }
        }
        progressContainer.addView(progress)
        return progress
    }

    /**
     * Initializes a button to retry pages.
     */
    private fun initErrorLayout(error: Throwable?): ReaderErrorBinding {
        if (errorLayout == null) {
            errorLayout = ReaderErrorBinding.inflate(LayoutInflater.from(context), frame, true)
            errorLayout?.root?.layoutParams = FrameLayout.LayoutParams(MATCH_PARENT, (parentHeight * 0.8).toInt())
            errorLayout?.actionRetry?.setOnClickListener {
                page?.let { it.chapter.pageLoader?.retryPage(it) }
            }
        }

        val imageUrl = page?.imageUrl
        errorLayout?.actionOpenInWebView?.isVisible = imageUrl != null
        if (imageUrl != null) {
            if (imageUrl.startsWith("http", true)) {
                errorLayout?.actionOpenInWebView?.setOnClickListener {
                    val sourceId = viewer.activity.viewModel.manga?.source

                    val intent = WebViewActivity.newIntent(context, imageUrl, sourceId)
                    context.startActivity(intent)
                }
            }
        }

        errorLayout?.errorMessage?.text = with(context) { error?.formattedMessage }
            ?: context.stringResource(MR.strings.decode_image_error)

        return errorLayout!!
    }

    /**
     * Removes the decode error layout from the holder, if found.
     */
    private fun removeErrorLayout() {
        errorLayout?.let {
            frame.removeView(it.root)
            errorLayout = null
        }
    }
}

/** Sizes the whole page from its index while keeping views only for mounted strips. */
private class CstrStripLayout(context: Context, val strips: List<ReaderCstrStrip>) : FrameLayout(context) {
    private val offsets = IntArray(strips.size + 1)
    private var offsetsWidth = -1

    fun addStrip(index: Int, stripView: View) {
        stripView.tag = index
        addView(stripView)
    }

    fun intersectingStrips(top: Int, bottom: Int): IntRange? {
        val firstPixel = top.coerceAtLeast(0)
        val end = bottom.coerceAtMost(offsets.last())
        if (firstPixel >= end) return null
        return stripAt(firstPixel)..stripAt(end - 1)
    }

    private fun stripAt(y: Int): Int {
        val boundary = offsets.binarySearch(y)
        return if (boundary >= 0) boundary else -boundary - 2
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width != offsetsWidth) {
            offsetsWidth = width
            fun scaledHeight(strip: ReaderCstrStrip) = (width.toLong() * strip.height / strip.width).coerceAtLeast(1L)
            val total = strips.sumOf(::scaledHeight)
            // Android stores a measured dimension in 24 bits; leave room for rounding each strip up to one pixel.
            val bounded = total.coerceAtMost((View.MEASURED_SIZE_MASK - strips.size).toLong())
            strips.forEachIndexed { index, strip ->
                val height = (scaledHeight(strip) * bounded / total).coerceAtLeast(1L).toInt()
                offsets[index + 1] = offsets[index] + height
            }
        }
        val exactWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        for (position in 0 until childCount) {
            val child = getChildAt(position)
            val index = child.tag as Int
            val height = offsets[index + 1] - offsets[index]
            child.measure(exactWidth, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(width, offsets.last())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (position in 0 until childCount) {
            val child = getChildAt(position)
            val index = child.tag as Int
            child.layout(0, offsets[index], right - left, offsets[index + 1])
        }
    }
}
