package moe.antimony.hoshi.features.video

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.HoshiAppContainer
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.*
import moe.antimony.hoshi.features.dictionary.LookupPopupAssets
import moe.antimony.hoshi.features.dictionary.LookupPopupHtml
import moe.antimony.hoshi.features.dictionary.currentDictionaryStyles

private const val PREVIEW_ORIGIN = "https://preview.seiun.invalid/"

@SuppressLint("SetJavaScriptEnabled")
private fun previewView(context: Context, ready: (WebView) -> Unit) = WebView(context).apply {
    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    settings.javaScriptEnabled = true
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.blockNetworkLoads = true
    settings.mediaPlaybackRequiresUserGesture = true
    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
        override fun onPageFinished(view: WebView, url: String) = ready(view)
    }
}

/** Use the popup's own Yomitan renderer and mining payload, without a native bridge or media requests. */
internal suspend fun videoWordPayload(context: Context, chosen: VideoWordHit, settings: AnkiSettings): String {
    val script = withContext(Dispatchers.IO) {
        val entry = LookupPopupHtml.entryJsonString(chosen.hit)
        val css = LookupPopupHtml.dictionaryStylesJson(currentDictionaryStyles())
        """
            (() => {
                ${LookupPopupAssets.load(context).popupJs}
                const entry = $entry;
                window.lookupEntries = [entry];
                window.dictionaryStyles = $css;
                window.embedMedia = ${settings.embedMedia};
                window.useAnkiConnect = ${settings.backendKind == AnkiBackendKind.AnkiConnect};
                window.compactGlossariesAnki = ${settings.compactGlossaries};
                const item = miningPayload(entry.expression, entry.reading, entry.frequencies,
                    entry.pitches, entry.rules, entry.matched, 0, "");
                const summary = document.createElement('div');
                summary.innerHTML = item.glossaryFirst || item.glossary;
                summary.querySelectorAll('rt,rp,img,style,script,i').forEach(n => n.remove());
                item.summary = summary.textContent.trim().slice(0,300);
                return item;
            })()
        """.trimIndent()
    }
    return withContext(Dispatchers.Main.immediate) {
        val result = CompletableDeferred<String>()
        val view = previewView(context) {
            if (!result.isCompleted) it.evaluateJavascript(script) { json -> result.complete(json ?: "null") }
        }
        try {
            view.loadDataWithBaseURL(PREVIEW_ORIGIN, "<!doctype html><html></html>", "text/html", "UTF-8", null)
            withTimeoutOrNull(8_000) { result.await() } ?: error("Dictionary rendering timed out")
        } finally {
            result.cancel()
            view.stopLoading()
            view.destroy()
        }
    }
}

internal data class CardRequest(
    val subtitle: SavedSubtitle,
    val movie: VideoMovie?,
    val offset: Int? = null,
    val row: VocabularyRow? = null,
    val existing: VideoMark? = null,
)

private data class Preview(val mark: VideoMark, val raw: String, val record: String, val html: String)

private suspend fun preparePreview(
    request: CardRequest, context: Context, container: HoshiAppContainer, settings: AnkiSettings,
): Preview? = withContext(Dispatchers.IO) {
    val subtitle = request.subtitle
    val sentence = videoCaptionSentence(subtitle.cue)
    val text = sentence.text
    val existing = request.existing
    val raw: String
    val mark: VideoMark
    if (existing != null) {
        raw = container.videoSavedStudy.payload(existing)
        mark = existing
    } else {
        val hit = videoWordHit(text, request.offset, request.row,
            container.dictionarySettingsRepository.settings.first(), sentence.ruby, container.dictionaryRepository::lookup)
            ?: return@withContext null
        raw = videoWordPayload(context, hit, settings)
        val meaning = hit.hit.term.glossaries.take(4).firstNotNullOfOrNull { it.glossary.shortGloss() }
            ?: Json.parseToJsonElement(raw).jsonObject["summary"]?.jsonPrimitive?.content.orEmpty()
        mark = VideoMark(subtitle, SavedWord(hit.hit.term.expression, hit.hit.term.reading,
            hit.hit.matched, hit.offset, meaning))
    }
    val payload = AnkiMiningPayload.fromJson(raw)
    val word = checkNotNull(mark.word)
    val media = try {
        request.movie?.let { subtitle.picture(context, it) }?.let(::studyFrame)
    } catch (_: java.io.IOException) { null } catch (_: RuntimeException) { null }
    val note = studyNote(payload, AnkiMiningContext(text, sentenceOffset = word.offset),
        settings, subtitle.videoFields(word), media, null, null, preview = true)
    val html = context.assets.open("study.html").bufferedReader().use { it.readText() }
        .replaceFirst("<head>", """<head><meta name="seiun-mode" content="preview">""")
    Preview(mark, raw, Json.encodeToString(note), html)
}

@Composable
internal fun VideoCardPreview(request: CardRequest, close: () -> Unit) {
    val container = LocalHoshiAppContainer.current
    val destination by remember(container) { container.videoDestinations() }.collectAsStateWithLifecycle(initialValue = null)
    key(request, destination) { CardDialog(request, destination, close) }
}

