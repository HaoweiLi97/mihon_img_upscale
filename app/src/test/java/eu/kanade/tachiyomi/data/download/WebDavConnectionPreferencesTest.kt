package eu.kanade.tachiyomi.data.download

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.download.service.CloudSyncStorage
import tachiyomi.domain.download.service.DownloadPreferences

class WebDavConnectionPreferencesTest {

    private val store = object : PreferenceStore by InMemoryPreferenceStore() {
        private val strings = mutableMapOf<String, InMemoryPreference<String>>()
        private val booleans = mutableMapOf<String, InMemoryPreference<Boolean>>()
        private val stringSets = mutableMapOf<String, InMemoryPreference<Set<String>>>()

        override fun getString(key: String, defaultValue: String) =
            strings.getOrPut(key) { InMemoryPreference(key, null, defaultValue) }

        override fun getBoolean(key: String, defaultValue: Boolean) =
            booleans.getOrPut(key) { InMemoryPreference(key, null, defaultValue) }

        override fun getStringSet(key: String, defaultValue: Set<String>) =
            stringSets.getOrPut(key) { InMemoryPreference(key, null, defaultValue) }
    }

    private val preferences = DownloadPreferences(store)

    @Test
    fun `changing the endpoint or account requires a new WebDAV destination`() {
        preferences.saveCloudSyncWebDavConnection("https://first.example/dav", "reader", "password")
        val webDavFolder = preferences.cloudSyncDestination(CloudSyncStorage.WebDav)
        val oneDriveFolder = preferences.cloudSyncDestination(CloudSyncStorage.OneDrive)
        webDavFolder.set("/First library")
        oneDriveFolder.set("/OneDrive library")
        preferences.remoteSyncCategories().set(setOf("5"))

        preferences.saveCloudSyncWebDavConnection("https://second.example/dav", "reader", "password")

        assertEquals("https://second.example/dav", preferences.cloudSyncUrl().get())
        assertTrue(preferences.cloudSyncEnabled().get())
        assertNull(preferences.activeCloudSyncTarget())

        webDavFolder.set("/Second library")
        preferences.saveCloudSyncWebDavConnection("https://second.example/dav", "different-reader", "password")

        assertEquals("different-reader", preferences.cloudSyncUsername().get())
        assertNull(preferences.activeCloudSyncTarget())
        assertEquals("/OneDrive library", oneDriveFolder.get())
        assertEquals(setOf("5"), preferences.remoteSyncCategories().get())
    }

    @Test
    fun `changing the password on the same endpoint preserves the destination`() {
        val url = "https://first.example/dav"
        preferences.saveCloudSyncWebDavConnection(url, "reader", "old password")
        preferences.cloudSyncDestination(CloudSyncStorage.WebDav).set("/Manga")
        val target = checkNotNull(preferences.activeCloudSyncTarget())

        preferences.saveCloudSyncWebDavConnection("$url/", "reader", "new password")

        val updated = checkNotNull(preferences.activeCloudSyncTarget())
        assertEquals(target.id, updated.id)
        assertEquals("/Manga", updated.destination)
        assertEquals("new password", preferences.cloudSyncPassword().get())
    }
}
