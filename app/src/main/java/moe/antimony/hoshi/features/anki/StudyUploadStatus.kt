package moe.antimony.hoshi.features.anki

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.sui.booksync.StudyConflict
import moe.sui.booksync.StudyPending

/** The displayed words and Retry must refer to the same signed-in library. */
@Composable
internal fun StudyUploadStatus(repository: AnkiRepository, modifier: Modifier = Modifier) {
    val destination by repository.cardDestination.collectAsState(initial = null)
    val account = destination?.account ?: return
    key(account) {
        val state by repository.studyUploads.collectAsState(initial = null)
        val snapshot = state
        if (snapshot != null && snapshot.account == account) {
            StudyUploadRow(
                snapshot, modifier, discard = { repository.discardStudyDuplicate(account, it) },
            ) { repository.retryStudyCards(account) }
        }
    }
}

internal data class StudyUploadState(val account: String?, val pending: StudyPending, val retrying: Boolean)

@Composable
internal fun StudyUploadRow(
    state: StudyUploadState, modifier: Modifier = Modifier, details: Boolean = false,
    discard: (StudyConflict) -> Unit, retry: () -> Unit,
) {
    val pending = state.pending
    if (pending.queued + pending.conflicts + pending.failed == 0) return
    var confirm by remember(state.account) { mutableStateOf<StudyConflict?>(null) }
    confirm?.takeIf { it in pending.heldDuplicates }?.let { item ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.study_discard_title, item.word)) },
            text = {
                Column {
                    if (item.sentence.isNotBlank()) Text(item.sentence, modifier = Modifier.padding(bottom = 12.dp))
                    Text(stringResource(R.string.study_discard_detail))
                }
            },
            confirmButton = {
                TextButton(enabled = !state.retrying, onClick = { confirm = null; discard(item) }) {
                    Text(stringResource(R.string.action_discard), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
    var expanded by remember(state.account) { mutableStateOf(details) }
    Column(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clickable { expanded = !expanded }) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.study_upload_heading), style = MaterialTheme.typography.labelLarge)
                    Icon(if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null)
                }
                Text(stringResource(R.string.study_card_pending, pending.queued, pending.conflicts, pending.failed),
                    style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = retry, enabled = !state.retrying) {
                Text(stringResource(if (state.retrying) R.string.study_upload_retrying else R.string.action_retry))
            }
        }
        if (expanded) Column(
            if (details) Modifier else Modifier.heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
        ) {
            if (pending.queued > 0) Text(stringResource(R.string.study_card_retry_hint), style = MaterialTheme.typography.bodySmall)
            if (pending.conflicts > 0) {
                if (pending.conflictWords.isNotEmpty()) Text(
                    stringResource(R.string.study_upload_duplicate_words, pending.conflictWords.joinToString(" · ")),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                )
                Text(stringResource(R.string.study_card_conflict_hint), style = MaterialTheme.typography.bodySmall)
            }
            if (pending.failed > 0) {
                if (pending.failedWords.isNotEmpty()) Text(
                    stringResource(R.string.study_upload_failed_words, pending.failedWords.joinToString(" · ")),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelLarge,
                )
                Text(stringResource(R.string.study_card_failed_hint), style = MaterialTheme.typography.bodySmall)
            }
            pending.heldDuplicates.forEach { item ->
                TextButton(enabled = !state.retrying, onClick = { confirm = item }) {
                    Column {
                        Text(stringResource(R.string.study_discard_local, item.word))
                        if (item.sentence.isNotBlank()) Text(
                            item.sentence, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}
