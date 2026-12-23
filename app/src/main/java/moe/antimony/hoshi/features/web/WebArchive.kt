package moe.antimony.hoshi.features.web

import android.content.ContentResolver
import android.webkit.WebView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.antimony.hoshi.storage.PickedDocument
import moe.antimony.hoshi.storage.UserDocument
import moe.antimony.hoshi.storage.replaceContent

/** Capture before leaving for the system picker. Its result must never export a later navigation. */
@Composable
internal fun rememberWebArchiveDownload(
    view: WebView?,
    page: BrowserPage?,
    onBusy: (Boolean) -> Unit,
    onResult: (Boolean) -> Unit,
): () -> Unit {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val currentView by rememberUpdatedState(view)
    val currentPage by rememberUpdatedState(page)
    // Only the random private cache filename crosses Activity recreation, never a page or WebView.
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("multipart/related")) { uri ->
        val name = pending ?: return@rememberLauncherForActivityResult
        pending = null
        onBusy(true)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val file = File(app.cacheDir, name)
                if (uri == null) {
                    finishWebArchive(file, null)
                } else {
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                    finishWebArchive(file, PickedDocument(app.contentResolver, uri))
                    onResult(true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                onResult(false)
            } finally {
                onBusy(false)
            }
        }
    }
    return {
        if (view == null || page == null || !page.ready) {
            onResult(false)
        } else if (pending == null) {
            onBusy(true)
            scope.launch {
                var staging: File? = null
                var launched = false
                try {
                    val file = withContext(Dispatchers.IO) { File(app.cacheDir, "web-" + UUID.randomUUID() + ".mht") }
                    staging = file
                    captureWebArchive(view, page, file) {
                        currentView === view && currentPage?.document == page.document &&
                            currentPage?.url == page.url && currentPage?.ready == true
                    }
                    pending = file.name
                    picker.launch(webArchiveFilename(page))
                    launched = true // The picker result owns cleanup now.
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onResult(false)
                } finally {
                    if (!launched) {
                        pending = null
                        staging?.let { finishWebArchive(it, null) }
                        onBusy(false)
                    }
                }
            }
        }
    }
}

internal fun webArchiveFilename(page: BrowserPage): String {
    val title = page.title.takeUnless { it.startsWith("https://", ignoreCase = true) }.orEmpty()
        .filterNot { it.isUnsafeWebCharacter() || it in "\\/:*?\"<>|" }
        .take(72).trimEnd { it.isHighSurrogate() }.trim { it.isWhitespace() || it == '.' }
    return title.ifEmpty { page.url.webHost().replace(':', '_').take(72) } + ".mht"
}

internal suspend fun captureWebArchive(
    view: WebView,
    page: BrowserPage,
    file: File,
    isCurrent: () -> Boolean,
) = withContext(Dispatchers.Main.immediate) {
    fun validate() {
        check(page.ready && isCurrent() && safeWebUrl(view.url.orEmpty()) == page.url)
    }
    validate()
    val path = withTimeoutOrNull(30_000) {
        suspendCancellableCoroutine<String?> { continuation ->
            view.saveWebArchive(file.absolutePath, false) { saved ->
                if (continuation.isActive) continuation.resume(saved)
                // Chromium cannot cancel an in-flight save. Clean up even a late callback.
                else Dispatchers.IO.dispatch(EmptyCoroutineContext) { file.delete() }
            }
        }
    }
    check(path == file.absolutePath && withContext(Dispatchers.IO) { file.length() > 0 })
    validate()
}

/** A null destination means the user cancelled. Finish an approved write even if the screen closes. */
internal suspend fun finishWebArchive(file: File, destination: UserDocument?) {
    withContext(NonCancellable + Dispatchers.IO) {
        try {
            if (destination != null) {
                val length = file.length()
                check(length > 0)
                // A page saved over a longer one must not carry the end of that page along.
                destination.replaceContent { output ->
                    file.inputStream().use { input -> check(input.copyTo(output) == length) }
                }
            }
        } finally {
            file.delete()
        }
    }
}
