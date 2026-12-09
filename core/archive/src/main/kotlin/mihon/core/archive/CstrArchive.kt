package mihon.core.archive

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.os.Build
import ca.mpreg.imagedecoder.ImageDecoder
import com.hippo.unifile.UniFile
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil

private const val HEADER_SIZE = 32
private const val COVER_DESCRIPTOR_SIZE = 16
private const val FLAG_COVER = 2
private const val PAGE_SIZE = 16
private const val CHUNK_SIZE = 20
private const val THUMBNAIL_RECORD_SIZE = 16
private const val FLAG_THUMBNAILS = 1
private const val MAX_THUMBNAIL_DIMENSION = 512
private const val MAX_THUMBNAIL_SIZE = 256 * 1024
private const val MAX_INDEX_SIZE = 8 * 1024 * 1024
private const val MAX_METADATA_SIZE = 256 * 1024
internal const val CSTR_MAX_CHUNK_SIZE = 32 * 1024 * 1024
private const val MAX_CHUNK_PIXELS = 32 * 1024 * 1024
private const val WEBP_MAX_DIMENSION = 16383
private const val WEBP_QUALITY = 85
private const val THUMBNAIL_QUALITY = 72
private const val COVER_MAX_WIDTH = 1024
private const val COVER_MAX_BYTES = 192 * 1024
private val MAGIC = byteArrayOf(0x43, 0x53, 0x54, 0x52)

private data class CstrPage(val width: Int, val height: Int, val firstChunk: Int, val chunkCount: Int)
private data class CstrChunk(val height: Int, val codec: CstrCodec, val offset: Long, val size: Int)
private data class CstrPreview(val width: Int, val height: Int, val offset: Long, val size: Int)
private data class CstrHeader(
    val hasThumbnails: Boolean,
    val pageCount: Int,
    val chunkCount: Int,
    val indexOffset: Long,
    val indexSize: Int,
    val metadataSize: Long,
    val cover: CstrPreview?,
) {
    val payloadStart: Long get() = indexOffset + indexSize + metadataSize + (cover?.size ?: 0)
}
private data class EncodedPreview(val width: Int, val height: Int, val bytes: ByteArray)

internal fun fitsCstrImage(width: Int, height: Int): Boolean =
    width in 1..WEBP_MAX_DIMENSION && height in 1..WEBP_MAX_DIMENSION && width.toLong() * height <= MAX_CHUNK_PIXELS

