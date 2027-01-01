package moe.antimony.hoshi.features.report

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.R
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The real app-window capture and form, with synthetic pixels and no service connection. */
@RunWith(AndroidJUnit4::class)
class BugReportInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun label(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private fun awaitPreview() {
        val preview = compose.activity.getString(R.string.report_preview)
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(preview).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(preview).performScrollTo().assertIsDisplayed()
    }

    private fun withScreenshot(block: (android.net.Uri) -> Unit) {
        val context = compose.activity
        val dir = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        val file = File.createTempFile("shared-qa-", ".png", dir)
        try {
            val image = Bitmap.createBitmap(32, 64, Bitmap.Config.ARGB_8888)
            image.eraseColor(android.graphics.Color.BLUE)
            file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
            block(FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file))
        } finally {
            file.delete()
        }
    }

    @Test fun shareDraftUsesOnlyTheChosenLogs() = runBlocking {
        val report = BugReport("test", "device", description = "Note")
        for (draft in listOf(report, report.edit(attachLogs = false))) {
            val intent = reportIntent(compose.activity, draft, "Details")
            assertEquals(draft.reportText + "\n\nDetails", intent.getStringExtra(android.content.Intent.EXTRA_TEXT))
        }
    }

    @Test fun previewMatchesTheSentSnapshotAndOptingOutChangesTheRetry() {
        val sent = mutableListOf<BugReport>()
        supportLog.record(SupportEvent.SYNC_FAILED)
        compose.setContent {
            BugReportForm(true, { sent.add(it); ReportResult.Unconfirmed }, {})
        }
        label(R.string.report_attach_logs).performScrollTo().assertIsOn()
        label(R.string.report_send).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Problem")
        label(R.string.report_preview_logs).performScrollTo().performClick()
        compose.onNodeWithText("SYNC_FAILED", substring = true).assertExists()
        label(R.string.report_send).performScrollTo().performClick()
        val first = compose.runOnIdle { sent.single() }
        compose.onNodeWithText(first.logBlock!!.trimStart()).assertExists()
        supportLog.record(SupportEvent.VIDEO_FAILED)
        label(R.string.report_retry).performScrollTo().performClick()
        compose.runOnIdle { assertSame(first, sent[1]) }
        label(R.string.report_attach_logs).performScrollTo().performClick().assertIsOff()
        label(R.string.report_preview_logs).assertDoesNotExist()
        compose.onNodeWithText("SYNC_FAILED", substring = true).assertDoesNotExist()
        label(R.string.report_send).performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals("Problem", sent[2].reportText)
            assertNotEquals(first.id, sent[2].id)
        }
    }

    @Test fun changingAccountRefreshesAnOpenDraftButKeepsTheNoteAndOptOut() {
        val sent = mutableListOf<BugReport>()
        supportLog.record(SupportEvent.MANGA_OPEN)
        compose.setContent { BugReportForm(true, { sent.add(it); ReportResult.Unconfirmed }, {}) }
        compose.onNode(hasSetTextAction()).performTextInput("Keep this")
        label(R.string.report_attach_logs).performScrollTo().performClick()
        compose.runOnIdle {
            supportLog.connectionChanged()
            supportLog.record(SupportEvent.SYNC_STARTED)
        }
        label(R.string.report_attach_logs).assertIsOff()
        label(R.string.report_send).performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Keep this", sent.single().reportText) }
        label(R.string.report_attach_logs).performScrollTo().performClick()
        label(R.string.report_preview_logs).performScrollTo().performClick()
        compose.onNodeWithText("MANGA_OPEN", substring = true).assertDoesNotExist()
        compose.onNodeWithText("SYNC_STARTED", substring = true).assertExists()
    }

    @Test fun logsNeitherTruncateTheNoteNorSilentlyDropWhenItFillsTheLimit() {
        compose.setContent { BugReportForm(true, { error("No submission requested") }, {}) }
        compose.onNode(hasSetTextAction()).performTextReplacement("a".repeat(MAX_DESCRIPTION))
        label(R.string.report_logs_no_room).performScrollTo().assertIsDisplayed()
        label(R.string.report_send).assertIsNotEnabled()
        label(R.string.report_attach_logs).performScrollTo().performClick()
        label(R.string.report_send).assertIsEnabled()
        label(R.string.report_logs_no_room).assertDoesNotExist()
    }

    @Test fun sharedScreenshotStaysRemovedWhenEditing() = withScreenshot { uri ->
        compose.setContent {
            BugReportForm(true, { error("Unexpected upload") }, {}, sharedScreenshot = uri)
        }
        awaitPreview()
        label(R.string.video_detach).performScrollTo().performClick()
        label(R.string.report_send).assertIsNotEnabled()
        // A share activity has no reader surface to capture, but can choose a replacement.
        label(R.string.report_capture).assertDoesNotExist()
        label(R.string.video_pick_screenshot).assertIsEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Text alone")
        label(R.string.report_send).assertIsEnabled()
        label(R.string.video_detach).assertDoesNotExist()
    }

    @Test fun sharedScreenshotRequiresReviewAndSendsWithoutANote() = withScreenshot { uri ->
        val sent = mutableListOf<BugReport>()
        compose.setContent {
            BugReportForm(true, { sent.add(it); ReportResult.Sent }, {}, sharedScreenshot = uri)
        }
        awaitPreview()
        compose.runOnIdle { assertTrue(sent.isEmpty()) }
        label(R.string.report_screenshot_note).assertExists()
        label(R.string.report_send).performScrollTo().assertIsEnabled().performClick()
        label(R.string.report_copy).assertIsDisplayed()
        val report = compose.runOnIdle { sent.single() }
        assertEquals("", report.description)
        assertTrue(report.reportText.contains("REPORT_OPEN"))
        val jpeg = requireNotNull(report.screenshot)
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        assertEquals(32, decoded.width)
        assertEquals(64, decoded.height)
        assertTrue(android.graphics.Color.blue(decoded.getPixel(16, 32)) > 230)
        decoded.recycle()
    }

    @Test fun captureAppScreenReviewRemoveAndSendOnlyAfterTap() {
        val allowed = mutableStateOf(false)
        val submitted = mutableListOf<BugReport>()
        val receipt = CompletableDeferred<ReportResult>()
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color.Red))
            BugReportForm(available = true, send = {
                submitted.add(it)
                receipt.await()
            }, close = { error("Dismissed during upload") }, canCapture = { allowed.value })
        }
        label(R.string.report_send).assertIsNotEnabled()
        label(R.string.report_capture).performScrollTo().performClick()
        label(R.string.report_capture_blocked).assertIsNotEnabled()
        compose.runOnIdle { allowed.value = true }
        label(R.string.report_capture_now).performClick()
        awaitPreview()
        label(R.string.video_detach).performScrollTo().performClick()
        label(R.string.report_send).assertIsNotEnabled()
        label(R.string.report_capture).performScrollTo().performClick()
        label(R.string.report_capture_now).performClick()
        awaitPreview()
        compose.runOnIdle { assertTrue(submitted.isEmpty()) }
        label(R.string.report_send).performScrollTo().assertIsEnabled().performClick()
        label(R.string.action_done).assertIsNotEnabled()
        label(R.string.report_send).assertIsNotEnabled()
        val report = compose.runOnIdle { submitted.single() }
        val jpeg = requireNotNull(report.screenshot)
        val pixels = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        val center = pixels.getPixel(pixels.width / 2, pixels.height / 2)
        assertTrue(android.graphics.Color.red(center) > 225 && android.graphics.Color.green(center) < 35)
        receipt.complete(ReportResult.Sent)
        compose.onNodeWithText(report.id).assertIsDisplayed()
        label(R.string.report_copy).assertIsEnabled()
        label(R.string.report_send).assertDoesNotExist()
    }

    @Test fun keyboardCaptureOnlyWorksWhileArmed() {
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color.Blue))
            BugReportForm(true, { error("No upload requested") }, {}, canCapture = { true })
        }
        label(R.string.report_capture).performScrollTo().performClick()
        label(R.string.report_capture_now).assertIsDisplayed()
        compose.waitUntil(5_000) { compose.activity.hasWindowFocus() }
        // Dispatch through the window. Calling Activity.dispatchKeyEvent directly
        // skips ViewRoot's unhandled-key listeners.
        val input = InstrumentationRegistry.getInstrumentation().uiAutomation
        val down = android.os.SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val key = KeyEvent(down, android.os.SystemClock.uptimeMillis(), action,
                KeyEvent.KEYCODE_ENTER, 0, KeyEvent.META_CTRL_ON, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
                0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
            assertTrue(input.injectInputEvent(key, true))
        }
        awaitPreview()
        label(R.string.report_capture_now).assertDoesNotExist()
        label(R.string.report_send).assertIsEnabled()
    }

    @Test fun pausedFrameIsOptInAndRetryKeepsIdUntilConflict() {
        val requests = mutableListOf<BugReport>()
        var captures = 0
        compose.setContent {
            BugReportForm(available = true, send = {
                requests.add(it)
                when (requests.size) {
                    1 -> ReportResult.Unconfirmed
                    2 -> ReportResult.Conflict
                    else -> ReportResult.Sent
                }
            }, close = {}, captureFrame = {
                captures++
                Bitmap.createBitmap(100, 50, Bitmap.Config.ARGB_8888)
            })
        }
        compose.runOnIdle { assertEquals(0, captures) }
        label(R.string.video_attach).performScrollTo().performClick()
        awaitPreview()
        label(R.string.report_send).performScrollTo().performClick()
        label(R.string.report_retry).performScrollTo().performClick()
        label(R.string.report_new_id).performScrollTo().performClick()
        label(R.string.report_send).performScrollTo().performClick()
        label(R.string.report_copy).assertIsEnabled()
        compose.runOnIdle {
            assertEquals(1, captures)
            assertEquals(3, requests.size)
            assertEquals(ReportArea.Video, requests.first().area)
            assertEquals(requests[0].id, requests[1].id)
            assertNotEquals(requests[1].id, requests[2].id)
            assertArrayEquals(requests[0].screenshot, requests[2].screenshot)
        }
    }

    @Test fun noBookSyncShowsConnectionHelpAndFallbacks() {
        compose.setContent { BugReportForm(false, { error("No connection") }, {}) }
        compose.onNode(hasSetTextAction()).performTextInput("Test")
        label(R.string.report_setup).performScrollTo().assertIsDisplayed()
        label(R.string.report_send).assertIsNotEnabled()
        label(R.string.video_draft).assertIsEnabled()
        label(R.string.report_github).assertIsEnabled()
    }

    @Test fun selectedImageIsScaledFlattenedAndReencodedAsJpeg() = runBlocking {
        val input = ByteArrayOutputStream()
        val empty = Bitmap.createBitmap(3200, 200, Bitmap.Config.ARGB_8888)
        empty.compress(Bitmap.CompressFormat.PNG, 100, input)
        empty.recycle()
        val bytes = prepareScreenshot(ImageDecoder.createSource(ByteBuffer.wrap(input.toByteArray())))
        assertTrue(bytes.size <= MAX_SCREENSHOT_BYTES)
        val info = BitmapFactory.Options()
        val result = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        assertEquals("image/jpeg", info.outMimeType)
        assertEquals(2560, result.width)
        assertEquals(160, result.height)
        assertEquals(android.graphics.Color.WHITE, result.getPixel(0, 0))
    }
}
