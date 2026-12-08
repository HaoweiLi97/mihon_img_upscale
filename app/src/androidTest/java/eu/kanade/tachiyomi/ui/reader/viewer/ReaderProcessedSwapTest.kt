package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.SystemClock
import android.view.Gravity
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.util.waifu2x.ImageEnhancementCache
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ReaderProcessedSwapTest {
    @Test
    fun zoomDuringDrawingOnlyRemovesOutgoingImageAfterTheDrawReturns() = withReader { scenario, viewer, hash ->
        lateinit var original: SubsamplingScaleImageView
        scenario.onActivity {
            original = viewer.images.single()
            viewer.setEnhanced(1, hash, 96, 128)
        }
        awaitReader(scenario) { viewer.deferredPosts.isNotEmpty() }

        scenario.onActivity {
            val enhanced = viewer.images.first()
            viewer.runDeferredPost()
            val scaleBefore = original.scale
            checkNotNull(original.animateScaleAndCenter(scaleBefore * 2, original.center))
                .withDuration(5)
                .start()
            // Advance the SSIV animation without letting the reader's fade advance a frame.
            SystemClock.sleep(16)
            val frame = Bitmap.createBitmap(original.width, original.height, Bitmap.Config.ARGB_8888)
            try {
                original.draw(Canvas(frame))
            } finally {
                frame.recycle()
            }

            assertTrue(original.scale > scaleBefore)
            assertEquals(1, viewer.deferredPosts.size)
            assertSame(viewer, original.parent)
            assertEquals(2, viewer.images.size)

            viewer.runDeferredPost()
            assertNull(original.parent)
            assertSame(enhanced, viewer.images.single())
            assertEquals(2, viewer.loadCount)
        }
    }

    @Test
    fun secondSwapRetainsFirstReadyImageAsItsOutgoingImage() = withReader { scenario, viewer, hash ->
        lateinit var original: SubsamplingScaleImageView
        lateinit var first: SubsamplingScaleImageView
        scenario.onActivity {
            original = viewer.images.single()
            viewer.setEnhanced(1, hash, 96, 128)
        }
        awaitReader(scenario) { viewer.deferredPosts.isNotEmpty() }

        scenario.onActivity {
            first = viewer.images.first()
            viewer.runDeferredPost()
            viewer.setEnhanced(2, hash, 144, 192)

            assertNull(original.parent)
            assertSame(viewer, first.parent)
            assertTrue(first.isReady)
            assertEquals(1f, first.alpha, 0f)
            assertEquals(2, viewer.images.size)
        }
        awaitReader(scenario) { viewer.deferredPosts.isNotEmpty() }
        scenario.onActivity { viewer.runDeferredPost() }
        awaitReader(scenario) { viewer.images.size == 1 }

        scenario.onActivity {
            assertNull(first.parent)
            assertEquals(144, viewer.images.single().sWidth)
        }
    }

    @Test
    fun queuedSwapRevealsTheHalfSelectedWhenItsImageWasRequested() = withReader { scenario, viewer, hash ->
        scenario.onActivity {
            viewer.processedTransitionStartFraction = 0.5f
            viewer.processedTransitionEndFraction = 1f
            viewer.setEnhanced(1, hash, 96, 128)
            viewer.processedTransitionStartFraction = 0f
            viewer.processedTransitionEndFraction = 0.5f
        }
        awaitReader(scenario) { viewer.deferredPosts.isNotEmpty() }

        scenario.onActivity {
            val incoming = viewer.images.first()
            viewer.runDeferredPost()

            val clip = checkNotNull(incoming.clipBounds)
            assertEquals(incoming.width / 2f, clip.left.toFloat(), 1f)
            assertTrue(clip.right > incoming.width / 2)
        }
    }

    @Test
    fun delayedLandscapeZoomIgnoresRecycledImage() = withReader { scenario, viewer, _ ->
        val zoomDelayElapsed = CountDownLatch(1)
        scenario.onActivity {
            viewer.setImage(
                BitmapDrawable(viewer.resources, solidBitmap(128, 48, Color.WHITE)),
                ReaderPageImageView.Config(zoomDuration = 1, landscapeZoom = true),
            )
            val image = viewer.images.single()
            assertTrue(image.isReady)
            assertEquals(image.minScale, image.scale, 0f)
            viewer.onPageSelected(forward = true)
            viewer.recycle()
            assertFalse(image.isReady)
            checkNotNull(viewer.handler).postDelayed({ zoomDelayElapsed.countDown() }, 550)
        }
        assertTrue(zoomDelayElapsed.await(5, TimeUnit.SECONDS))
    }

    private fun withReader(verify: (ActivityScenario<MainActivity>, SwapReader, String) -> Unit) {
        val preferences = Injekt.get<ReaderPreferences>()
        val enhancementEnabled = preferences.realCuganEnabled()
        val previousValue = enhancementEnabled.get()
        enhancementEnabled.set(true)
        try {
            val hash = ImageEnhancementCache.getConfigHash(preferences)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var viewer: SwapReader
                scenario.onActivity { activity ->
                    viewer = SwapReader(activity)
                    activity.setContentView(
                        FrameLayout(activity).apply {
                            addView(viewer, FrameLayout.LayoutParams(320, 240, Gravity.CENTER))
                        },
                    )
                    viewer.setImage(
                        BitmapDrawable(activity.resources, solidBitmap(48, 64, Color.WHITE)),
                        ReaderPageImageView.Config(zoomDuration = 1),
                    )
                }
                awaitReader(scenario) { viewer.loadCount == 1 }
                scenario.onActivity { viewer.capturePosts = true }
                verify(scenario, viewer, hash)
            }
        } finally {
            enhancementEnabled.set(previousValue)
        }
    }

    private fun awaitReader(scenario: ActivityScenario<MainActivity>, condition: () -> Boolean) = runBlocking {
        withTimeout(15_000) {
            while (true) {
                var matched = false
                scenario.onActivity { matched = condition() }
                if (matched) break
                delay(16)
            }
        }
    }

    private class SwapReader(context: Context) : ReaderPageImageView(context) {
        val images get() = children.filterIsInstance<SubsamplingScaleImageView>().toList()
        val deferredPosts = ArrayDeque<Runnable>()
        var capturePosts = false
        var loadCount = 0
            private set

        override fun post(action: Runnable): Boolean {
            if (!capturePosts) return super.post(action)
            deferredPosts.addLast(action)
            return true
        }

        override fun onImageLoaded() {
            super.onImageLoaded()
            loadCount++
        }

        fun runDeferredPost() = deferredPosts.removeFirst().run()

        fun setEnhanced(index: Int, hash: String, width: Int, height: Int) {
            val bitmap = solidBitmap(width, height, Color.RED)
            val source = Buffer()
            try {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, source.outputStream()))
            } finally {
                bitmap.recycle()
            }
            setProcessedSource(File(context.cacheDir, "${index}_$hash.webp"), source)
        }
    }
}

private fun solidBitmap(width: Int, height: Int, color: Int): Bitmap =
    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