suspend fun writeCstrArchive(
    cacheDir: File,
    destination: UniFile,
    images: List<UniFile>,
    metadataObject: JSONObject,
    comicInfo: UniFile?,
) {
    requireCstr(images.isNotEmpty())
    val stillImages = images.filterNot {
        coroutineContext.ensureActive()
        it.isMultiFrameWebp()
    }
    if (stillImages.isEmpty()) throw IOException("CSTR has no pages after skipping animated WebP images")
    val pageTablesSize = stillImages.size.toLong() * (PAGE_SIZE + THUMBNAIL_RECORD_SIZE)
    requireCstr(pageTablesSize + stillImages.size.toLong() * CHUNK_SIZE <= MAX_INDEX_SIZE)
    val metadata = metadataObject.apply {
        comicInfo?.openInputStream()?.bufferedReader()?.use { put("comicInfo", it.readText()) }
    }.toString().toByteArray(Charsets.UTF_8)
    if (metadata.size > MAX_METADATA_SIZE) throw IOException("CSTR metadata exceeds 256 KiB")
    val pages = mutableListOf<CstrPage>()
    val chunks = mutableListOf<CstrChunk>()
    val thumbnails = mutableListOf<CstrPreview>()
    var cover: EncodedPreview? = null
    var offset = 0L
    var thumbnailOffset = 0L
    val payload = File.createTempFile("cstr-body-", ".tmp", cacheDir)
    var thumbnailFile: File? = null
    try {
        val previews = File.createTempFile("cstr-thumbnails-", ".tmp", cacheDir).also { thumbnailFile = it }
        payload.outputStream().buffered().use { output ->
            previews.outputStream().buffered().use { previewOutput ->
                for (image in stillImages) {
                    coroutineContext.ensureActive()
                    val firstChunk = chunks.size
                    val (width, height) = encodeCstrImage(
                        image,
                        writeCover = if (pages.isEmpty()) ({ cover = it }) else null,
                        writeThumbnail = { thumbnail ->
                            thumbnails +=
                                CstrPreview(thumbnail.width, thumbnail.height, thumbnailOffset, thumbnail.bytes.size)
                            previewOutput.write(thumbnail.bytes)
                            thumbnailOffset += thumbnail.bytes.size
                        },
                        writeChunk = { height, codec, bytes ->
                            requireCstr(pageTablesSize + (chunks.size + 1L) * CHUNK_SIZE <= MAX_INDEX_SIZE)
                            chunks += CstrChunk(height, codec, offset, bytes.size)
                            output.write(bytes)
                            offset += bytes.size
                        },
                    )
                    pages += CstrPage(width, height, firstChunk, chunks.size - firstChunk)
                }
            }
        }

        val indexSize = pageTablesSize.toInt() + chunks.size * CHUNK_SIZE
        val bookCover = checkNotNull(cover)
        val indexOffset = HEADER_SIZE + COVER_DESCRIPTOR_SIZE
        val index = ByteBuffer.allocate(indexOffset + indexSize).order(ByteOrder.LITTLE_ENDIAN)
        index.put(MAGIC).putShort(1).putShort((FLAG_THUMBNAILS or FLAG_COVER).toShort())
            .putInt(pages.size).putInt(chunks.size).putLong(indexOffset.toLong())
            .putInt(indexSize).putInt(metadata.size)
        index.putLong(indexOffset.toLong() + indexSize + metadata.size).putInt(bookCover.bytes.size)
            .putShort(bookCover.width.toShort()).putShort(bookCover.height.toShort())
        pages.forEach { page ->
            index.putInt(page.width).putInt(page.height).putInt(page.firstChunk).putInt(page.chunkCount)
        }
        chunks.forEach { chunk ->
            index.putInt(chunk.height).putInt(chunk.codec.id).putLong(chunk.offset).putInt(chunk.size)
        }
        thumbnails.forEach { thumbnail ->
            index.putShort(thumbnail.width.toShort()).putShort(thumbnail.height.toShort())
                .putInt(thumbnail.size).putLong(thumbnail.offset)
        }
        destination.openOutputStream().buffered().use { output ->
            output.write(index.array())
            output.write(metadata)
            output.write(bookCover.bytes)
            payload.copyCstrDataTo(output)
            previews.copyCstrDataTo(output)
        }
    } finally {
        payload.delete()
        thumbnailFile?.delete()
    }
}

private suspend fun File.copyCstrDataTo(output: OutputStream) {
    inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
        }
    }
}

@Suppress("DEPRECATION")
private suspend fun encodeCstrImage(
    image: UniFile,
    writeCover: ((EncodedPreview) -> Unit)?,
    writeThumbnail: (EncodedPreview) -> Unit,
    writeChunk: (Int, CstrCodec, ByteArray) -> Unit,
): Pair<Int, Int> {
    val orientation = try {
        image.openInputStream().use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }
    val transform = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                setRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                setRotate(-90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
        }
    }
    return image.openInputStream().use { input ->
        val decoder = if (transform.isIdentity) {
            try {
                BitmapRegionDecoder.newInstance(input, false)
            } catch (_: IOException) {
                null
            }
        } else {
            null
        }
        val bitmap = if (decoder == null) {
            val original = image.openInputStream().use { BitmapFactory.decodeStream(it) }
                ?: image.openInputStream().use { ImageDecoder.open(it).use { decoder -> decoder.decodeToBitmap() } }
            try {
                Bitmap.createBitmap(original, 0, 0, original.width, original.height, transform, true).also {
                    if (it !== original) original.recycle()
                }
            } catch (error: Throwable) {
                original.recycle()
                throw error
            }
        } else {
            null
        }

        try {
            val width = decoder?.width ?: checkNotNull(bitmap).width
            val height = decoder?.height ?: checkNotNull(bitmap).height
            requireCstr(width in 1..WEBP_MAX_DIMENSION && height > 0)
            writeCover?.invoke(encodeCover(width, height, decoder, bitmap))
            writeThumbnail(encodeThumbnail(width, height, decoder, bitmap))
            // Android reports an undefined orientation for images without an EXIF orientation tag.
            val original = if (transform.isIdentity) image.readCstrOriginal(width, height) else null
            if (original != null) {
                writeChunk(height, original.codec, original.bytes)
                return@use width to height
            }
            val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            var step = minOf(WEBP_MAX_DIMENSION, MAX_CHUNK_PIXELS / width)
            var y = 0
            while (y < height) {
                coroutineContext.ensureActive()
                val stripHeight = minOf(step, height - y)
                val strip = if (decoder != null) {
                    decoder.decodeRegion(Rect(0, y, width, y + stripHeight), options)
                        ?: throw IOException("Unable to decode CSTR page region ${image.name}")
                } else {
                    Bitmap.createBitmap(checkNotNull(bitmap), 0, y, width, stripHeight)
                }
                val bytes = try {
                    strip.encodeWebp(WEBP_QUALITY)
                } finally {
                    if (strip !== bitmap) strip.recycle()
                }
                if (bytes.size > CSTR_MAX_CHUNK_SIZE && stripHeight > 1) {
                    step = stripHeight / 2
                    continue
                }
                requireCstr(bytes.size in 1..CSTR_MAX_CHUNK_SIZE)
                writeChunk(stripHeight, CstrCodec.WEBP, bytes)
                y += stripHeight
            }
            width to height
        } finally {
            decoder?.recycle()
            bitmap?.recycle()
        }
    }
}

