package eu.kanade.tachiyomi.util.waifu2x

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.data.upscale.exceedsUpscaleSkipLimit
import eu.kanade.tachiyomi.data.upscale.upscalePrescaleSize
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Runs the reader's image enhancement model over one bitmap for the batch upscaler, using the
 * current image enhancement settings (model, scale, denoise level, backend and size limits) so a
 * batch-upscaled page matches what the reader would have produced.
 */
object BatchImageUpscaler {

    /** The page was left untouched because of the configured limits or model constraints. */
    class SkippedException(message: String) : Exception(message)

    suspend fun upscale(
        context: Context,
        preferences: ReaderPreferences,
        source: Bitmap,
        pageId: Int = -1,
    ): Bitmap {
        val model = preferences.realCuganModel().get()
        val style = preferences.realEsrganStyle().get()
        val noise = preferences.realCuganNoiseLevel().get()
        val scale = preferences.realCuganScale().get()

        if (
            exceedsUpscaleSkipLimit(
                source.width,
                source.height,
                preferences.realCuganSkipMaxSizeWidth().get(),
                preferences.realCuganSkipMaxSizeHeight().get(),
            )
        ) {
            throw SkippedException("source ${source.width}x${source.height} exceeds the skip limit")
        }

        val effectiveScale = ImageEnhancementCache.getEffectiveScale(model, scale, style)
        val backend = Waifu2x.resolveProcessingBackend(
            preferences.realCuganProcessingBackend().get(),
            model,
            effectiveScale,
        )
        val precision = Waifu2x.resolvePrecision(
            preferences.realCuganPrecision().get(),
            backend,
            model,
            effectiveScale,
            style,
        )
        if (backend != Waifu2x.PROCESSING_BACKEND_VULKAN && !Waifu2x.isQualcommNpuModelSupported(model, effectiveScale)) {
            throw SkippedException("model $model at ${effectiveScale}x is not supported by backend $backend")
        }

        val tileSleepMs = when (preferences.realCuganPerformanceMode().get()) {
            1 -> 5
            2 -> 15
            else -> 0
        }
        val tileSize = preferences.realCuganTileSize().get().coerceAtLeast(32)
        val fp16Arithmetic = preferences.realCuganFp16Arithmetic().get()

        var input = source
        var ownsInput = false
        try {
            upscalePrescaleSize(
                source.width,
                source.height,
                preferences.realCuganMaxSizeWidth().get(),
                preferences.realCuganMaxSizeHeight().get(),
            )?.let { (width, height) ->
                val scaled = scaleBitmap(source, width, height)
                if (scaled !== source) {
                    input = scaled
                    ownsInput = true
                }
            }

            currentCoroutineContext().ensureActive()
            val initialized = when (model) {
                0 -> Waifu2x.initRealCugan(
                    context, noise, effectiveScale, isPro = false,
                    tileSleepMs = tileSleepMs, tileSize = tileSize, precision = precision,
                    fp16Arithmetic = fp16Arithmetic, processingBackend = backend,
                )
                1 -> Waifu2x.initRealCugan(
                    context, noise, effectiveScale, isPro = true,
                    tileSleepMs = tileSleepMs, tileSize = tileSize, precision = precision,
                    fp16Arithmetic = fp16Arithmetic, processingBackend = backend,
                )
                Waifu2x.MODEL_REAL_ESRGAN_ANIME -> Waifu2x.initRealESRGAN(
                    context, effectiveScale, style = style,
                    tileSleepMs = tileSleepMs, tileSize = tileSize, precision = precision,
                    fp16Arithmetic = fp16Arithmetic, processingBackend = backend,
                )
                3 -> Waifu2x.initNose(
                    context, tileSleepMs = tileSleepMs, tileSize = tileSize,
                    precision = precision, fp16Arithmetic = fp16Arithmetic,
                )
                4 -> Waifu2x.initWaifu2x(
                    context, noise, effectiveScale, tileSleepMs = tileSleepMs, tileSize = tileSize,
                    precision = precision, fp16Arithmetic = fp16Arithmetic,
                )
                5 -> Waifu2x.initWaifu2xUpconv7(
                    context, noise, effectiveScale, tileSleepMs = tileSleepMs, tileSize = tileSize,
                    precision = precision, fp16Arithmetic = fp16Arithmetic,
                )
                else -> if (Waifu2x.isW2xExModel(model)) {
                    Waifu2x.initW2xEx(
                        context, model, scale = effectiveScale,
                        tileSleepMs = tileSleepMs, tileSize = tileSize, precision = precision,
                        fp16Arithmetic = fp16Arithmetic, processingBackend = backend,
                    )
                } else {
                    Waifu2x.initRealCugan(
                        context, noise, effectiveScale,
                        tileSleepMs = tileSleepMs, tileSize = tileSize, precision = precision,
                        fp16Arithmetic = fp16Arithmetic, processingBackend = backend,
                    )
                }
            }
            if (!initialized) throw SkippedException("model $model could not be initialized")

            currentCoroutineContext().ensureActive()
            val processed = when (model) {
                0, 1 -> Waifu2x.processRealCugan(input, pageId)
                Waifu2x.MODEL_REAL_ESRGAN_ANIME -> Waifu2x.processRealESRGAN(input, pageId)
                3 -> Waifu2x.processNose(input, pageId)
                4, 5 -> Waifu2x.processWaifu2x(input, pageId)
                else -> if (Waifu2x.isW2xExModel(model)) {
                    Waifu2x.processW2xEx(input, pageId)
                } else {
                    Waifu2x.processRealCugan(input, pageId)
                }
            } ?: throw SkippedException("inference failed for model $model")
            return processed
        } finally {
            if (ownsInput && !input.isRecycled) input.recycle()
        }
    }

    private fun scaleBitmap(source: Bitmap, width: Int, height: Int): Bitmap {
        if (source.width == width && source.height == height) return source
        return Waifu2x.scaleBitmapNative(source, width.coerceAtLeast(1), height.coerceAtLeast(1))
            ?: Bitmap.createScaledBitmap(source, width.coerceAtLeast(1), height.coerceAtLeast(1), true)
    }
}
