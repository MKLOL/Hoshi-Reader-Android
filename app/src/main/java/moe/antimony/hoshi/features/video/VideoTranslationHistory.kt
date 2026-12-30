package moe.antimony.hoshi.features.video

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import moe.antimony.hoshi.LocalHoshiAppContainer
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import java.io.OutputStream
import java.security.MessageDigest

@Serializable
internal data class VideoTranslationRow(
    val movieID: String, val title: String, val subtitleHash: String, val cueID: String,
    val start: Double, val japanese: String, val translation: String, val model: String,
) {
    fun matches(term: String) = term.isEmpty() || title.contains(term, true) ||
        japanese.contains(term, true) || translation.contains(term, true) || model.contains(term, true)
}

private data class HistoryPage(val lines: List<VideoTranslationRow>, val count: Int, val failed: Int)

/** Keep only one page of matches. The full export streams episode by episode. */
private fun archiveHash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

private fun archiveFingerprint(bytes: ByteArray): String {
    val text = when {
        bytes.size > 1 && bytes[0] == (-1).toByte() && bytes[1] == (-2).toByte() -> bytes.toString(Charsets.UTF_16LE)
        bytes.size > 1 && bytes[0] == (-2).toByte() && bytes[1] == (-1).toByte() -> bytes.toString(Charsets.UTF_16BE)
        else -> runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrElse {
            runCatching { charset("Shift_JIS").newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
                .getOrNull() ?: return archiveHash(bytes)
        }
    }
    return archiveHash(text.replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n').toByteArray())
}

private suspend fun visitTranslations(movies: List<VideoMovie>, export: Boolean = false, visit: (VideoTranslationRow) -> Unit): Int {
    var failed = 0
    for (movie in movies) {
        currentCoroutineContext().ensureActive()
        val source = movie.source ?: continue
        val notes = movie.translation ?: continue
        val lines: List<VideoCue>
        val hash: String
        try {
            lines = VideoSubtitles.read(source, notes)
            hash = if (export) archiveFingerprint(source.readBytes()) else ""
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed++
            continue
        }
        for ((index, cue) in lines.withIndex()) {
            currentCoroutineContext().ensureActive()
            val translation = cue.translation?.takeIf { it.isNotBlank() } ?: continue
            val id = if (export) archiveHash(("$index|" + cue.startMs / 1000.0 + "|" +
                cue.endMs / 1000.0 + "|" + cue.text).toByteArray()) else index.toString()
            visit(VideoTranslationRow(movie.id, movie.title, hash, id, cue.startMs / 1000.0,
                videoCaptionSentence(cue).text, translation, "Imported SRT"))
        }
    }
    return failed
}

internal suspend fun exportVideoTranslations(movies: List<VideoMovie>, stream: OutputStream) {
    stream.bufferedWriter().use { output ->
        output.write("[")
        var first = true
        val failed = visitTranslations(movies, export = true) {
            if (!first) output.write(",\n")
            output.write(Json.encodeToString(it))
            first = false
        }
        output.write("]")
        check(failed == 0)
    }
}

@Composable
internal fun VideoExportButton(label: Int, mime: String, fileName: String, enabled: Boolean = true,
    write: suspend (OutputStream) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) scope.launch {
            saving = true
            error = false
            try {
                withContext(NonCancellable + Dispatchers.IO) {
                    checkNotNull(resolver.openOutputStream(uri, "wt")).use { write(it) }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                error = true
            } finally {
                saving = false
            }
        }
    }
    TextButton(enabled = enabled && !saving, onClick = {
        try { create.launch(fileName) } catch (_: android.content.ActivityNotFoundException) { error = true }
    }) { Text(stringResource(label)) }
    if (error) Text(stringResource(R.string.video_bad_storage), color = MaterialTheme.colorScheme.error)
}

private const val HISTORY_PAGE = 100

@Composable
internal fun VideoTranslationHistory(movies: List<VideoMovie>, close: () -> Unit,
    currentTrack: List<VideoCue>? = null, grammar: VideoGrammar? = null, owner: String? = null,
    onJump: ((Int) -> Unit)? = null) {
    val library = remember { movies.sortedByDescending { it.watchedAtMs } }
    var query by remember { mutableStateOf("") }
    var page by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<HistoryPage?>(null) }
    LaunchedEffect(query, page, currentTrack) {
        result = null
        val term = query.trim()
        val start = page * HISTORY_PAGE
        if (term.isNotEmpty()) delay(250)
        val found = withContext(Dispatchers.IO) {
            val matches = mutableListOf<VideoTranslationRow>()
            var count = 0
            fun accept(row: VideoTranslationRow) {
                if (!row.matches(term)) return
                if (count++ >= start && matches.size < HISTORY_PAGE) matches.add(row)
            }
            val movie = library.singleOrNull()
            val failed = if (movie != null && currentTrack != null) {
                for ((index, cue) in currentTrack.withIndex()) {
                    ensureActive()
                    val translation = cue.translation?.takeIf { it.isNotBlank() } ?: continue
                    accept(VideoTranslationRow(movie.id, movie.title, "", index.toString(), cue.startMs / 1000.0,
                        videoCaptionSentence(cue).text, translation, "Imported SRT"))
                }
                0
            } else visitTranslations(library, visit = ::accept)
            HistoryPage(matches, count, failed)
        }
        withContext(Dispatchers.Main.immediate) { result = found }
    }
    VideoStudyPanel(R.string.video_translations_archive, close) {
        OutlinedTextField(query, { query = it; page = 0 }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            singleLine = true, placeholder = { Text(stringResource(R.string.video_search_lines)) })
        val data = result
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (page > 0) TextButton({ page-- }) { Text(stringResource(R.string.video_previous)) }
            VideoExportButton(R.string.video_export_json, "application/json", "Seiun.json",
                enabled = data != null && data.failed == 0 && (data.count > 0 || query.isNotEmpty())) {
                exportVideoTranslations(library, it)
            }
            if (data != null && (page + 1) * HISTORY_PAGE < data.count) {
                TextButton({ page++ }) { Text(stringResource(R.string.video_next)) }
            }
        }
        if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth()) else {
            if (data.failed > 0) Text(stringResource(R.string.video_history_unavailable, data.failed), Modifier.padding(12.dp))
            if (data.lines.isEmpty()) Text(stringResource(R.string.video_no_results), Modifier.padding(16.dp))
            key(data, owner) {
                // One shared request per visible episode. Neither export nor search loads lessons.
                val scope = rememberCoroutineScope()
                val store = LocalHoshiAppContainer.current.videoGrammar
                val episodes = remember {
                    val ids = data.lines.mapTo(mutableSetOf()) { it.movieID }
                    if (owner == null) emptyMap() else library.filter { it.id in ids }.associate { movie ->
                        movie.id to store.notes(owner, movie, watching = true).stateIn(scope, SharingStarted.WhileSubscribed(5000, 0), null)
                    }
                }
                LazyColumn(contentPadding = PaddingValues(horizontal = 16.dp)) {
                    items(data.lines) { line ->
                        val start = kotlin.math.round(line.start * 1000).toLong()
                        Text(line.title + " · " + videoTime(start), style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary)
                        Text(line.japanese, style = MaterialTheme.typography.titleMedium)
                        moe.antimony.hoshi.features.ai.MarkdownText(markdown = line.translation.replace("\n", "  \n"))
                        val notes = episodes[line.movieID]?.collectAsStateWithLifecycle()?.value ?: grammar
                        VideoGrammarLinks(notes, line.japanese, line.translation)
                        if (onJump != null) TextButton(onClick = { onJump(line.cueID.toInt()) }) {
                            Text(stringResource(R.string.video_jump_here))
                        }
                        HorizontalDivider(Modifier.padding(vertical = 12.dp))
                    }
                }
            }
        }
    }
}
