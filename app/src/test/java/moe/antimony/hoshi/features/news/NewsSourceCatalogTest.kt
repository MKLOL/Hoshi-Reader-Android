package moe.antimony.hoshi.features.news

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewsSourceCatalogTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun addsOnlyPublicHttpsFeedsAndRetainsTheUrlAndEnabledStateOfAnOlderSubscription() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { File(files.root, "news.preferences_pb") }
            val settings = NewsSettingsRepository(store)
            val legacy = NewsSourceCatalog.customRss("Local paper", "http://paper.example.org/feed")
            store.edit { it[stringPreferencesKey("customSources")] = Json.encodeToString(listOf(legacy)) }
            settings.setSourceEnabled(legacy.id, false)

            assertNull(settings.addCustomRss("Another feed", "http://another.example.org/news"))
            assertNull(settings.addCustomRss("Local feed", "https://localhost/feed"))
            val url = "https://another.example.org/news?edition=us"
            val added = settings.addCustomRss("Another feed", "  $url  ")
            assertEquals(NewsListing.Rss(url), added?.listing)
            val reloaded = NewsSettingsRepository(store).current()
            assertEquals(listOf(legacy, added), reloaded.customSources)
            assertFalse(reloaded.isEnabled(legacy))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun publisherHintsComeOnlyFromTheRegisteredHostname() {
        assertEquals(NewsSourceCatalog.sharedLink, NewsSourceCatalog.sourceForUrl("https://example.org/news.web.nhk/"))
        assertEquals(NewsSourceCatalog.nhkEasy, NewsSourceCatalog.sourceForUrl("https://news.web.nhk/news/easy/"))
    }

    @Test
    fun defaultSourcesIncludeCurrentEasyNewsAndLeaveTheArchiveOptional() {
        val settings = NewsSettings()
        assertTrue(settings.isEnabled(NewsSourceCatalog.nhkEasier))
        assertTrue(settings.isEnabled(NewsSourceCatalog.slowCommunication))
        assertFalse(settings.isEnabled(NewsSourceCatalog.watanoc))
    }

    @Test
    fun explicitSourceChoicesSurviveTheDefaultChanges() {
        val settings = NewsSettings(
            enabledSourceIds = setOf(NewsSourceCatalog.WATANOC_ID),
            disabledSourceIds = setOf(NewsSourceCatalog.NHK_EASIER_ID, NewsSourceCatalog.SLOW_COMMUNICATION_ID),
        )
        assertTrue(settings.isEnabled(NewsSourceCatalog.watanoc))
        assertFalse(settings.isEnabled(NewsSourceCatalog.nhkEasier))
        assertFalse(settings.isEnabled(NewsSourceCatalog.slowCommunication))
    }
}
