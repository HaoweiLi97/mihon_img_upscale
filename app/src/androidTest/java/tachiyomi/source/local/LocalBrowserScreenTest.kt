package tachiyomi.source.local

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.Composable
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.browse.BrowseTab
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.util.lang.Hash
import eu.kanade.tachiyomi.util.view.setComposeContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.app.di.appGraph
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.source.local.io.RemoteComicConnection
import tachiyomi.source.local.io.RemoteComicProtocol
import java.io.File

@RunWith(AndroidJUnit4::class)
class LocalBrowserScreenTest {
    @Test
    fun openingFilesFromBrowseShowsTheConfiguredDeviceDirectory() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val storage = context.appGraph.storagePreferences
        val preference = storage.localComicDirectory
        val savedFolders = storage.localBrowserFolders.get()
        val hadSavedFolders = storage.localBrowserFolders.isSet()
        val previousRoot = preference.get()
        val hadRoot = preference.isSet()
        val previousWebDav = storage.localComicWebDav.get()
        val hadWebDav = storage.localComicWebDav.isSet()
        val previousThumbnails = storage.localBrowserThumbnails.get()
        val hadThumbnails = storage.localBrowserThumbnails.isSet()
        val folderName = "Pinned comic directory"
        val remoteParent = "Archive shelf"
        val localParent = listOf("Device archive", "2026", "Shelf A")
        val device = context.stringResource(MR.strings.local_browser_device)
        val webDav = checkNotNull(
            RemoteComicConnection.create(RemoteComicProtocol.WebDav, "http://127.0.0.1:9", "", ""),
        )
        val directory = File(context.cacheDir, "local-gallery-screen-${System.nanoTime()}").apply { mkdirs() }
        try {
            preference.set(Uri.fromFile(directory).toString())
            storage.localBrowserThumbnails.set(false)
            context.appGraph.remoteComicLibrary.save(webDav)
            storage.localBrowserFolders.set(
                setOf(
                    JSONObject()
                        .put("root", "webdav:${webDav.id}")
                        .put("path", JSONArray(listOf(remoteParent, folderName)))
                        .toString(),
                    JSONObject()
                        .put("root", preference.get())
                        .put("path", JSONArray(localParent + folderName))
                        .toString(),
                ),
            )
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.ready = true
                    activity.setComposeContent {
                        Navigator(BrowseScreen)
                    }
                }
                val filesLabel = context.stringResource(MR.strings.local_browser_files)
                withTimeout(10_000) {
                    while (instrumentation.uiAutomation.rootInActiveWindow?.findText(filesLabel)?.activate(AccessibilityNodeInfo.ACTION_CLICK) != true) {
                        delay(100)
                    }
                }
                val emptyMessage = context.stringResource(MR.strings.local_browser_empty)
                withTimeout(10_000) {
                    while (instrumentation.uiAutomation.rootInActiveWindow
                            ?.containsText(emptyMessage) != true
                    ) {
                        delay(100)
                    }
                }
                check(File(directory, folderName).mkdir())
                val nested = File(directory, (localParent + folderName).joinToString("/")).apply { mkdirs() }
                val cover = File(nested, "cover.png")
                val bitmap = Bitmap.createBitmap(32, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.GREEN) }
                try {
                    cover.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally {
                    bitmap.recycle()
                }
                val coverKey = Hash.sha256("${Uri.fromFile(cover)}:${cover.lastModified()}:${cover.length()}")
                val thumbnail = File(context.cacheDir, "local-thumbnails/$coverKey.jpg")
                val refresh = context.stringResource(MR.strings.local_browser_refresh)
                val addFavorite = context.stringResource(MR.strings.local_browser_favorite_folder)
                val favorites = context.stringResource(MR.strings.local_browser_favorite_folders)
                suspend fun action(label: String, action: Int = AccessibilityNodeInfo.ACTION_CLICK) {
                    withTimeout(10_000) {
                        while (instrumentation.uiAutomation.rootInActiveWindow?.findText(label)?.activate(action) != true) {
                            delay(100)
                        }
                    }
                }
                action(refresh)
                action(folderName, AccessibilityNodeInfo.ACTION_LONG_CLICK)
                action(addFavorite)
                action(favorites)
                withTimeout(10_000) {
                    while (instrumentation.uiAutomation.rootInActiveWindow
                            ?.containsText("WebDAV / $remoteParent") != true
                    ) {
                        delay(100)
                    }
                }
                val location = (listOf(device) + localParent).joinToString(" / ")
                storage.localBrowserThumbnails.set(true)
                withTimeout(10_000) {
                    while (thumbnail.length() == 0L ||
                        instrumentation.uiAutomation.rootInActiveWindow?.containsText(location) != true
                    ) {
                        delay(100)
                    }
                }
                action(location)
                withTimeout(10_000) {
                    while (instrumentation.uiAutomation.rootInActiveWindow?.containsText(cover.name) != true) {
                        delay(100)
                    }
                }
                action(favorites)
                val removeFavorite = context.stringResource(MR.strings.local_browser_unfavorite_folder)
                check(instrumentation.uiAutomation.rootInActiveWindow?.containsText(removeFavorite) != true)
                action(location, AccessibilityNodeInfo.ACTION_LONG_CLICK)
                action(removeFavorite)
                withTimeout(10_000) {
                    while (storage.localBrowserFolders.get().size != 2) delay(100)
                }
                instrumentation.waitForIdleSync()
            }
        } finally {
            if (hadRoot) preference.set(previousRoot) else preference.delete()
            if (hadWebDav) storage.localComicWebDav.set(previousWebDav) else storage.localComicWebDav.delete()
            if (hadThumbnails) {
                storage.localBrowserThumbnails.set(previousThumbnails)
            } else {
                storage.localBrowserThumbnails.delete()
            }
            if (hadSavedFolders) storage.localBrowserFolders.set(savedFolders) else storage.localBrowserFolders.delete()
            directory.deleteRecursively()
        }
    }

    private fun AccessibilityNodeInfo.containsText(expected: String): Boolean = findText(expected) != null

    private fun AccessibilityNodeInfo.findText(expected: String): AccessibilityNodeInfo? =
        if (text?.toString() == expected || contentDescription?.toString() == expected) {
            this
        } else {
            (0 until childCount).firstNotNullOfOrNull { getChild(it)?.findText(expected) }
        }

    private fun AccessibilityNodeInfo.activate(action: Int): Boolean =
        performAction(action) || parent?.activate(action) == true

    private data object BrowseScreen : Screen() {
        @Composable
        override fun Content() = BrowseTab.Content()
    }
}
