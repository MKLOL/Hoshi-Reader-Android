package moe.antimony.hoshi.features.report

import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise Android's actual Intent, ClipData and installed manifest without opening any images. */
@RunWith(AndroidJUnit4::class)
class ScreenshotReportIntentTest {
    private val image = Uri.parse("content://media/external/images/media/123")
    private val other = Uri.parse("content://media/external/images/media/456")

    private fun share() = Intent(Intent.ACTION_SEND)
        .setType("image/png")
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun stream(uri: Uri = image) = share().putExtra(Intent.EXTRA_STREAM, uri)

    @Test fun acceptsStreamOrClipAndIgnoresCaptions() {
        assertEquals(image, stream().putExtra(Intent.EXTRA_TEXT, "https://example.org/").sharedReportImage())
        val clipOnly = share().setType("image/jpeg").apply { clipData = ClipData.newRawUri(null, image) }
        assertEquals(image, clipOnly.sharedReportImage())
        // The system may mirror EXTRA_STREAM into a ClipData item for the URI grant.
        assertEquals(image, clipOnly.putExtra(Intent.EXTRA_STREAM, image).sharedReportImage())
        assertNull(share().putExtra(Intent.EXTRA_TEXT, image.toString()).sharedReportImage())
    }

    @Test fun rejectsMissingReadAccessHistoryAndUnrelatedActionsOrTypes() {
        assertNull(stream().setFlags(0).sharedReportImage())
        assertNull(stream().setFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION).sharedReportImage())
        assertNull(stream().addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY).sharedReportImage())
        assertNull(stream().setAction(Intent.ACTION_VIEW).sharedReportImage())
        assertNull(stream().setAction(Intent.ACTION_SEND_MULTIPLE).sharedReportImage())
        assertNull(stream().setType("text/plain").sharedReportImage())
        assertNull(stream().setType("video/mp4").sharedReportImage())
        assertNull(stream().setType(null).sharedReportImage())
    }

    @Test fun rejectsMissingMultipleAndConflictingImages() {
        assertNull(share().sharedReportImage())
        assertNull(share().putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(image, other)).sharedReportImage())
        val conflicting = stream().apply { clipData = ClipData.newRawUri(null, other) }
        assertNull(conflicting.sharedReportImage())
        val multiple = stream().apply {
            clipData = ClipData.newRawUri(null, image).apply { addItem(ClipData.Item(other)) }
        }
        assertNull(multiple.sharedReportImage())
        multiple.removeExtra(Intent.EXTRA_STREAM)
        assertNull(multiple.sharedReportImage())
    }

    @Test fun rejectsNonContentEmptyAuthorityAndOwnFileProviderFromEitherSource() {
        for (uri in listOf(
            Uri.parse("file:///tmp/image.png"),
            Uri.parse("https://example.org/image.png"),
            Uri.parse("content:///image.png"),
            Uri.parse("content://${BuildConfig.APPLICATION_ID}.fileprovider/image.png"),
        )) {
            assertNull(stream(uri).sharedReportImage())
            assertNull(share().apply { clipData = ClipData.newRawUri(null, uri) }.sharedReportImage())
        }
    }

    @Suppress("DEPRECATION")
    @Test fun onlyReportActivityHandlesSingleImageSharesAndItDoesNotClaimOtherRoutes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val report = ScreenshotReportActivity::class.java.name
        fun handlers(action: String, type: String) = context.packageManager.queryIntentActivities(
            Intent(action).setType(type).setPackage(context.packageName),
            PackageManager.MATCH_DEFAULT_ONLY,
        ).map { it.activityInfo }

        for (type in listOf("image/png", "image/jpeg")) {
            val matches = handlers(Intent.ACTION_SEND, type)
            assertEquals(listOf(report), matches.map { it.name })
            assertTrue(matches.single().exported)
        }
        for ((action, type) in listOf(
            Intent.ACTION_SEND_MULTIPLE to "image/png",
            Intent.ACTION_SEND to "text/plain",
            Intent.ACTION_SEND to "video/mp4",
            Intent.ACTION_PROCESS_TEXT to "text/plain",
            Intent.ACTION_VIEW to "image/png",
        )) {
            assertFalse(handlers(action, type).any { it.name == report })
        }
    }
}