@Composable
private fun CardDialog(request: CardRequest, target: VideoDestination?, close: () -> Unit) {
    val context = LocalContext.current
    val container = LocalHoshiAppContainer.current
    val store = container.videoSavedStudy
    val index by store.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var preview by remember(request) { mutableStateOf<Preview?>(null) }
    var error by remember(request) { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf(true) }
    var ready by remember { mutableStateOf<WebView?>(null) }
    var rendered by remember { mutableStateOf(false) }
    LaunchedEffect(request) {
        if (target == null) return@LaunchedEffect
        try {
            preview = preparePreview(request, context, container, target.settings)
            if (preview == null) error = R.string.video_caption_no_match
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = R.string.video_preview_failed }
    }
    LaunchedEffect(ready, answer) {
        val view = ready ?: return@LaunchedEffect
        val record = preview?.record ?: return@LaunchedEffect
        rendered = false
        val drawn = CompletableDeferred<String>()
        view.evaluateJavascript("""
            (() => {
                window.seiunPreviewState = 0;
                window.previewStudyCard($record, $answer).then(
                    () => window.seiunPreviewState = 1, () => window.seiunPreviewState = -1);
                return true;
            })()
        """.trimIndent()) { drawn.complete(it ?: "null") }
        val success = withTimeoutOrNull(8_000L) {
            if (drawn.await() != "true") return@withTimeoutOrNull false
            while (isActive) {
                val result = CompletableDeferred<String>()
                view.evaluateJavascript("window.seiunPreviewState") { result.complete(it ?: "null") }
                when (result.await()) {
                    "1" -> return@withTimeoutOrNull true
                    "0" -> delay(60L)
                    else -> return@withTimeoutOrNull false
                }
            }
            false
        }
        if (success == true) rendered = true else error = R.string.video_preview_failed
    }
    Dialog(onDismissRequest = { if (!saving) close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(10.dp).widthIn(max = 620.dp).fillMaxWidth().fillMaxHeight(.94f)
            .testTag("video-card-preview"), shape = MaterialTheme.shapes.extraLarge) {
            Column {
                val card = preview
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.video_card_preview), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton({ answer = !answer }, enabled = rendered) {
                        Text(stringResource(when {
                            !answer -> R.string.video_back_of_card
                            target?.account?.useBookSync == true -> R.string.video_default_front
                            else -> R.string.video_front
                        }))
                    }
                    TextButton(close, enabled = !saving) { Text(stringResource(R.string.action_done)) }
                }
                if (target?.account?.useBookSync == false) {
                    Text(stringResource(R.string.video_preview_anki), Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    if (card != null) AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            previewView(ctx) { ready = it }.apply {
                                loadDataWithBaseURL(PREVIEW_ORIGIN, card.html, "text/html", "UTF-8", null)
                            }
                        },
                        onRelease = { ready = null; it.stopLoading(); it.destroy() },
                    )
                    if (error != null) Surface {
                        Column(Modifier.padding(18.dp)) {
                            request.row?.let { row ->
                                Text(row.surface, style = MaterialTheme.typography.titleLarge)
                                row.reading?.let { Text(it) }
                                row.meaning?.let { Text(it) }
                            }
                            Text(stringResource(checkNotNull(error)), color = MaterialTheme.colorScheme.error)
                        }
                    } else if (!rendered) CircularProgressIndicator()
                }
                val queued = card?.let { item -> index?.items?.firstOrNull { it.sameChoice(item.mark) } }
                val repair = queued?.takeIf { !it.subtitle.canExport && request.subtitle.canExport }
                if (card != null && (request.existing == null || !request.existing.subtitle.canExport)) {
                    val issue = when {
                        request.subtitle.range == null -> R.string.video_card_timing
                        !request.subtitle.hasAudio -> R.string.video_card_audio
                        else -> null
                    }
                    if (issue != null) Text(stringResource(issue), Modifier.padding(horizontal = 16.dp))
                    Button(onClick = {
                        saving = true
                        scope.launch {
                            try {
                                val saved = if (repair != null) store.repair(repair, request.subtitle) else
                                    store.add(card.mark.copy(destination = checkNotNull(target).key), card.raw)
                                if (saved) close() else error = R.string.video_bad_storage
                            } catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { error = R.string.video_bad_storage }
                            finally { saving = false }
                        }
                    }, enabled = rendered && !saving && issue == null && index != null &&
                        (repair != null || queued == null && request.existing == null && target?.account?.needsChoice == false),
                        modifier = Modifier.padding(10.dp).fillMaxWidth().testTag("video-queue-card")) {
                        Text(stringResource(when {
                            repair != null -> R.string.video_update_clip
                            queued != null -> R.string.video_queued
                            target == null || target.account.needsChoice -> R.string.study_card_choose
                            target.account.useBookSync -> R.string.video_queue_sync
                            else -> R.string.video_queue_anki
                        }))
                    }
                }
            }
        }
    }
}
