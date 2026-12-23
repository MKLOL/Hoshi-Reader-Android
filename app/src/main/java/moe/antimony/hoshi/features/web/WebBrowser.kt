package moe.antimony.hoshi.features.web

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.dictionary.openPopupExternalLink
import okhttp3.HttpUrl.Companion.toHttpUrl

@Composable
internal fun WebBrowser(
    modifier: Modifier,
    onOpenReader: (String) -> Unit,
    onNavigateUp: () -> Unit,
    fullScreen: Boolean,
    onFullScreenChange: (Boolean) -> Unit,
    library: WebLibraryViewModel = viewModel(),
    session: WebSession = viewModel(),
) {
    val app = LocalHoshiAppContainer.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val focus = LocalFocusManager.current
    val stored by library.state.collectAsStateWithLifecycle()
    val page = session.page
    var browser by remember { mutableStateOf<WebView?>(null) }
    var lostRenderer by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<WebPanel?>(null) }
    var clear by remember { mutableStateOf(false) }
    var reader by remember { mutableStateOf<BrowserPage?>(null) }
    var download by remember { mutableStateOf<BrowserPage?>(null) }
    var savingBook by remember { mutableStateOf(false) }
    var savingArchive by remember { mutableStateOf(false) }
    val saving = savingBook || savingArchive

    fun message(@StringRes id: Int) {
        snackbar.currentSnackbarData?.dismiss()
        scope.launch { snackbar.showSnackbar(resources.getString(id)) }
    }
    fun offerBrowser(@StringRes reason: Int, url: String?) {
        snackbar.currentSnackbarData?.dismiss()
        scope.launch {
            val result = snackbar.showSnackbar(
                resources.getString(reason),
                actionLabel = url?.let { resources.getString(R.string.web_open_browser) },
                duration = SnackbarDuration.Long,
            )
            // java.net.URI, which the opener uses, refuses characters that a page's address may have.
            if (result == SnackbarResult.ActionPerformed) url?.toHttpUrl()?.toUri()?.let {
                context.openPopupExternalLink(it.toString())
            }
        }
    }
    fun notify(notice: WebNotice) {
        when (notice) {
            WebNotice.Blocked -> message(R.string.web_blocked)
            WebNotice.Failed -> message(R.string.web_failed)
            is WebNotice.Download -> offerBrowser(R.string.web_download_unsupported, notice.url)
            is WebNotice.Upload -> offerBrowser(R.string.web_upload_unsupported, notice.url)
        }
    }
    val downloadArchive = rememberWebArchiveDownload(browser, page, { savingArchive = it }) { success ->
        message(if (success) R.string.web_archive_saved else R.string.web_archive_failed)
    }
    fun isCurrent(selected: BrowserPage) = selected.document == page?.document && selected.url == page.url &&
        page.ready && !lostRenderer
    fun saveBook(selected: BrowserPage, open: Boolean) {
        val view = browser
        if (view == null || !isCurrent(selected)) {
            message(R.string.web_reader_failed)
            return
        }
        savingBook = true
        scope.launch {
            val id = try {
                openWebReader(view, app, selected.url, selected.title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message((e as? WebArticleException)?.reason ?: R.string.web_reader_failed)
                return@launch
            } finally {
                savingBook = false
            }
            if (open) {
                onOpenReader(id)
            } else {
                snackbar.currentSnackbarData?.dismiss()
                val result = snackbar.showSnackbar(
                    resources.getString(R.string.web_book_saved), actionLabel = resources.getString(R.string.action_open),
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) onOpenReader(id)
            }
        }
    }
    fun navigate(text: String) {
        val target = webAddress(text)
        if (target == null) {
            message(R.string.web_invalid)
            return
        }
        focus.clearFocus()
        panel = null
        editing = false
        lostRenderer = false
        session.open(target, browser)
    }
    fun back() {
        when {
            panel != null -> panel = null
            editing -> editing = false
            fullScreen -> onFullScreenChange(false)
            session.uncover() -> browser?.stopLoading()
            browser?.canGoBack() == true -> browser?.goBack()
            else -> session.home()
        }
    }
    fun toggleLookup() {
        library.setLookupEnabled(!stored.lookupEnabled)
        message(when {
            stored.lookupEnabled -> R.string.web_lookup_stopped
            stored.lookupLinks -> R.string.web_lookup_links_on
            else -> R.string.web_lookup_started
        })
    }
    fun toggleLinks() {
        library.setLookupLinks(!stored.linkLookupActive)
        message(if (stored.linkLookupActive) R.string.web_lookup_links_off else R.string.web_lookup_links_on)
    }
    fun bookmark(entry: WebPage) {
        val removing = stored.bookmarks.any { it.url == entry.url }
        library.toggleBookmark(entry)
        message(if (removing) R.string.web_bookmark_removed else R.string.web_bookmark_added)
    }

    BackHandler(page != null || panel != null) { if (!saving) back() }
    LaunchedEffect(stored.storageError) {
        if (stored.storageError) message(R.string.web_storage_error)
    }
    // If a link or redirect leaves this site, show the new address.
    val host = page?.url?.webHost()
    val fullScreenHost = remember(fullScreen) { host }
    LaunchedEffect(fullScreen, host) {
        if (fullScreen && (host == null || host != fullScreenHost)) onFullScreenChange(false)
    }
    val insets = if (fullScreen) WindowInsets.safeDrawing
        else WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
    Box(modifier.windowInsetsPadding(insets).imePadding()) {
        if (page == null) {
            WebHome(stored, ::navigate, ::toggleLookup, ::bookmark, library::removeVisit, { clear = true }, onNavigateUp, ::toggleLinks)
        } else {
            Column(Modifier.fillMaxSize()) {
                if (!fullScreen) WebToolbar(
                    page = page, editing = editing, lookup = stored.lookupEnabled,
                    zoom = stored.textZoom, onZoom = library::setTextZoom,
                    bookmarked = stored.bookmarks.any { it.url == page.url },
                    onBack = ::back, onEdit = { editing = true }, onSubmit = ::navigate,
                    onLookup = ::toggleLookup, onReader = { reader = page },
                    lookupLinks = stored.linkLookupActive, onToggleLinks = ::toggleLinks, onDownload = { download = page },
                    onFullScreen = { focus.clearFocus(); onFullScreenChange(true) },
                    onForward = { browser?.goForward() }, onReload = { navigate(page.url) },
                    onHome = { session.home() }, onBookmark = { bookmark(page.entry()) },
                    onPanel = { panel = it }, onCopy = {
                        context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                            ClipData.newPlainText(page.title, page.url)
                        )
                        if (Build.VERSION.SDK_INT < 33) message(R.string.web_copied)
                    },
                )
                // Touching the page ends editing. A link would otherwise open under the old address,
                // and lookup would stay off.
                Box(Modifier.fillMaxWidth().weight(1f).pointerInput(editing) {
                    if (editing) awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        editing = false
                        focus.clearFocus()
                    }
                }) {
                    if (!lostRenderer) {
                        val token = remember { WebSession.Owner() }
                        val textZoom = webTextZoom(stored.textZoom, resources.configuration.fontScale)
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    // With the default, wrapping its content, a WebView tells the page that
                                    // the screen has no height, and everything sized in vh collapses.
                                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                                    browser = this
                                    session.attach(this, token, library::visit, ::notify) {
                                        lostRenderer = true
                                        browser = null
                                    }
                                }
                            },
                            // A WebView can draw outside its bounds for a moment, over the toolbar.
                            modifier = Modifier.fillMaxSize().clipToBounds(),
                            onRelease = { view ->
                                if (browser === view) {
                                    browser = null
                                    session.detach(view, token)
                                } else view.destroy()
                            },
                            update = { view ->
                                if (view.settings.textZoom != textZoom) view.settings.textZoom = textZoom
                            },
                        )
                        val attached = browser
                        if (attached != null) LifecycleResumeEffect(attached) {
                            attached.onResume()
                            onPauseOrDispose { if (browser === attached) attached.onPause() }
                        }
                        WebLookupLayer(
                            webView = browser, enabled = stored.lookupEnabled && page.ready &&
                                !editing && panel == null && !saving && reader == null && download == null,
                            lookupLinks = stored.linkLookupActive,
                            documentKey = page.document, title = page.title.ifBlank { page.url.webHost() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    if (page.error || lostRenderer) {
                        Surface(Modifier.fillMaxSize()) {
                            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically)) {
                                Icon(Icons.Rounded.PublicOff, null)
                                Text(stringResource(R.string.web_failed))
                                Button(onClick = { navigate(page.url) }) { Text(stringResource(R.string.action_retry)) }
                            }
                        }
                    } else if (!page.ready) {
                        Surface(Modifier.fillMaxSize()) {
                            Box {
                                LinearProgressIndicator(progress = { page.progress / 100f },
                                    modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth())
                            }
                        }
                    }
                }
            }
        }
        if (fullScreen && page != null) {
            SmallFloatingActionButton(
                onClick = { onFullScreenChange(false) },
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
                shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Icon(Icons.Rounded.FullscreenExit, stringResource(R.string.web_exit_fullscreen))
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
    }
    panel?.let { section ->
        WebSavedSheet(section, stored, { panel = null }, ::navigate, ::bookmark, library::removeVisit, { clear = true })
    }
    if (clear) {
        AlertDialog(
            onDismissRequest = { clear = false },
            title = { Text(stringResource(R.string.web_clear_title)) },
            text = { Text(stringResource(R.string.web_clear_body)) },
            confirmButton = { TextButton(onClick = {
                clear = false
                panel = null
                session.home()
                library.clearHistory()
            }) { Text(stringResource(R.string.web_clear_history)) } },
            dismissButton = { TextButton(onClick = { clear = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    download?.let { selected ->
        WebDownloadDialog(
            onBook = { download = null; saveBook(selected, open = false) },
            onArchive = {
                download = null
                if (isCurrent(selected)) downloadArchive() else message(R.string.web_archive_failed)
            },
            dismiss = { download = null },
        )
    }
    reader?.let { selected ->
        AlertDialog(
            onDismissRequest = { reader = null },
            title = { Text(stringResource(R.string.web_reader)) },
            text = { Text(stringResource(R.string.web_reader_prompt)) },
            confirmButton = { TextButton(onClick = {
                reader = null
                saveBook(selected, open = true)
            }) { Text(stringResource(R.string.web_save_read)) } },
            dismissButton = { TextButton(onClick = { reader = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
    if (saving) {
        AlertDialog(
            onDismissRequest = {}, confirmButton = {},
            text = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(Modifier.size(24.dp))
                    Text(stringResource(if (savingArchive) R.string.web_archive_working else R.string.web_reader_working))
                }
            },
        )
    }
}
