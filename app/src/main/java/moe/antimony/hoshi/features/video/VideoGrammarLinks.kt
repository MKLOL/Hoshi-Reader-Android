package moe.antimony.hoshi.features.video

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.ai.MarkdownText
import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.reader.sentence.withJapaneseGlyphs
import org.commonmark.node.Document

@Composable
internal fun rememberVideoGrammar(movie: VideoMovie, owner: String?): VideoGrammar? {
    if (owner == null || movie.source == null || movie.translation == null) return null
    val repository = LocalHoshiAppContainer.current.videoGrammar
    // Changing tracks or accounts must also clear the old dialog before the next file is read.
    return key(owner, movie.source, movie.translation) {
        produceState<VideoGrammar?>(null) {
            repository.notes(owner, movie).collect { value = it }
        }.value
    }
}

@Composable
internal fun VideoGrammarLinks(grammar: VideoGrammar?, japanese: String, translation: String) {
    if (grammar == null || translation.isBlank()) return
    key(grammar, japanese, translation) {
        val links by produceState(emptyList<VideoLessonLink>()) {
            value = withContext(Dispatchers.Default) { grammar.links(translation) }
        }
        if (links.isNotEmpty()) LessonLinks(japanese, links)
    }
}

@Composable
private fun LessonLinks(japanese: String, links: List<VideoLessonLink>) {
    var selected by remember { mutableStateOf<VideoLessonLink?>(null) }
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography.withJapaneseGlyphs()
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    val article by produceState<Document?>(null, lesson) {
        value = withContext(Dispatchers.Default) { parseMarkdown(lesson.markdown) }
    }
    VideoStudyPanel(R.string.video_grammar_lesson, close) {
        val typography = MaterialTheme.typography.withJapaneseGlyphs()
        SelectionContainer {
            Column(
                Modifier.testTag("video-lesson").fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(lesson.title, style = typography.headlineSmall)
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
                    article?.let { MarkdownText(it, Modifier.fillMaxWidth()) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}
