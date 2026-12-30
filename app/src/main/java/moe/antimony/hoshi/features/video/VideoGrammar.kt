package moe.antimony.hoshi.features.video

import java.security.MessageDigest
import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.ai.parseMarkdown
import org.commonmark.node.Image
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node

internal const val MANGA_GRAMMAR_PREFIX = "study/grammar/manga/v1/"
internal const val VIDEO_GRAMMAR_PREFIX = "study/grammar/video/v1/"
internal const val VIDEO_NOTES_LIMIT = 2 * 1024 * 1024
internal const val VIDEO_LESSONS_LIMIT = 8 * 1024 * 1024
private val digest = Regex("[0-9a-f]{64}")
private val url = Regex("""https?://""", RegexOption.IGNORE_CASE)

internal fun grammarDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

/** Hash the full unrendered translation cue, not its Japanese, display title or sequence number. */
internal fun videoGrammarLine(translation: String): String {
    val text = Normalizer.normalize(translation, Normalizer.Form.NFC).filterNot { it in "\t\n\r 　" }
    return grammarDigest(text.encodeToByteArray())
}

@Serializable
internal class VideoLesson(val id: Int, val title: String, val markdown: String)

internal class VideoLessonLink(val lesson: VideoLesson, val note: String)

@Serializable
private class Reference(val id: Int, val note: String)

@Serializable
private class LessonsFile(val version: Int, val lessons: List<VideoLesson>)

@Serializable
private class MangaNotesFile(
    val version: Int,
    val syncId: String,
    val library: String,
    val lines: Map<String, List<Reference>>,
)

@Serializable
private class NotesFile(
    val version: Int,
    val translated: String,
    val japanese: String,
    val library: String,
    val lines: Map<String, List<Reference>>,
)

private fun valid(value: String, max: Int) = value.length <= max && value.isNotBlank() &&
    '<' !in value && '>' !in value && !url.containsMatchIn(value)

/** Validate with the renderer's CommonMark parser, including reference-style links. */
private fun checkArticle(markdown: String) {
    require(valid(markdown, 48_000))
    fun checkTree(node: Node, depth: Int) {
        require(depth <= 32 && node !is Image && node !is Link && node !is LinkReferenceDefinition)
        var child = node.firstChild
        while (child != null) {
            checkTree(child, depth + 1)
            child = child.next
        }
    }
    checkTree(parseMarkdown(markdown), 0)
}

internal class VideoLessonLibrary(val hash: String, bytes: ByteArray) {
    val lessons: Map<Int, VideoLesson>
    init {
        require(bytes.size in 1..VIDEO_LESSONS_LIMIT && grammarDigest(bytes) == hash)
        val file = Json.decodeFromString<LessonsFile>(bytes.decodeToString(throwOnInvalidSequence = true))
        require(file.version == 1 && file.lessons.size in 1..500)
        lessons = file.lessons.associateBy { it.id }
        require(lessons.size == file.lessons.size)
        for (lesson in file.lessons) {
            require(lesson.id in 1..9999 && valid(lesson.title, 160))
            checkArticle(lesson.markdown)
        }
    }
}

/** Both formats use the exact same digest of the full, unrendered study response. */
internal class VideoGrammarIndex private constructor(
    val library: String,
    private val lines: Map<String, List<Reference>>,
) {
    companion object {
        private inline fun <reified T> read(bytes: ByteArray): T {
            require(bytes.size in 1..VIDEO_NOTES_LIMIT)
            return Json.decodeFromString<T>(bytes.decodeToString(throwOnInvalidSequence = true))
        }

        operator fun invoke(bytes: ByteArray, japanese: String, translated: String): VideoGrammarIndex {
            val file = read<NotesFile>(bytes)
            require(file.version == 1 && file.japanese == japanese && file.translated == translated)
            return VideoGrammarIndex(file.library, file.lines)
        }

        fun manga(bytes: ByteArray, syncId: String): VideoGrammarIndex {
            val file = read<MangaNotesFile>(bytes)
            require(file.version == 1 && file.syncId == syncId)
            return VideoGrammarIndex(file.library, file.lines)
        }
    }

    init {
        require(digest.matches(library) && lines.size <= 5000)
        for ((key, refs) in lines) {
            require(digest.matches(key) && refs.size <= 3)
            require(refs.distinctBy { it.id }.size == refs.size)
            require(refs.all { it.id in 1..9999 && valid(it.note, 500) })
        }
    }

    fun bind(articles: VideoLessonLibrary, scope: String = ""): VideoGrammar {
        require(library == articles.hash)
        return VideoGrammar(lines.mapValues { (_, refs) ->
            refs.map { VideoLessonLink(articles.lessons.getValue(it.id), it.note) }
        }, scope)
    }
}

/** A resolved volume or episode retains only the lessons that appear in its notes. */
internal class VideoGrammar(private val lines: Map<String, List<VideoLessonLink>>, val scope: String = "") {
    fun links(translation: String) = lines[videoGrammarLine(translation)].orEmpty()
}
