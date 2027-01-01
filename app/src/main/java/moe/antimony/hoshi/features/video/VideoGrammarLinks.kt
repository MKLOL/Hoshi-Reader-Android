package moe.antimony.hoshi.features.video

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.MarkdownText
import moe.antimony.hoshi.features.reader.sentence.SentenceText
import moe.antimony.hoshi.features.reader.sentence.withJapaneseGlyphs
import moe.antimony.hoshi.features.sync.http.httpSyncCacheIdentity

@Composable
internal fun rememberVideoGrammar(movie: VideoMovie, owner: String?, showingStudy: Boolean): VideoGrammar? {
    if (owner == null || movie.source == null || movie.translation == null) return null
    val repository = LocalHoshiAppContainer.current.videoGrammar
    // Changing tracks or accounts must also clear the old dialog before the next file is read.
    return key(owner, movie.source, movie.translation) {
        rememberGrammar(showingStudy, prefetch = true) { repository.notes(owner, movie, watching = true) }
    }
}

@Composable
internal fun rememberMangaGrammar(syncId: String?, showingTranslation: Boolean): VideoGrammar? {
    if (syncId == null) return null
    val container = LocalHoshiAppContainer.current
    val owner by remember(container) {
        container.httpSyncSettingsRepository.settings.map {
            if (it.isConfigured) httpSyncCacheIdentity(it.baseUrl, it.bearerToken) else null
        }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = null)
    val account = owner ?: return null
    return key(account, syncId) {
        rememberGrammar(showingTranslation, prefetch = false) {
            container.videoGrammar.manga(account, syncId, watching = true)
        }
    }
}

/** Keep the resolved volume/episode across taps. Opening Study after a miss retries in place. */
@Composable
private fun rememberGrammar(showing: Boolean, prefetch: Boolean, load: () -> Flow<VideoGrammar>): VideoGrammar? {
    val open by rememberUpdatedState(showing)
    return produceState<VideoGrammar?>(null) {
        if (prefetch) load().collect { value = it }
        if (value == null) snapshotFlow { open }.filter { it }.collect {
            if (value == null) load().collect { value = it }
        }
    }.value
}

@Composable
internal fun VideoGrammarLinks(grammar: VideoGrammar?, japanese: String, translation: String) {
    if (grammar == null || translation.isBlank()) return
    key(grammar.scope, japanese, translation) {
        val links by produceState(emptyList<VideoLessonLink>(), grammar) {
            value = withContext(Dispatchers.Default) { grammar.links(translation) }
        }
        LessonLinks(japanese, links)
    }
}

@Composable
private fun LessonLinks(japanese: String, links: List<VideoLessonLink>) {
    var selected by remember { mutableStateOf<VideoLessonLink?>(null) }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography.withJapaneseGlyphs()
    if (links.isNotEmpty()) Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.video_grammar_lessons), style = MaterialTheme.typography.titleSmall)
        for (link in links) {
            Surface(
                onClick = { selected = link }, shape = MaterialTheme.shapes.medium,
                color = colors.surfaceContainerHigh, modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(link.lesson.title, style = typography.titleMedium, color = colors.primary)
                        Text(link.note, style = typography.bodyMedium)
                    }
                    Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.primary)
                }
            }
        }
    }
    selected?.let { LessonPanel(japanese, it, close = { selected = null }) }
}

/** A separate dialog leaves Study, its scroll offset and the player's pause state intact. */
@Composable
private fun LessonPanel(japanese: String, link: VideoLessonLink, close: () -> Unit) {
    val lesson = link.lesson
    VideoStudyPanel(R.string.video_grammar_lesson, close) {
        // The previous dialog can stop receiving frames once the lesson covers it.
        // Deliver the parsed document in the active dialog's composition.
        val article by produceState<List<LessonBlock>?>(null, lesson) {
            value = withContext(Dispatchers.Default) { videoLessonBlocks(lesson.markdown) }
        }
        val typography = MaterialTheme.typography.withJapaneseGlyphs()
        SelectionContainer {
            Column(
                Modifier.testTag("video-lesson").fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(lesson.title, Modifier.semantics { heading() }, style = typography.titleLarge, fontWeight = FontWeight.Bold)
                Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.secondaryContainer) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.video_grammar_here), style = MaterialTheme.typography.labelLarge)
                        Text(japanese, style = typography.titleMedium)
                        Text(link.note, style = typography.bodyLarge)
                    }
                }
                HorizontalDivider()
                MaterialTheme(typography = typography) {
                    article?.let { LessonArticle(it) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
internal fun LessonArticle(blocks: List<LessonBlock>) {
    for (block in blocks) {
        when (block) {
            is LessonBlock.Article -> MarkdownText(block.document, Modifier.fillMaxWidth())
            is LessonBlock.Part -> Text(
                stringResource(R.string.video_grammar_part, block.number), Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            )
            is LessonBlock.Example -> Surface(
                modifier = Modifier.fillMaxWidth().testTag("video-lesson-example"),
                shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SentenceText(block.sentence, null, LocalContentColor.current, FontFamily.SansSerif,
                        20f, 1.4f, true, { Offset.Zero }, {}, {})
                    if (block.translation.isNotBlank()) {
                        Text(block.translation, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            is LessonBlock.Table -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                // Preserve MarkdownText's readable column minimum and padding on narrow devices.
                val minimum = (52.dp * LocalDensity.current.fontScale + 12.dp) * block.columns
                if (minimum <= maxWidth) {
                    MarkdownText(block.document, Modifier.fillMaxWidth())
                } else {
                    val width = minOf(minimum, maxWidth * 3)
                    Box(Modifier.horizontalScroll(rememberScrollState()).testTag("video-lesson-table")) {
                        MarkdownText(block.document, Modifier.width(width))
                    }
                }
            }
        }
    }
}
