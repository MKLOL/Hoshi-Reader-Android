package moe.antimony.hoshi.features.sync.http

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaPackReportInstrumentedTest {
    @get:Rule val compose = createComposeRule()

    @Test fun completedDialogNamesAffectedTitlesEvenAlongsideAnUnrelatedError() {
        val shown = AtomicBoolean()
        val result = HttpSyncResult(
            uploadedBookmarks = 0, uploadedChatEntries = 0, uploadedMetadata = 0,
            downloadedBookmarks = 0, downloadedChatEntries = 0, remoteOnlyBooks = 0,
            errors = listOf("Other error"),
            mangaPacks = MangaPackChanges(
                translations = mapOf("a" to "Volume 2", "b" to "Volume 3"),
                mokuro = mapOf("b" to "Volume 3"),
            ),
            onPacksShown = { shown.set(true) },
        )
        compose.setContent {
            MaterialTheme { HttpSyncStatusDialog(SyncStatus.Done(result), onDismiss = {}, onStop = {}) }
        }
        compose.onNodeWithText("Updated translations for Volume 2, Volume 3", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Updated Mokuro OCR for Volume 3", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Other error", substring = true).assertIsDisplayed()
        compose.onNodeWithText("nothing to sync", substring = true).assertDoesNotExist()
        compose.waitUntil(5_000) { shown.get() }
    }
}
