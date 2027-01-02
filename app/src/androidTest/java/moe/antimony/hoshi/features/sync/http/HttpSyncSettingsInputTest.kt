package moe.antimony.hoshi.features.sync.http

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HttpSyncSettingsInputTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun hostedSignInOffersOnlyCredentialsUntilConnectedAndHidesTheToken() {
        val settings = mutableStateOf(HttpSyncSettings())
        var attempts = 0
        compose.setContent {
            MaterialTheme {
                BookSyncAccountScreen(
                    settings.value, SyncStatus.Idle,
                    onLogin = { name, input ->
                        assertEquals("reader", name)
                        assertEquals(" existing input ", input)
                        if (++attempts == 1) throw BookSyncLoginFailure(moe.antimony.hoshi.R.string.http_sync_login_invalid)
                        settings.value = HttpSyncSettings(username = name, bearerToken = "private-value")
                    },
                    onDisconnect = { settings.value = HttpSyncSettings() },
                    onSync = {}, onStop = {}, onCustom = {}, onClose = {},
                )
            }
        }
        compose.onNodeWithText("Base URL").assertDoesNotExist()
        compose.onNodeWithText("Bearer token").assertDoesNotExist()
        compose.onNodeWithText("Username").performTextReplacement("reader")
        compose.onNodeWithText("Sign in").assertIsNotEnabled()
        compose.onNodeWithText("Password").performTextReplacement(" existing input ")
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        compose.onNodeWithText("Check your username", substring = true).assertExists()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        compose.onNodeWithText("Signed in as reader").assertExists()
        compose.onNodeWithText("Password").assertDoesNotExist()
        compose.onNodeWithText("private-value", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Sync now").assertIsEnabled()
        compose.onNodeWithText("Sign out on this device").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(2, attempts) }
    }

    @Test
    fun androidPasswordProviderMatchesTheBrowserForJapaneseAndEmoji() {
        assertEquals("iTicdhHkqKPXpO3QH6zjnXD9/kfCYXB7TBB+8EkJEu4=", BookSyncLogin.derive("SeiunReader", " あ🍊 "))
        assertEquals("ofIb32Ku7Y7PrKmRfSPtXFRDQnKTQ5h6/qRNQLRUqMA=", BookSyncLogin.tokenProof("SeiunReader", " あ🍊 "))
    }

    @Test
    fun editedCredentialsStayLocalUntilOneExplicitAction() {
        val persisted = mutableStateOf(HttpSyncSettings(baseUrl = "https://old.test", bearerToken = "old"))
        val edits = mutableListOf<Pair<String, String>>()
        var submitted: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                HttpSyncSettingsContent(
                    settings = persisted.value,
                    status = SyncStatus.Idle,
                    onSave = { url, token -> edits += url to token },
                    onSync = { url, token -> submitted = url to token },
                    onStop = {},
                )
            }
        }
        compose.onNodeWithText("Base URL").performTextReplacement("https://new.test")
        compose.onNodeWithText("Sync now").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0, edits.size) }
        compose.onNodeWithText("Bearer token").performTextReplacement("new-token")
        compose.runOnIdle { assertEquals(emptyList<Pair<String, String>>(), edits) }
        compose.onNodeWithText("Base URL").assertTextContains("https://new.test")
        compose.onNodeWithText("Sync now").performClick()
        compose.runOnIdle {
            assertEquals("https://new.test" to "new-token", submitted)
            assertEquals(0, edits.size)
        }
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle {
            assertEquals(listOf("https://new.test" to "new-token"), edits)
            persisted.value = persisted.value.copy(baseUrl = "https://new.test", bearerToken = "new-token")
        }
        compose.onNodeWithText("Bearer token").performTextReplacement("")
        compose.onNodeWithText("Sync now").assertIsNotEnabled()
        compose.onNodeWithText("Save").performClick()
        compose.runOnIdle { assertEquals("https://new.test" to "", edits.last()) }
    }

    /** Going back used to drop a pasted token without a word, and sync kept using the old one. */
    @Test
    fun leavingWithAnUnsavedChangeAsksFirst() {
        val stored = HttpSyncSettings(baseUrl = "https://old.test", bearerToken = "old")
        val saved = mutableListOf<Pair<String, String>>()
        var closed = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                HttpSyncSettingsScreen(
                    settings = stored, status = SyncStatus.Idle, onSave = { url, token -> saved += url to token },
                    onSync = { _, _ -> }, onStop = {}, onClose = { closed++ },
                )
            }
        }
        val back = compose.onNodeWithContentDescription("Back")
        back.performClick()
        compose.runOnIdle { assertEquals("nothing changed, nothing to ask", 1, closed) }

        compose.onNodeWithText("Bearer token").performTextReplacement("new-token")
        // A changed font size or theme rebuilds the screen, and must not drop the text either.
        restoration.emulateSavedInstanceStateRestore()
        back.performClick()
        compose.onNodeWithText("Save your changes?").assertExists()
        compose.onNode(hasText("new-token", substring = true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, closed) }
        compose.onNodeWithText("Discard").performClick()
        compose.runOnIdle {
            assertEquals(2, closed)
            assertEquals(0, saved.size)
        }

        Espresso.pressBack()
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).performClick()
        compose.runOnIdle {
            assertEquals(3, closed)
            assertEquals(listOf("https://old.test" to "new-token"), saved)
        }
        // What cannot be used is not saved from here either. Tapping outside goes on editing.
        compose.onNodeWithText("Base URL").performTextReplacement("https://old.test:not a port")
        compose.onNodeWithText("Bearer token").performTextReplacement("other")
        back.performClick()
        compose.onNode(hasText("Save") and hasAnyAncestor(isDialog())).assertIsNotEnabled()
        Espresso.pressBack()
        compose.onNodeWithText("Save your changes?").assertDoesNotExist()
        compose.runOnIdle { assertEquals(3, closed) }
    }

    @Test
    fun aRunningSyncCanBeStoppedAndAnIdleOneOffersNoStop() {
        val status = mutableStateOf<SyncStatus>(SyncStatus.Running())
        var stops = 0
        compose.setContent {
            MaterialTheme {
                HttpSyncSettingsContent(
                    settings = HttpSyncSettings(baseUrl = "https://sync.test", bearerToken = "token"),
                    status = status.value,
                    onSave = { _, _ -> },
                    onSync = { _, _ -> },
                    onStop = { stops++ },
                )
            }
        }
        compose.onNodeWithText("Stop sync").performClick()
        compose.runOnIdle {
            assertEquals(1, stops)
            status.value = SyncStatus.Failed(null, moe.antimony.hoshi.R.string.http_sync_no_network)
        }
        compose.onNodeWithText("Stop sync").assertDoesNotExist()
        compose.onNodeWithText("No network", substring = true).assertExists()
        compose.onNodeWithText("Sync now").assertIsEnabled()
    }

    @Test
    fun theBooksSyncDialogOffersStopOnlyWhileASyncRuns() {
        val status = mutableStateOf<SyncStatus>(SyncStatus.Running())
        var stops = 0
        var dismissals = 0
        compose.setContent {
            MaterialTheme {
                HttpSyncStatusDialog(status = status.value, onDismiss = { dismissals++ }, onStop = { stops++ })
            }
        }
        compose.onNodeWithText("Stop sync").performClick()
        compose.runOnIdle {
            assertEquals(1, stops)
            assertEquals(0, dismissals)
            status.value = SyncStatus.Idle
        }
        compose.onNodeWithText("Stop sync").assertDoesNotExist()
        compose.onNodeWithText("Done").performClick()
        compose.runOnIdle { assertEquals(1, dismissals) }
    }
}
