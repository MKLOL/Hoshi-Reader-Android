package moe.antimony.hoshi.features.web

import android.app.Application
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.lifecycle.AndroidViewModel
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

private const val HISTORY_LIMIT = 200

@Serializable
internal data class WebPage(val url: String, val title: String) {
    internal fun normalized(): WebPage? {
        val canonical = safeWebUrl(url) ?: return null
        val caption = title.take(300).trimEnd { it.isHighSurrogate() }
            .filterNot(Char::isUnsafeWebCharacter).trim()
        return WebPage(canonical, caption.ifBlank { canonical.substringAfter("://").substringBefore('/') })
    }
}

@Serializable
internal data class WebLibraryState(
    val bookmarks: List<WebPage> = emptyList(),
    val history: List<WebPage> = emptyList(),
    val lookupEnabled: Boolean = true,
    val lookupLinks: Boolean = false,
    /** The page text size the user chose, on top of the system font size. */
    val textZoom: Int = 100,
    @Transient val storageError: Boolean = false,
) {
    val linkLookupActive: Boolean get() = lookupEnabled && lookupLinks
}

private val textZooms = 75..250

/** WebView's text zoom replaces the system font size unless it is counted in. */
internal fun webTextZoom(chosen: Int, fontScale: Float): Int = (chosen.coerceIn(textZooms) * fontScale).roundToInt()

private object WebLibrarySerializer : Serializer<WebLibraryState> {
    override val defaultValue = WebLibraryState()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun readFrom(input: InputStream): WebLibraryState {
        val stored = try {
            json.decodeFromString(WebLibraryState.serializer(), input.bufferedReader().readText())
        } catch (error: SerializationException) {
            throw CorruptionException("Invalid web library", error)
        }
        return stored.copy(
            bookmarks = stored.bookmarks.mapNotNull(WebPage::normalized).distinctBy(WebPage::url),
            history = stored.history.mapNotNull(WebPage::normalized).distinctBy(WebPage::url).take(HISTORY_LIMIT),
            textZoom = stored.textZoom.coerceIn(textZooms),
        )
    }

    override suspend fun writeTo(t: WebLibraryState, output: OutputStream) {
        output.write(json.encodeToString(WebLibraryState.serializer(), t).toByteArray())
    }
}

/**
 * One writer for the entire process. Keep actions ordered even across a quick exit/reopen
 * or a slow initial read, so a pending visit cannot restore a subsequently cleared history.
 */
internal class WebLibraryStore(scope: CoroutineScope, file: () -> File) {
    private val store = DataStoreFactory.create(
        serializer = WebLibrarySerializer,
        corruptionHandler = ReplaceFileCorruptionHandler { WebLibraryState() },
        scope = scope,
        produceFile = file,
    )
    private val changes = Channel<(WebLibraryState) -> WebLibraryState>(Channel.UNLIMITED)
    private val mutable = MutableStateFlow(WebLibraryState())
    val state = mutable.asStateFlow()

    init {
        scope.launch {
            try {
                mutable.value = store.data.first()
            } catch (_: IOException) {
                mutable.update { it.copy(storageError = true) }
            }
            for (change in changes) {
                try {
                    mutable.value = store.updateData { change(it) }
                } catch (_: IOException) {
                    mutable.update { it.copy(storageError = true) }
                }
            }
        }
    }

    /** [replacing] is the address under which the page on screen was recorded before it changed that itself. */
    fun visit(page: WebPage, replacing: String? = null) {
        val valid = page.normalized() ?: return
        changes.trySend { state ->
            val previous = state.history.firstOrNull()?.url?.takeIf { it == replacing }
            val older = state.history.filterNot { it.url == valid.url || it.url == previous }
            state.copy(history = listOf(valid) + older.take(HISTORY_LIMIT - 1))
        }
    }

    fun toggleBookmark(page: WebPage) {
        val valid = page.normalized() ?: return
        changes.trySend { state ->
            val remaining = state.bookmarks.filterNot { it.url == valid.url }
            state.copy(bookmarks = if (remaining.size == state.bookmarks.size) listOf(valid) + remaining else remaining)
        }
    }

    fun removeVisit(url: String) {
        val canonical = safeWebUrl(url) ?: return
        changes.trySend { state -> state.copy(history = state.history.filterNot { it.url == canonical }) }
    }

    fun clearHistory() {
        changes.trySend { it.copy(history = emptyList()) }
    }

    fun setLookupEnabled(enabled: Boolean) {
        changes.trySend { it.copy(lookupEnabled = enabled) }
    }

    fun setTextZoom(percent: Int) {
        changes.trySend { it.copy(textZoom = percent.coerceIn(textZooms)) }
    }

    fun setLookupLinks(enabled: Boolean) {
        changes.trySend { it.copy(lookupLinks = enabled, lookupEnabled = enabled || it.lookupEnabled) }
    }
}

internal class WebLibraryViewModel(application: Application) : AndroidViewModel(application) {
    private val library = sharedLibrary(application)
    val state: StateFlow<WebLibraryState> = library.state

    fun visit(page: WebPage, replacing: String?) = library.visit(page, replacing)
    fun toggleBookmark(page: WebPage) = library.toggleBookmark(page)
    fun removeVisit(url: String) = library.removeVisit(url)
    fun clearHistory() = library.clearHistory()
    fun setLookupEnabled(enabled: Boolean) = library.setLookupEnabled(enabled)
    fun setTextZoom(percent: Int) = library.setTextZoom(percent)
    fun setLookupLinks(enabled: Boolean) = library.setLookupLinks(enabled)

    private companion object {
        private var instance: WebLibraryStore? = null

        @Synchronized
        fun sharedLibrary(app: Application): WebLibraryStore =
            instance ?: WebLibraryStore(CoroutineScope(SupervisorJob() + Dispatchers.IO)) {
                app.noBackupFilesDir.resolve("web-library.json")
            }.also { instance = it }
    }
}
