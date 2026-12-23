package moe.antimony.hoshi.features.web

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.bookshelf.ExtraBackButton

internal fun String.webHost() = substringAfter("://").substringBefore('/')

internal enum class WebPanel(@param:StringRes val label: Int) {
    Bookmarks(R.string.web_bookmarks), History(R.string.web_history),
}

/** An address the user has not changed follows the page, so it never names a site they have left. */
internal fun addressToShow(typed: String, shown: String, current: String): String = if (typed == shown) current else typed

@Composable
private fun AddressBar(value: String, submit: (String) -> Unit, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    var input by remember { mutableStateOf(TextFieldValue(value, selection = TextRange(0, value.length))) }
    var shown by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        val address = addressToShow(input.text, shown, value)
        if (address != input.text) input = TextFieldValue(address, selection = TextRange(0, address.length))
        shown = value
    }
    if (value.isNotEmpty()) LaunchedEffect(Unit) { focus.requestFocus() }
    val hint = stringResource(R.string.web_address)
    OutlinedTextField(
        value = input, onValueChange = { if (it.text.length <= 8192) input = it },
        modifier = modifier.focusRequester(focus),
        placeholder = { Text(hint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        singleLine = true,
        shape = RoundedCornerShape(26.dp),
        leadingIcon = {
            if (input.text.isEmpty()) Icon(Icons.Rounded.Search, null)
            else IconButton(onClick = { input = TextFieldValue(); focus.requestFocus() }) {
                Icon(Icons.Rounded.Close, stringResource(R.string.action_clear))
            }
        },
        trailingIcon = {
            if (input.text.isNotBlank()) IconButton(onClick = { submit(input.text) }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, stringResource(R.string.web_go))
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, keyboardType = KeyboardType.Uri,
            autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onGo = { submit(input.text) }),
    )
}

@Composable
internal fun WebToolbar(
    page: BrowserPage, editing: Boolean, lookup: Boolean, bookmarked: Boolean,
    zoom: Int, onZoom: (Int) -> Unit,
    onBack: () -> Unit, onEdit: () -> Unit, onSubmit: (String) -> Unit,
    onLookup: () -> Unit, onReader: () -> Unit, onForward: () -> Unit, onReload: () -> Unit,
    onHome: () -> Unit, onBookmark: () -> Unit, onPanel: (WebPanel) -> Unit, onCopy: () -> Unit,
    onFullScreen: () -> Unit,
    lookupLinks: Boolean, onToggleLinks: () -> Unit, onDownload: () -> Unit,
) = BoxWithConstraints(Modifier.fillMaxWidth()) {
    val showFullScreenButton = maxWidth >= 380.dp
    var menu by remember(page.document) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
        }
        if (editing) {
            AddressBar(page.url, onSubmit, Modifier.weight(1f))
            return@Row
        }
        val editLabel = stringResource(R.string.web_edit)
        Surface(onClick = onEdit, modifier = Modifier.weight(1f).semantics { contentDescription = editLabel }, shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Box(Modifier.heightIn(min = 44.dp).padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                Text(page.url.webHost(), maxLines = 1, overflow = TextOverflow.StartEllipsis,
                    style = MaterialTheme.typography.bodyMedium)
            }
        }
        IconToggleButton(checked = lookup, onCheckedChange = { onLookup() }) {
            Icon(Icons.Rounded.Translate, stringResource(R.string.web_lookup),
                tint = if (lookup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
        }
        IconButton(onClick = onReader, enabled = page.ready) {
            Icon(Icons.AutoMirrored.Rounded.MenuBook, stringResource(R.string.web_reader))
        }
        if (showFullScreenButton) {
            IconButton(onClick = onFullScreen, enabled = page.ready) {
                Icon(Icons.Rounded.Fullscreen, stringResource(R.string.web_fullscreen))
            }
        }
        Box {
            IconButton(onClick = { menu = true }) {
                Icon(Icons.Rounded.MoreVert, stringResource(R.string.web_menu))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                @Composable fun entry(@StringRes textId: Int, icon: ImageVector, enabled: Boolean = true, action: () -> Unit) {
                    DropdownMenuItem(
                        text = { Text(stringResource(textId)) }, leadingIcon = { Icon(icon, null) },
                        enabled = enabled, onClick = { menu = false; action() },
                    )
                }
                if (!showFullScreenButton) {
                    entry(R.string.web_fullscreen, Icons.Rounded.Fullscreen, page.ready, onFullScreen)
                }
                entry(R.string.web_download, Icons.Rounded.Download, page.ready, onDownload)
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.web_lookup_links)) },
                    leadingIcon = { Icon(Icons.Rounded.LinkOff, null) },
                    trailingIcon = { Switch(checked = lookupLinks, onCheckedChange = null) },
                    onClick = { menu = false; onToggleLinks() },
                )
                entry(if (bookmarked) R.string.web_bookmark_remove else R.string.web_bookmark_add,
                    if (bookmarked) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder, page.ready, onBookmark)
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { onZoom(zoom - 25) }, enabled = zoom > 75) {
                        Icon(Icons.Rounded.TextDecrease, stringResource(R.string.web_smaller))
                    }
                    TextButton(onClick = { onZoom(100) }) {
                        Text(stringResource(R.string.card_percent_format, zoom))
                    }
                    IconButton(onClick = { onZoom(zoom + 25) }, enabled = zoom < 250) {
                        Icon(Icons.Rounded.TextIncrease, stringResource(R.string.web_larger))
                    }
                }
                entry(R.string.web_forward, Icons.AutoMirrored.Rounded.ArrowForward, page.canForward, onForward)
                entry(R.string.web_reload, Icons.Rounded.Refresh, action = onReload)
                entry(R.string.web_copy, Icons.Rounded.Link, action = onCopy)
                HorizontalDivider()
                entry(R.string.web_bookmarks, Icons.Rounded.Bookmarks) { onPanel(WebPanel.Bookmarks) }
                entry(R.string.web_history, Icons.Rounded.History) { onPanel(WebPanel.History) }
                entry(R.string.web_home, Icons.Rounded.Home, action = onHome)
            }
        }
    }
}

