package moe.antimony.hoshi.navigation

import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.epub.ReadingPositionSession

/** Keep an unchanged reader (including its WebView, zoom and popups) through a foreground check. */
@Composable
internal fun rememberCheckingReaderBookmark(
    bookId: String,
    session: ReadingPositionSession?,
    bookRoot: File?,
    gate: RemoteBookmarkUpdateGate,
    awaitBookmark: suspend () -> Unit,
    reload: () -> Unit,
): State<Boolean> {
    val appContainer = LocalHoshiAppContainer.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val checking = remember(bookId) { mutableStateOf(false) }
    val currentSession by rememberUpdatedState(session)
    val currentRoot by rememberUpdatedState(bookRoot)
    val currentAwait by rememberUpdatedState(awaitBookmark)
    val currentReload by rememberUpdatedState(reload)
    DisposableEffect(lifecycle, bookId) {
        var wasInactive = false
        var foregroundCheck: Job? = null
        var generation = 0L
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    wasInactive = true
                    foregroundCheck?.cancel()
                }
                Lifecycle.Event.ON_RESUME -> if (wasInactive) {
                    wasInactive = false
                    val shown = currentSession
                    val root = currentRoot
                    val playing = gate.isAudiobookPlaying()
                    checking.value = shown != null && !playing
                    val checkGeneration = ++generation
                    foregroundCheck = scope.launch {
                        try {
                            if (shown == null || root == null) return@launch
                            if (playing) appContainer.httpSyncBookmarkScheduler.refreshBeforeOpen(bookId)
                            else currentAwait()
                            // Some writers update the file without a notification to the open view.
                            val moved = appContainer.bookRepository.readingPositions.needsReaderReload(root, shown)
                            if (moved && currentSession === shown && gate.shouldReload(shown.bookId)) currentReload()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            // Reopen through the regular loader, which can recover from a lost
                            // journal or show its load error when storage is still unavailable.
                            Log.w("ReaderBookmark", "Could not verify the resumed position", error)
                            if (shown != null && currentSession === shown && gate.shouldReload(shown.bookId)) currentReload()
                        } finally {
                            if (generation == checkGeneration) checking.value = false
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            foregroundCheck?.cancel()
        }
    }
    return checking
}
