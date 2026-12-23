package moe.antimony.hoshi.features.update

import android.content.pm.PackageManager
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.video.StoredVideos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppEditionInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test @Suppress("DEPRECATION")
    fun androidReportsTheEditionOfAnApkFileAndOnlyTheOtherOneMayKeepTheVersionCode() {
        val context = compose.activity
        val flags = PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        val apk = requireNotNull(context.packageManager.getPackageArchiveInfo(context.applicationInfo.sourceDir, flags))
        val version = requireNotNull(apk.versionName)
        assertEquals(AppEdition.installed, apk.edition)
        assertFalse(apk.isUpgradeOf(installed, version))

        requireNotNull(installed.applicationInfo?.metaData).putBoolean(
            "moe.antimony.hoshi.VIDEO_PLAYER", AppEdition.installed == AppEdition.WithoutVideo,
        )
        assertNotEquals(apk.edition, installed.edition)
        assertTrue(apk.isUpgradeOf(installed, version))
        installed.longVersionCode = apk.longVersionCode + 1
        assertFalse(apk.isUpgradeOf(installed, version))
    }

    @Test fun checkboxReportsTheChoiceAndTheWarningNamesWhatStaysOnTheDevice() {
        val context = compose.activity
        val chosen = mutableListOf<AppEdition>()
        var edition by mutableStateOf(AppEdition.WithVideo)
        var videos by mutableStateOf<StoredVideos?>(null)
        var confirmed = 0
        compose.setContent {
            MaterialTheme {
                Column { VideoEditionCheckbox(edition, enabled = true) { chosen += it } }
                videos?.let { LeaveVideosDialog(it, onCancel = { videos = null }) { confirmed++ } }
            }
        }
        val checkbox = compose.onNode(isToggleable())
        checkbox.assertIsOn().performClick()
        compose.runOnIdle {
            assertEquals(listOf(AppEdition.WithoutVideo), chosen)
            edition = AppEdition.WithoutVideo
        }
        checkbox.assertIsOff().performClick()
        compose.runOnIdle {
            assertEquals(AppEdition.WithVideo, chosen.last())
            videos = StoredVideos(3, 2_500_000_000)
        }
        val size = Formatter.formatShortFileSize(context, 2_500_000_000)
        compose.onNodeWithText(context.resources.getQuantityString(R.plurals.about_video_player_leave_message, 3, 3, size)).assertExists()
        compose.onNodeWithText(context.getString(R.string.action_confirm)).performClick()
        compose.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
        compose.runOnIdle {
            assertEquals(1, confirmed)
            assertEquals(null, videos)
        }
    }
}
