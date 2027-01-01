package moe.antimony.hoshi.features.report

import android.media.MediaMetadataRetriever
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import moe.antimony.hoshi.R
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Both system picker results are injected locally. No device library access or actual submission. */
@RunWith(AndroidJUnit4::class)
class ReportVideoInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun label(id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private fun waitFor(id: Int) {
        val text = compose.activity.getString(id)
        compose.waitUntil(120_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun metadata(file: File, key: Int): String? {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.absolutePath)
            return reader.extractMetadata(key)
        } finally {
            reader.release()
        }
    }

    @Test fun previewRemoveRetryAndReceiptUseTheSamePrivateVideo() {
        val context = compose.activity
        val source = File(context.cacheDir, "qa/01-h264.mp4")
        assumeTrue("Seed cache/qa/01-h264.mp4 for the video report gate", source.length() > 0)
        val dir = File(context.cacheDir, "diagnostics-exports").apply { mkdirs() }
        val picked = File.createTempFile("qa-report-", ".mp4", dir)
        val prepared = File(context.cacheDir, "report-videos")
        val previous = prepared.listFiles().orEmpty().toSet()
        fun outputs() = prepared.listFiles().orEmpty().filterNot { it in previous }
        try {
            source.copyTo(picked, overwrite = true)
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", picked)
            val sent = mutableListOf<BugReport>()
            val contracts = mutableListOf<ActivityResultContract<*, *>>()
            val registry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                    options: ActivityOptionsCompat?) {
                    contracts.add(contract)
                    @Suppress("UNCHECKED_CAST")
                    dispatchResult(requestCode, uri as O)
                }
            }
            val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    BugReportForm(true, {
                        sent.add(it)
                        if (sent.size == 1) ReportResult.Unconfirmed else ReportResult.Sent
                    }, {})
                }
            }
            label(R.string.report_video_photos).performScrollTo().performClick()
            waitFor(R.string.report_video_remove)
            label(R.string.report_video_photos).assertDoesNotExist()
            label(R.string.report_video_files).assertDoesNotExist()
            assertTrue(contracts.single() is PickVisualMedia)
            val clip = outputs().single()
            assertTrue(clip.length() in 1..REGULAR_VIDEO_LIMIT)
            assertEquals("video/mp4", metadata(clip, MediaMetadataRetriever.METADATA_KEY_MIMETYPE))
            assertNull(metadata(clip, MediaMetadataRetriever.METADATA_KEY_LOCATION))
            assertEquals(metadata(source, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO),
                metadata(clip, MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
            label(R.string.report_video_preview).performScrollTo().performClick()
            label(R.string.action_close).performClick()
            label(R.string.report_video_remove).performScrollTo().performClick()
            assertFalse(clip.exists())
            label(R.string.report_send).assertIsNotEnabled()
            label(R.string.report_video_files).performScrollTo().performClick()
            waitFor(R.string.report_video_remove)
            assertTrue(contracts.last() is OpenDocument)
            val second = outputs().single()
            assertEquals(source.length(), picked.length())
            picked.delete() // Emulate the original document no longer being available.
            label(R.string.report_send).performScrollTo().performClick()
            label(R.string.action_cancel).performClick()
            compose.runOnIdle { assertTrue(sent.isEmpty()) }
            label(R.string.report_send).performScrollTo().performClick()
            label(R.string.report_video_send).performClick()
            label(R.string.report_retry).performScrollTo().performClick()
            assertTrue(second.isFile)
            label(R.string.report_video_send).performClick()
            label(R.string.report_copy).assertIsEnabled()
            assertEquals(2, sent.size)
            assertEquals(second, sent.first().video?.file)
            assertNull(sent.first().screenshot)
            assertSame(sent.first(), sent.last())
            assertTrue(sent.first().reportText.contains("REPORT_OPEN"))
            assertFalse(second.exists())
        } finally {
            picked.delete()
        }
    }
}
