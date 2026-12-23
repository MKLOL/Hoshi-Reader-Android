package moe.antimony.hoshi.features.sync.http

import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import moe.antimony.hoshi.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaPackReportInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun completedDialogNamesAffectedTitlesEvenAlongsideAnUnrelatedError() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val shown = AtomicBoolean()
        val result = HttpSyncResult(
            uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
            downloadedBookmarks = 0, downloadedChatEntries = 0,
            errors = listOf("Other error"),
            mangaPacks = MangaPackChanges(
                translations = mapOf("a" to "Volume 2", "b" to "Volume 3"),
                mokuro = mapOf("b" to "Volume 3"),
                epubTranslations = mapOf("c" to "My novel"),
            ),
            onPacksShown = { shown.set(true) },
        )
        compose.setContent {
            MaterialTheme { HttpSyncStatusDialog(SyncStatus.Done(result), onDismiss = {}, onStop = {}) }
        }
        for ((label, titles) in listOf(
            R.string.http_sync_pack_titles to "Volume 2, Volume 3",
            R.string.http_sync_epub_pack_titles to "My novel",
            R.string.http_sync_mokuro_titles to "Volume 3",
        )) {
            compose.onNodeWithText(context.getString(label, titles), substring = true).assertIsDisplayed()
        }
        compose.onNodeWithText("Other error", substring = true).assertIsDisplayed()
        compose.onNodeWithText("nothing to sync", substring = true).assertDoesNotExist()
        compose.waitUntil(5_000) { shown.get() }
    }

    @Test fun aBookTheServerCannotDeliverYetIsNotCalledNothingToSync() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val result = HttpSyncResult(
            uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
            downloadedBookmarks = 0, downloadedChatEntries = 0,
            errors = emptyList(), unavailableBooks = setOf("elsewhere"),
        )
        compose.setContent {
            MaterialTheme { HttpSyncStatusDialog(SyncStatus.Done(result), onDismiss = {}, onStop = {}) }
        }
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.http_sync_unavailable_books, 1, 1)).assertIsDisplayed()
        compose.onNodeWithText("nothing to sync", substring = true).assertDoesNotExist()
    }
}