@Composable
internal fun WebDownloadDialog(onBook: () -> Unit, onArchive: () -> Unit, dismiss: () -> Unit) {
    @Composable fun option(icon: ImageVector, @StringRes title: Int, @StringRes detail: Int, click: () -> Unit) {
        Surface(
            onClick = click, shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(title), style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(detail), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.web_download)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                option(Icons.AutoMirrored.Rounded.MenuBook, R.string.web_download_book, R.string.web_download_book_detail, onBook)
                option(Icons.Rounded.FileDownload, R.string.web_download_archive, R.string.web_download_archive_detail, onArchive)
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
internal fun WebHome(
    state: WebLibraryState, open: (String) -> Unit, lookup: () -> Unit,
    bookmark: (WebPage) -> Unit, remove: (String) -> Unit, clear: () -> Unit,
    onNavigateUp: () -> Unit,
    onToggleLinks: () -> Unit,
) {
    var panel by remember { mutableStateOf(WebPanel.Bookmarks) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ExtraBackButton(onNavigateUp)
                        Text(stringResource(R.string.main_tab_web), fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.headlineMedium)
                    }
                    Spacer(Modifier.height(16.dp))
                    AddressBar("", open, Modifier.fillMaxWidth())
                    Text(stringResource(R.string.web_search_hint),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 20.dp))
                    Surface(onClick = lookup, shape = RoundedCornerShape(22.dp),
                        color = if (state.lookupEnabled) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainer) {
                        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Icon(Icons.Rounded.Translate, null)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.web_lookup), style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(if (state.lookupEnabled) R.string.web_lookup_on else R.string.web_lookup_off),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(state.lookupEnabled, null)
                        }
                    }
                    if (state.lookupEnabled) {
                        Row(Modifier.fillMaxWidth().clickable(onClick = onToggleLinks).padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Icon(Icons.Rounded.LinkOff, null)
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.web_lookup_links), style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(R.string.web_lookup_links_detail), style = MaterialTheme.typography.bodySmall)
                            }
                            Switch(state.lookupLinks, null)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    WebPanel.entries.forEach { section ->
                        FilterChip(selected = section == panel, onClick = { panel = section },
                            label = { Text(stringResource(section.label)) })
                    }
                }
            }
            savedItems(panel, state, open, bookmark, remove, clear)
            if (panel == WebPanel.Bookmarks && state.bookmarks.isEmpty()) {
                item {
                    Text(stringResource(R.string.web_try), style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp))
                    listOf(
                        R.string.web_aozora to "https://www.aozora.gr.jp/",
                        R.string.web_wikipedia to "https://ja.wikipedia.org/",
                    ).forEach { (title, url) ->
                        ListItem(
                            headlineContent = { Text(stringResource(title)) },
                            leadingContent = { Icon(Icons.Rounded.Public, null) },
                            trailingContent = { Icon(Icons.AutoMirrored.Rounded.ArrowForward, null) },
                            modifier = Modifier.clickable { open(url) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WebSavedSheet(
    panel: WebPanel, state: WebLibraryState, dismiss: () -> Unit, open: (String) -> Unit,
    bookmark: (WebPage) -> Unit, remove: (String) -> Unit, clear: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = dismiss) {
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                Text(stringResource(panel.label), style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
            }
            savedItems(panel, state, open, bookmark, remove, clear)
        }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.savedItems(
    panel: WebPanel, state: WebLibraryState, open: (String) -> Unit,
    bookmark: (WebPage) -> Unit, remove: (String) -> Unit, clear: () -> Unit,
) {
    val bookmarks = panel == WebPanel.Bookmarks
    val entries = if (bookmarks) state.bookmarks else state.history
    if (entries.isEmpty()) {
        item {
            Text(stringResource(if (bookmarks) R.string.web_empty_bookmarks else R.string.web_empty_history),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp))
        }
    } else if (!bookmarks) {
        item { TextButton(onClick = clear, modifier = Modifier.padding(horizontal = 8.dp)) {
            Text(stringResource(R.string.web_clear_history))
        } }
    }
    items(entries, key = { it.url }) { item ->
        ListItem(
            modifier = Modifier.clickable { open(item.url) },
            headlineContent = { Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(item.url.webHost(), maxLines = 1, overflow = TextOverflow.StartEllipsis) },
            leadingContent = { Icon(if (bookmarks) Icons.Rounded.Bookmark else Icons.Rounded.History, null) },
            trailingContent = {
                IconButton(onClick = { if (bookmarks) bookmark(item) else remove(item.url) }) {
                    Icon(if (bookmarks) Icons.Rounded.BookmarkRemove else Icons.Rounded.Close,
                        stringResource(if (bookmarks) R.string.web_bookmark_remove else R.string.web_history_remove))
                }
            },
        )
    }
}
