package moe.antimony.hoshi.features.video

import java.io.File
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The cases that the shared core and iOS run too. */
class SharedVideoCasesTest {
    @get:Rule val temp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }
    private inline fun <reified T> cases(name: String): List<T> {
        val relative = "shared/sui-study-core/fixtures/$name"
        val file = listOf(File(relative), File("../$relative")).first(File::isFile)
        return json.decodeFromString<List<T>>(file.readText()).also { assertTrue(it.isNotEmpty()) }
    }

    @Serializable
    private class Cue(val ms: List<Long>, val text: String, val readings: List<JsonArray> = emptyList(), val translation: String? = null)

    @Serializable
    private class Problem(val file: String)

    @Serializable
    private class Subtitles(
        val name: String, val file: String, val text: String? = null, val base64: String? = null,
        val translation: String? = null, val translationBase64: String? = null, val imported: Boolean = false,
        val cues: List<Cue> = emptyList(), val problem: Problem? = null,
    )

    @Test fun subtitleFiles() {
        for (case in cases<Subtitles>("subtitles/cases.json")) {
            fun file(name: String, text: String?, base64: String?) = if (text == null && base64 == null) null else {
                val bytes = base64?.let { Base64.getDecoder().decode(it) } ?: checkNotNull(text).toByteArray()
                File(temp.newFolder(), name).apply { writeBytes(bytes) }
            }
            val source = checkNotNull(file("a.${case.file}", case.text, case.base64))
            val translation = file("a.translated.srt", case.translation, case.translationBase64)
            val read = runCatching { VideoSubtitles.read(source, translation, case.imported) }
            val problem = (read.exceptionOrNull() as? VideoException)?.problem
            assertEquals(case.name, case.problem?.file?.uppercase(), problem?.name)
            if (problem != null) continue
            val expected = case.cues.map { cue ->
                VideoCue(cue.ms[0], cue.ms[1], cue.text, cue.translation, cue.readings.map { (offset, surface, reading) ->
                    VideoReading(offset.jsonPrimitive.int, surface.jsonPrimitive.content, reading.jsonPrimitive.content)
                })
            }
            assertEquals(case.name, expected, read.getOrThrow().toList())
        }
    }

    @Serializable
    private class InlineReadings(val name: String, val text: String, val shown: String, val readings: List<List<String>>)

    /** The caption is laid out on the main thread while the video plays, so each app folds readings itself. */
    @Test fun inlineReadings() {
        for (case in cases<InlineReadings>("subtitles/inline-readings.json")) {
            val sentence = videoCaptionSentence(VideoCue(0, 1000, case.text))
            assertEquals(case.name, case.shown, sentence.text)
            assertEquals(case.name, case.readings,
                sentence.ruby.map { listOf(sentence.text.substring(it.start, it.start + it.length), it.reading) })
        }
    }

    @Serializable
    private class Moment(val at: Long, val active: List<Int>, val keepLast: List<Int>, val previous: Int?)

    @Serializable
    private class Playback(val name: String, val cues: List<List<Long>>, val moments: List<Moment>)

    @Test fun linesOnScreenAndThePreviousButton() {
        for (case in cases<Playback>("subtitles/playback.json")) {
            val cues = case.cues.map { (start, end) -> VideoCue(start, end, "$start") }
            for (moment in case.moments) {
                val name = "${case.name} at ${moment.at}"
                assertEquals(name, moment.active, VideoSubtitles.activeIndices(cues, moment.at, keepLast = false))
                assertEquals(name, moment.keepLast, VideoSubtitles.activeIndices(cues, moment.at, keepLast = true))
                assertEquals(name, moment.previous ?: -1, VideoSubtitles.previousIndex(cues, moment.at))
            }
        }
    }
}