@Suppress("DEPRECATION")
private fun encodeCover(width: Int, height: Int, decoder: BitmapRegionDecoder?, bitmap: Bitmap?): EncodedPreview {
    val scale = minOf(1.0, COVER_MAX_WIDTH.toDouble() / width, CstrArchive.COVER_MAX_HEIGHT.toDouble() / height)
    var targetWidth = (width * scale).toInt().coerceAtLeast(1)
    var targetHeight = (height * scale).toInt().coerceAtLeast(1)
    val source = if (decoder != null) {
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(maxOf(width / targetWidth, height / targetHeight))
        }
        decoder.decodeRegion(Rect(0, 0, width, height), options) ?: throw IOException("Unable to decode CSTR cover")
    } else {
        checkNotNull(bitmap)
    }
    try {
        while (true) {
            val resized = Bitmap.createScaledBitmap(source, targetWidth, targetHeight, true)
            val bytes = try {
                resized.encodeWebp(WEBP_QUALITY)
            } finally {
                if (resized !== source) resized.recycle()
            }
            if (bytes.size <= COVER_MAX_BYTES) return EncodedPreview(targetWidth, targetHeight, bytes)
            val shrink = minOf(
                (targetWidth * 3 / 4).coerceAtLeast(1).toDouble() / width,
                (targetHeight * 3 / 4).coerceAtLeast(1).toDouble() / height,
            )
            targetWidth = (width * shrink).toInt().coerceAtLeast(1)
            targetHeight = (height * shrink).toInt().coerceAtLeast(1)
        }
    } finally {
        if (source !== bitmap) source.recycle()
    }
}

@Suppress("DEPRECATION")
private fun encodeThumbnail(
    width: Int,
    height: Int,
    decoder: BitmapRegionDecoder?,
    bitmap: Bitmap?,
): EncodedPreview {
    val cropWidth = minOf(width.toLong(), height * 2L).toInt()
    val cropHeight = minOf(height.toLong(), width * 2L).toInt()
    val left = (width - cropWidth) / 2
    val scale = minOf(1.0, maxOf(160.0 / cropWidth, 224.0 / cropHeight))
    val targetWidth = ceil(cropWidth * scale).toInt()
    val targetHeight = ceil(cropHeight * scale).toInt()
    val crop = if (decoder != null) {
        val options = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(minOf(cropWidth / targetWidth, cropHeight / targetHeight))
        }
        decoder.decodeRegion(Rect(left, 0, left + cropWidth, cropHeight), options)
            ?: throw IOException("Unable to decode CSTR thumbnail region")
    } else {
        Bitmap.createBitmap(checkNotNull(bitmap), left, 0, cropWidth, cropHeight)
    }
    try {
        val thumbnail = Bitmap.createScaledBitmap(crop, targetWidth, targetHeight, true)
        try {
            val bytes = thumbnail.encodeWebp(THUMBNAIL_QUALITY)
            requireCstr(bytes.size in 1..MAX_THUMBNAIL_SIZE)
            return EncodedPreview(targetWidth, targetHeight, bytes)
        } finally {
            if (thumbnail !== crop) thumbnail.recycle()
        }
    } finally {
        if (crop !== bitmap) crop.recycle()
    }
}

