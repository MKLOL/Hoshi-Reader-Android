package moe.antimony.hoshi.features.bookshelf

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import moe.antimony.hoshi.epub.BookEntry
import moe.antimony.hoshi.epub.BookMetadata
import moe.antimony.hoshi.epub.MOKURO_SIDECAR_FILE
import moe.antimony.hoshi.features.sync.SyncSettings
import org.junit.rules.TemporaryFolder
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.width
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BookPretranslationBadgeTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun longPressShowsLocalOcrAndTranslationDetails() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val entry = BookEntry(temporary.newFolder(), BookMetadata("id", "My manga", lastAccess = 0.0))
        entry.root.resolve(MOKURO_SIDECAR_FILE).writeText("""{"pages":[]}""")
        val menu = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(140.dp)) {
                    BookGridCell(
                        entry, 0.0, null, false, MainShellLayoutSpec.forWidthDp(400),
                        isSelecting = false, isSelected = false, enabled = true,
                        onOpen = { error("Long press should not open the book") },
                        onToggleSelected = {}, onLongPress = { menu.value = true },
                    )
                    BookContextMenu(
                        entry, emptyList(), null, hideMove = true, expanded = menu.value,
                        sasayakiEnabled = false, onDismiss = { menu.value = false },
                        onMoveBook = { _, _ -> }, onMatchSasayaki = {}, onMarkReadCandidate = {},
                        onRenameCandidate = {}, onDeleteCandidate = {}, syncSettings = SyncSettings(),
                        onSyncBook = { _, _ -> },
                    )
                }
            }
        }

        compose.onNodeWithText(entry.displayTitle).performTouchInput { longClick() }
        compose.onNodeWithText(context.getString(R.string.book_update_info)).performClick()
        val ocr = context.getString(R.string.book_update_ocr)
        compose.waitUntil(5_000) { compose.onAllNodesWithText(ocr).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(ocr).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.book_update_original)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.book_update_unavailable)).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.action_done)).performClick()
        compose.onNodeWithText(ocr).assertDoesNotExist()
    }

    @Test
    fun translatedCoverShowsAccessibleBadgeAndRefreshRemovesIt() {
        val hasTranslations = mutableStateOf(false)
        val description = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.bookshelf_pretranslated)
        compose.setContent {
            MaterialTheme {
                BookCoverCard(
                    coverSource = null,
                    hasPretranslations = hasTranslations.value,
                    modifier = Modifier.width(140.dp),
                )
            }
        }

        compose.onNodeWithContentDescription(description).assertDoesNotExist()
        compose.runOnIdle { hasTranslations.value = true }
        compose.onNodeWithContentDescription(description).assertIsDisplayed()
        compose.runOnIdle { hasTranslations.value = false }
        compose.onNodeWithContentDescription(description).assertDoesNotExist()
    }
}
