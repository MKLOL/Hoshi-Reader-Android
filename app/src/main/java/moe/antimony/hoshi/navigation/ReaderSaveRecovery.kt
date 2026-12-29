package moe.antimony.hoshi.navigation

import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.antimony.hoshi.R
import moe.antimony.hoshi.epub.BookSidecarDataSource
import moe.antimony.hoshi.storage.BookCollectionAccess

/**
 * A disk-full failure can affect the journal, its projection, or statistics. Keep the original
 * action (including its event id and timestamp) across reader disposal. A later successful write
 * to that same file supersedes it. Never replay across a restore or a reused book directory.
 */
internal class ReaderSaveRecovery {
    enum class Kind { Position, Statistics, MangaText, Highlights }
    private data class Key(val root: File, val kind: Kind)
    private class Failed(val bookId: String, val generation: Long, val write: suspend () -> Unit)

    private val mutex = Mutex()
    private val pending = mutableMapOf<Key, Failed>()
    private val failed = MutableStateFlow(false)
    val hasFailures = failed.asStateFlow()

    suspend fun save(root: File, bookId: String, kind: Kind, write: suspend () -> Unit): Boolean =
        BookCollectionAccess.use {
            // Take the lock on the caller's dispatcher so fast successive turns enter
            // in order, even if an IO worker would run a later save first.
            mutex.withLock {
                val key = Key(root, kind)
                try {
                    withContext(Dispatchers.IO) { write() }
                    pending.remove(key)
                    true
                } catch (_: IOException) {
                    pending[key] = Failed(bookId, BookCollectionAccess.generation, write)
                    false
                } finally {
                    failed.value = pending.isNotEmpty()
                }
            }
        }

    suspend fun retry() = BookCollectionAccess.use(Dispatchers.IO) {
        mutex.withLock {
            val items = pending.iterator()
            while (items.hasNext()) {
                val (key, failure) = items.next()
                try {
                    if (failure.generation == BookCollectionAccess.generation && key.root.isDirectory) {
                        val metadata = BookSidecarDataSource().loadMetadata(key.root) ?: continue
                        if (metadata.id == failure.bookId) failure.write()
                    }
                    items.remove()
                } catch (_: IOException) {
                    // Keep the notice and this exact action for another attempt.
                }
            }
            failed.value = pending.isNotEmpty()
        }
    }
}

@Composable
internal fun ReaderSaveNotice(recovery: ReaderSaveRecovery, onRecovered: () -> Unit) {
    LaunchedEffect(recovery) {
        recovery.hasFailures.drop(1).collect { pending -> if (!pending) onRecovered() }
    }
    val failed by recovery.hasFailures.collectAsStateWithLifecycle()
    if (!failed) return
    val scope = rememberCoroutineScope()
    // One automatic attempt for transient failures. Persistent disk errors must not spin.
    LaunchedEffect(recovery) {
        delay(2_000)
        recovery.retry()
    }
    Popup(alignment = Alignment.BottomCenter) {
        Snackbar(
            modifier = Modifier.navigationBarsPadding().padding(12.dp),
            action = {
                TextButton(onClick = { scope.launch { recovery.retry() } }) {
                    Text(stringResource(R.string.action_retry))
                }
            },
        ) { Text(stringResource(R.string.reader_save_failed)) }
    }
}
