package moe.antimony.hoshi.features.report

import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import moe.antimony.hoshi.BuildConfig
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.reader.usesDarkInterface
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme

/** A separate share target keeps the reader and any report already being edited intact. */
class ScreenshotReportActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A restored launch must not reattach a removed image or reopen an already sent report.
        if (savedInstanceState != null) {
            finish()
            return
        }
        val image = intent.sharedReportImage()
        if (image == null || checkUriPermission(image, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, R.string.report_image_failed, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val container = (application as HoshiApplication).appContainer
        setContent {
            val settings by container.readerSettingsRepository.settings.collectAsStateWithLifecycle(initialValue = null)
            val systemDark = isSystemInDarkTheme()
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                HoshiReaderTheme(
                    darkTheme = settings?.usesDarkInterface(systemDark) ?: systemDark,
                    eInkMode = settings?.eInkMode ?: false,
                ) {
                    BugReportDialog(close = ::finish, sharedScreenshot = image)
                }
            }
        }
    }
}

/** Never import accompanying captions, links or extra images into a private report. */
internal fun Intent.sharedReportImage(): Uri? {
    if (action != Intent.ACTION_SEND || type?.startsWith("image/") != true ||
        flags and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0 ||
        flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return null
    return try {
        val stream = IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
        if (hasExtra(Intent.EXTRA_STREAM) && stream == null) return null
        val clip = clipData
        if (clip != null && clip.itemCount != 1) return null
        val item = clip?.getItemAt(0)?.uri
        if (stream != null && item != null && item != stream) return null
        val image = stream ?: item ?: return null
        val authority = image.authority?.substringAfterLast('@')
        image.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT && !authority.isNullOrBlank() &&
            authority != BuildConfig.APPLICATION_ID + ".fileprovider" }
    } catch (_: RuntimeException) {
        // Malformed parcel from another app.
        null
    }
}
