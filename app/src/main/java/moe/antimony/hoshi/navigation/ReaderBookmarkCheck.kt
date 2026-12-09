package moe.antimony.hoshi.navigation

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.sync.http.HttpSyncBookmarkScheduler

/** Only an explicit offline choice allows an unchecked saved page to start a new reading session. */
internal class ReaderBookmarkCheck(
    private val pull: suspend () -> Deferred<Boolean>,
    private val waitMillis: Long = HttpSyncBookmarkScheduler.REFRESH_BEFORE_OPEN_TIMEOUT_MS,
) {
    enum class Choice { SavedPage, Retry }
    class Prompt(val waiting: Boolean, private val choice: CompletableDeferred<Choice>) {
        fun choose(value: Choice) { choice.complete(value) }
    }

    private val checks = Mutex()
    private val current = MutableStateFlow<Prompt?>(null)
    val prompt = current.asStateFlow()

    suspend fun awaitBookmark() = checks.withLock {
        try {
            while (true) {
                val request = pull()
                val result = withTimeoutOrNull(waitMillis) { request.await() }
                if (result == true) return@withLock
                val choice = CompletableDeferred<Choice>()
                if (result == null) {
                    current.value = Prompt(waiting = true, choice)
                    // A slow connection can still open the verified page without another tap.
                    val ready = select {
                        request.onAwait { it }
                        choice.onAwait { it == Choice.SavedPage }
                    }
                    if (ready) return@withLock
                }
                current.value = Prompt(waiting = false, choice)
                if (choice.await() == Choice.SavedPage) return@withLock
                current.value = null
            }
        } finally {
            current.value = null
        }
    }
}

@Composable
internal fun rememberReaderBookmarkCheck(
    bookId: String,
    scheduler: HttpSyncBookmarkScheduler,
    onClose: () -> Unit = {},
): ReaderBookmarkCheck {
    val check = remember(bookId, scheduler) { ReaderBookmarkCheck({ scheduler.readerBookmarkPull(bookId) }) }
    val prompt by check.prompt.collectAsState()
    prompt?.let { shown ->
        AlertDialog(
            onDismissRequest = onClose,
            title = { Text(stringResource(if (shown.waiting) R.string.bookmark_check_waiting else R.string.bookmark_check_failed)) },
            text = { Text(stringResource(R.string.bookmark_check_explanation)) },
            confirmButton = {
                if (!shown.waiting) TextButton(onClick = { shown.choose(ReaderBookmarkCheck.Choice.Retry) }) {
                    Text(stringResource(R.string.action_retry))
                }
            },
            dismissButton = {
                TextButton(onClick = { shown.choose(ReaderBookmarkCheck.Choice.SavedPage) }) {
                    Text(stringResource(R.string.bookmark_use_saved_page))
                }
            },
        )
    }
    return check
}