@Suppress("DEPRECATION")
private fun Bitmap.encodeWebp(quality: Int): ByteArray {
    val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Bitmap.CompressFormat.WEBP_LOSSY
    } else {
        Bitmap.CompressFormat.WEBP
    }
    return ByteArrayOutputStream().apply {
        if (!compress(format, quality, this)) throw IOException("Unable to encode CSTR WebP")
    }.toByteArray()
}

class CstrArchive(
    fileSize: Long,
    private val openStream: () -> InputStream,
    private val openRange: ((pageIndex: Int, offset: Long, length: Long) -> InputStream)? = null,
) {
    constructor(file: UniFile) : this(file.length(), file::openInputStream)

    private val pages: List<CstrPage>
    private val chunks: List<CstrChunk>
    private val metadataOffset: Long
    private val metadataSize: Int
    private val payloadStart: Long
    private val cover: CstrPreview?
    private val thumbnails: List<CstrPreview>

    val pageCount: Int get() = pages.size

    init {
        DataInputStream(openStream().buffered()).use { input ->
            val (hasThumbnails, pageCount, chunkCount, indexOffset, indexSize, metaSize, embeddedCover) =
                readCstrHeader(input, fileSize)
            metadataOffset = indexOffset + indexSize
            metadataSize = metaSize.takeIf { it in 1L..MAX_METADATA_SIZE.toLong() }?.toInt() ?: 0
            cover = embeddedCover
            payloadStart = metadataOffset + metaSize + (cover?.size ?: 0)
            val index = if (openRange != null) {
                readAt(-1, indexOffset, indexSize.toLong()) { it.readBuffer(indexSize) }
            } else {
                input.readBuffer(indexSize)
            }
            var nextChunk = 0
            pages = List(pageCount) {
                val page = CstrPage(index.int, index.int, index.int, index.int)
                requireCstr(
                    page.width > 0 && page.height > 0 && page.firstChunk == nextChunk &&
                        page.chunkCount in 1..(chunkCount - nextChunk),
                )
                nextChunk += page.chunkCount
                page
            }
            requireCstr(nextChunk == chunkCount)
            var nextOffset = 0L
            chunks = List(chunkCount) {
                val height = index.int
                val codecId = index.int
                val codec = CstrCodec.entries.getOrNull(codecId - 1)
                    ?: throw IOException("Unsupported CSTR image codec: $codecId")
                val chunk = CstrChunk(height, codec, index.long, index.int)
                requireCstr(
                    chunk.height > 0 && chunk.offset == nextOffset &&
                        chunk.size in 1..CSTR_MAX_CHUNK_SIZE,
                )
                nextOffset += chunk.size
                chunk
            }
            val payloadSize = fileSize - payloadStart
            requireCstr(nextOffset <= payloadSize)
            if (hasThumbnails) {
                thumbnails = readThumbnailTable(index, pageCount, payloadStart + nextOffset, payloadSize - nextOffset)
            } else {
                requireCstr(nextOffset == payloadSize)
                thumbnails = emptyList()
            }
            pages.forEach { page ->
                val end = page.firstChunk + page.chunkCount
                val pageChunks = chunks.subList(page.firstChunk, end)
                requireCstr(pageChunks.sumOf { it.height.toLong() } == page.height.toLong())
                requireCstr(pageChunks.all { fitsCstrImage(page.width, it.height) })
            }
        }
    }

    fun pageExtension(index: Int): String {
        val page = pages[index]
        return if (page.chunkCount > 1) "png" else chunks[page.firstChunk].codec.extension
    }

    fun readMetadata(): JSONObject? =
        if (metadataSize > 0) JSONObject(readImageBytes(metadataOffset, metadataSize).decodeToString()) else null

    /** Returns the embedded cover, or an image from the first page of older archives. */
    fun openCover(): InputStream = cover?.let { readWebpPreview(it)?.inputStream() } ?: openCoverFallback()

    private fun openCoverFallback(): InputStream {
        val bytes = thumbnails.firstOrNull()?.let { readWebpPreview(it) }
        if (bytes != null) return bytes.inputStream()

        val first = chunks.first()
        return readImageBytes(payloadStart + first.offset, first.size).inputStream()
    }

    fun readPreview(index: Int): Bitmap? {
        val bytes = thumbnails.getOrNull(index)?.let { readWebpPreview(it, index) }
        if (bytes != null) BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let { return it }

        val page = pages[index]
        val first = chunks[page.firstChunk]
        val firstChunk = readImageBytes(payloadStart + first.offset, first.size, index)
        val options = BitmapFactory.Options().apply {
            val ratio = maxOf(page.width, first.height) / MAX_THUMBNAIL_DIMENSION
            inSampleSize = Integer.highestOneBit(ratio).coerceAtLeast(1)
        }
        return BitmapFactory.decodeByteArray(firstChunk, 0, firstChunk.size, options)
    }

    fun readEmbeddedPreview(index: Int): Bitmap? = thumbnails.getOrNull(index)?.let { thumbnail ->
        readWebpPreview(thumbnail, index)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }

    private fun readWebpPreview(preview: CstrPreview, pageIndex: Int = -1): ByteArray? {
        val bytes = readImageBytes(preview.offset, preview.size, pageIndex)
        return bytes.takeIf { matchesWebpPreview(preview, it) }
    }

    private fun readImageBytes(offset: Long, size: Int, pageIndex: Int = -1): ByteArray =
        readAt(pageIndex, offset, size.toLong()) { it.readBytes(size) }

    /** The original independently decodable images that make up a multi-strip page. */
    fun stripHeights(index: Int): List<Int> {
        val page = pages[index]
        if (page.chunkCount <= 1) return emptyList()
        return List(page.chunkCount) { chunks[page.firstChunk + it].height }
    }

    fun pageWidth(index: Int): Int = pages[index].width

    fun readStrip(index: Int, strip: Int): ByteArray {
        val page = pages[index]
        require(strip in 0 until page.chunkCount)
        val chunk = chunks[page.firstChunk + strip]
        val bytes = readImageBytes(payloadStart + chunk.offset, chunk.size, index)
        ImageDecoder.open(bytes.inputStream()).use { image ->
            val expected = when (chunk.codec) {
                CstrCodec.WEBP -> ImageDecoder.Format.WEBP
                CstrCodec.AVIF -> ImageDecoder.Format.AVIF
                CstrCodec.PNG -> ImageDecoder.Format.PNG
                CstrCodec.JPEG -> ImageDecoder.Format.JPEG
            }
            requireCstr(
                image.format == expected && image.pages == 1 && image.width == page.width && image.height == chunk.height,
            )
        }
        return bytes
    }

    fun openPage(index: Int): InputStream = readPage(index).inputStream()

    fun readPage(index: Int): ByteArray {
        val page = pages[index]
        val first = chunks[page.firstChunk]
        val last = chunks[page.firstChunk + page.chunkCount - 1]
        val offset = payloadStart + first.offset
        return readAt(index, offset, last.offset + last.size - first.offset) { input ->
            if (page.chunkCount == 1) {
                input.readBytes(first.size)
            } else {
                readChunkedPage(input, page)
            }
        }
    }

    private inline fun <T> readAt(pageIndex: Int, offset: Long, length: Long, read: (DataInputStream) -> T): T {
        val range = openRange?.invoke(pageIndex, offset, length)
        return DataInputStream(range ?: openStream()).use { input ->
            if (range == null) input.skipFully(offset)
            read(input)
        }
    }

    private fun readChunkedPage(input: DataInputStream, page: CstrPage): ByteArray {
        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            var y = 0
            repeat(page.chunkCount) { index ->
                val chunk = chunks[page.firstChunk + index]
                val bytes = input.readBytes(chunk.size)
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                val strip = if (options.outWidth > 0) {
                    requireCstr(options.outWidth == page.width && options.outHeight == chunk.height)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        ?: throw IOException("Unable to decode CSTR chunk")
                } else {
                    bytes.inputStream().use {
                        ImageDecoder.open(it).use { decoder ->
                            requireCstr(decoder.width == page.width && decoder.height == chunk.height)
                            decoder.decodeToBitmap()
                        }
                    }
                }
                try {
                    requireCstr(strip.width == page.width && strip.height == chunk.height)
                    canvas.drawBitmap(strip, null, Rect(0, y, page.width, y + chunk.height), null)
                } finally {
                    strip.recycle()
                }
                y += chunk.height
            }
            return ByteArrayOutputStream().apply {
                if (!bitmap.compress(
                        Bitmap.CompressFormat.PNG,
                        100,
                        this,
                    )
                ) {
                    throw IOException("Unable to read CSTR page")
                }
            }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
    companion object {
        const val COVER_HEADER_BYTES = HEADER_SIZE + COVER_DESCRIPTOR_SIZE
        const val COVER_MAX_HEIGHT = 1450

        /** Reads an embedded cover without loading the page index unless a fallback is needed. */
        fun openRemoteCover(fileSize: Long, read: (offset: Long, length: Int) -> ByteArray): InputStream {
            requireCstr(fileSize > HEADER_SIZE)
            val headerBytes = read(0, minOf(COVER_HEADER_BYTES.toLong(), fileSize).toInt())
            val cover = DataInputStream(headerBytes.inputStream()).use { readCstrHeader(it, fileSize).cover }
            cover?.let { preview ->
                val bytes = read(preview.offset, preview.size)
                if (matchesWebpPreview(preview, bytes)) return bytes.inputStream()
            }
            return CstrArchive(fileSize, { headerBytes.inputStream() }) { _, offset, length ->
                read(offset, length.toInt()).inputStream()
            }.openCoverFallback()
        }
    }
}

private fun readCstrHeader(input: DataInputStream, fileSize: Long): CstrHeader {
    val header = input.readBuffer(HEADER_SIZE)
    requireCstr(MAGIC.indices.all { header.get() == MAGIC[it] })
    requireCstr(header.short.toInt() == 1)
    val flags = header.short.toInt()
    requireCstr(flags and (FLAG_THUMBNAILS or FLAG_COVER).inv() == 0)
    val hasThumbnails = flags and FLAG_THUMBNAILS != 0
    val hasCover = flags and FLAG_COVER != 0
    val pageCount = header.int
    val chunkCount = header.int
    val indexOffset = header.long
    val indexSize = header.int
    val metadataSize = header.int.toLong() and 0xFFFFFFFFL
    val pageIndexSize = PAGE_SIZE + if (hasThumbnails) THUMBNAIL_RECORD_SIZE else 0
    requireCstr(
        pageCount > 0 && chunkCount >= pageCount &&
            indexOffset == (HEADER_SIZE + if (hasCover) COVER_DESCRIPTOR_SIZE else 0).toLong() &&
            indexSize in 1..MAX_INDEX_SIZE &&
            indexSize.toLong() == pageCount.toLong() * pageIndexSize + chunkCount.toLong() * CHUNK_SIZE,
    )
    val cover = if (hasCover) {
        val descriptor = input.readBuffer(COVER_DESCRIPTOR_SIZE)
        val offset = indexOffset + indexSize + metadataSize
        requireCstr(descriptor.long == offset)
        val size = descriptor.int
        val width = descriptor.short.toInt()
        val height = descriptor.short.toInt()
        requireCstr(size in 1..2 * 1024 * 1024 && width in 1..2560 && height in 1..2560)
        CstrPreview(width, height, offset, size)
    } else {
        null
    }
    return CstrHeader(hasThumbnails, pageCount, chunkCount, indexOffset, indexSize, metadataSize, cover).also {
        requireCstr(it.payloadStart < fileSize)
    }
}

private fun matchesWebpPreview(preview: CstrPreview, bytes: ByteArray): Boolean {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    return bounds.outMimeType == "image/webp" && bounds.outWidth == preview.width && bounds.outHeight == preview.height
}

private fun readThumbnailTable(index: ByteBuffer, pageCount: Int, start: Long, size: Long): List<CstrPreview> {
    var nextOffset = 0L
    val thumbnails = List(pageCount) {
        val width = index.short.toInt() and 0xFFFF
        val height = index.short.toInt() and 0xFFFF
        val length = index.int
        val offset = index.long
        requireCstr(
            width in 1..MAX_THUMBNAIL_DIMENSION && height in 1..MAX_THUMBNAIL_DIMENSION &&
                length in 1..MAX_THUMBNAIL_SIZE && offset == nextOffset && length <= size - nextOffset,
        )
        nextOffset += length
        CstrPreview(width, height, start + offset, length)
    }
    requireCstr(nextOffset == size)
    return thumbnails
}

private fun DataInputStream.readBytes(size: Int) = ByteArray(size).also { readFully(it) }

private fun DataInputStream.readBuffer(size: Int) = ByteBuffer.wrap(readBytes(size)).order(ByteOrder.LITTLE_ENDIAN)

private fun InputStream.skipFully(size: Long) {
    var remaining = size
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            if (read() == -1) throw IOException("Truncated CSTR archive")
            remaining--
        }
    }
}

private fun requireCstr(valid: Boolean) {
    if (!valid) throw IOException("Invalid or unsupported CSTR archive")
}
