package moe.antimony.hoshi.features.update

import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.video.StoredVideos

@Composable
internal fun VideoEditionCheckbox(edition: AppEdition, enabled: Boolean, onChoose: (AppEdition) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = edition == AppEdition.WithVideo,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = { onChoose(AppEdition.of(it)) },
            )
            .padding(vertical = 8.dp),
    ) {
        Checkbox(checked = edition == AppEdition.WithVideo, onCheckedChange = null, enabled = enabled)
        Column(Modifier.padding(start = 12.dp)) {
            Text(stringResource(R.string.about_video_player), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.about_video_player_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun LeaveVideosDialog(videos: StoredVideos, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val size = Formatter.formatShortFileSize(LocalContext.current, videos.bytes)
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.about_video_player_leave_title)) },
        text = { Text(pluralStringResource(R.plurals.about_video_player_leave_message, videos.count, videos.count, size)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.action_confirm)) } },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Names the edition only when installing it would switch, so ordinary updates read as before. */
@StringRes
internal fun updateAvailableMessage(edition: AppEdition, installed: AppEdition = AppEdition.installed): Int = when {
    edition == installed -> R.string.update_available_message_format
    edition == AppEdition.WithVideo -> R.string.update_available_with_video_format
    else -> R.string.update_available_without_video_format
}
