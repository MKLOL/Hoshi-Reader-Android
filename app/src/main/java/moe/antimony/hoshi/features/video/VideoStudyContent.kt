package moe.antimony.hoshi.features.video

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.buildAnnotatedString
import moe.antimony.hoshi.features.ai.appendInline
import moe.antimony.hoshi.features.ai.parseMarkdown
import moe.antimony.hoshi.features.reader.sentence.ReaderSentence
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.Document
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text

/** Keep only the first spoken paragraph in History. Some sidecars omit the blank line before Grammar. */
internal fun videoTranslationPreview(markdown: String?): String? {
    if (markdown.isNullOrBlank()) return null
    val document = parseMarkdown(markdown.replace("\n", "  \n"))
    for (block in generateSequence(document.firstChild) { it.next }) {
        if (block is TableBlock) break
        if (block !is Paragraph) continue
        val paragraph = buildAnnotatedString { appendInline(block, Color.Unspecified) }.text
        if (paragraph.isBlank()) continue
        return paragraph.lineSequence().takeWhile { !it.trimStart().startsWith("Grammar:", ignoreCase = true) }
            .joinToString("\n").trim().ifEmpty { null }
    }
    return null
}

internal sealed interface LessonBlock {
    class Article(val document: Document) : LessonBlock
    class Part(val number: String) : LessonBlock
    class Example(val sentence: ReaderSentence, val translation: String) : LessonBlock
    class Table(val document: Document, val columns: Int) : LessonBlock
}

/** Only plain, standalone examples get the native subtitle layout. Keep rich text and lists intact. */
private fun Paragraph.example(): LessonBlock.Example? {
    val lines = buildString {
        for (node in generateSequence(firstChild) { it.next }) {
            when (node) {
                is Text -> append(node.literal)
                is SoftLineBreak, is HardLineBreak -> append('\n')
                else -> return null
            }
        }
    }
    val japanese = lines.substringBefore('\n')
    if (japanese.length > 500 || ('(' !in japanese && '（' !in japanese) ||
        japanese.any { it in 'A'..'Z' || it in 'a'..'z' }) return null
    val sentence = videoCaptionSentence(VideoCue(0, 1, japanese))
    if (sentence.ruby.isEmpty()) return null
    return LessonBlock.Example(sentence.withVideoReadings(), lines.substringAfter('\n', ""))
}

/** Parse once off the UI thread, keeping the original CommonMark nodes for the shared renderer. */
internal fun videoLessonBlocks(markdown: String): List<LessonBlock> = buildList {
    val document = parseMarkdown(markdown)
    while (true) {
        val block = document.firstChild ?: break
        block.unlink()
        val special = when (block) {
            is Paragraph -> block.example()
            is Heading -> (block.firstChild as? Text)?.literal
                ?.takeIf { block.firstChild.next == null && it.length in 1..3 && it.all(Char::isDigit) }
                ?.let { LessonBlock.Part(it) }
            is TableBlock -> {
                val header = block.firstChild?.firstChild
                val columns = generateSequence(header?.firstChild) { it.next }.count()
                LessonBlock.Table(Document().apply { appendChild(block) }, columns)
            }
            else -> null
        }
        if (special != null) {
            add(special)
        } else {
            val article = lastOrNull() as? LessonBlock.Article ?: LessonBlock.Article(Document()).also { add(it) }
            article.document.appendChild(block)
        }
    }
}
