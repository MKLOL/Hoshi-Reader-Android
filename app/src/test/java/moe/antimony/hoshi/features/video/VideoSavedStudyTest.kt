package moe.antimony.hoshi.features.video

import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import moe.antimony.hoshi.features.anki.*
import moe.antimony.hoshi.features.sync.http.CardDestination
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoSavedStudyTest {
    @get:Rule val temp = TemporaryFolder()
    private val line = SavedSubtitle(
        "movie", "First", VideoCue(500, 2500, "飼（か）ってるの？", "Keeping a pet?"), -800, 4000, 1, 2, "ja",
    )
    private val raw = """{"expression":"飼う","reading":"かう","matched":"飼ってる","glossaryFirst":"to keep an animal"}"""
    private val mark = VideoMark(line, SavedWord("飼う", "かう", "飼ってる", 0, "to keep an animal"))
    private val day = LocalDate.parse("2027-01-02")

    private suspend fun CoroutineScope.open(): VideoSavedStudy {
        val store = VideoSavedStudy(temp.root, this)
        withTimeout(5000) { store.state.filterNotNull().first() }
        return store
    }
    private suspend fun VideoSavedStudy.finish() = withTimeout(5000) { batch.filterNotNull().first { it.finished } }

    @Test fun bookmarksWordsAndRawPopupPayloadPersistIndependently() = runBlocking {
        val store = open()
        val bookmark = VideoMark(line)
        assertTrue(store.add(bookmark))
        assertTrue(store.add(mark, raw))
        assertTrue(store.add(VideoMark(line, mark.word), raw))
        val restored = open()
        val index = checkNotNull(restored.state.value)
        assertEquals(listOf(mark, bookmark), index.items)
        assertEquals(raw, restored.payload(mark))
        assertEquals(listOf(mark), index.selected(setOf(mark.id, bookmark.id), "かう"))
        assertEquals(listOf(mark), index.selected(setOf(mark.id), "飼ってる"))
        assertTrue(index.selected(setOf(mark.id), "other").isEmpty())
        restored.remove(bookmark)
        assertEquals(listOf(mark), open().state.value?.items)
    }

    @Test fun receiptCommitsAfterEachWordAndOnlyConfirmedAddsCelebrate() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second", title = "Second"), mark.word)
        val offline = VideoMark(line.copy(movieId = "third", title = "Third"), mark.word)
        val hidden = VideoMark(line.copy(movieId = "fourth"), mark.word)
        val chosen = listOf(mark, other, offline)
        (chosen + hidden).forEach { store.add(it, raw) }
        val sent = mutableListOf<VideoMark>()
        store.send(chosen, { day }) { item, content ->
            assertEquals(raw, content)
            sent += item
            when (item) {
                other -> VideoCardResult.Failed
                offline -> VideoCardResult.Offline
                else -> VideoCardResult.Added
            }
        }
        store.send(chosen, { day }) { _, _ -> error("second tap") }
        assertEquals(VideoBatch(3, added = 1, offline = 1, failed = 1, today = 1, finished = true), store.finish())
        assertEquals(chosen, sent)
        val next = open()
        assertEquals(listOf(hidden, other), next.state.value?.items)
        next.send(listOf(other), { day }) { _, _ -> VideoCardResult.Added }
        assertEquals(2, next.finish().today)
        next.dismiss()
        next.send(listOf(hidden), { day.plusDays(1) }) { _, _ -> VideoCardResult.Added }
        assertEquals(1, next.finish().today)
        assertTrue(checkNotNull(open().state.value).items.isEmpty())
    }

    @Test fun lostReplySurvivesRestartAndStopsBeforeTheNextWord() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second"), mark.word)
        store.add(mark, raw)
        store.add(other, raw)
        store.send(listOf(mark, other), { day }) { _, _ -> throw java.io.IOException() }
        val report = store.finish()
        assertEquals(1, report.failed)
        assertEquals(0, report.added)
        val reopened = open()
        assertEquals(listOf(other, mark.copy(unconfirmed = true)), reopened.state.value?.items)
        assertEquals(raw, reopened.payload(mark))
        val index = checkNotNull(reopened.state.value)
        assertEquals(setOf(other.id), index.bulkIds(""))
        assertEquals(listOf(mark.copy(unconfirmed = true)), index.selected(setOf(mark.id), ""))
    }

    @Test fun preflightRejectionLostReplyAndSyncFailureAreDifferentOutcomes() = runBlocking {
        assertEquals(VideoCardResult.Failed, videoSubmission { _, _ -> throw java.io.IOException() })
        assertEquals(VideoCardResult.Failed, videoSubmission { _, _ -> })
        assertEquals(VideoCardResult.Unconfirmed, videoSubmission { send, _ -> send() })
        assertEquals(VideoCardResult.Unconfirmed, videoSubmission { send, _ -> send(); throw java.io.IOException() })
        assertEquals(VideoCardResult.Added, videoSubmission { send, receipt ->
            send()
            receipt(true)
            throw java.io.IOException()
        })
        assertEquals(VideoCardResult.Offline, videoSubmission { send, receipt -> send(); receipt(false) })
    }

    @Test fun stopFinishesOnlyTheInFlightWord() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second"), mark.word)
        store.add(mark, raw)
        store.add(other, raw)
        store.send(listOf(mark, other), { day }) { _, _ ->
            store.stop()
            VideoCardResult.Added
        }
        assertEquals(1, store.finish().added)
        assertEquals(listOf(other), open().state.value?.items)
    }

    @Test fun previewAndExportKeepOriginalInflectionAndOneDelay() {
        assertTrue(line.replayable("movie", -2_499, 4_000))
        assertFalse(line.replayable("movie", -2_500, 4_000))
        assertFalse(line.replayable("movie", 3_500, 4_000))
        assertFalse(line.replayable("another", 0, 4_000))
        assertEquals(0L, line.start)
        assertEquals(850L, line.midpoint)
        assertEquals(VideoMiningRange(0, 2200), line.range)
        val video = line.videoFields(checkNotNull(mark.word))
        val payload = AnkiMiningPayload.fromJson(raw)
        val selection = AnkiMiningContext(video.sentence, sentenceOffset = 0)
        assertEquals("飼ってるの？", video.sentence)
        val preview = studyNote(payload, selection, AnkiSettings(), video, null, null, null, preview = true)
        val exported = studyNote(payload, selection, AnkiSettings(), video, byteArrayOf(1), byteArrayOf(2), null)
        assertEquals("飼う", preview.word)
        assertEquals("<b>飼ってる</b>の？", preview.fields["Sentence"])
        assertEquals(exported.fields - setOf("Picture", "SentenceAudio"), preview.fields)
        assertThrows(StudySaveFailure::class.java) { studyNote(payload, selection, AnkiSettings(), video, null, null, null) }
        assertFalse(VideoDestination(CardDestination("a", true, needsChoice = true), AnkiSettings()).ready)
        assertTrue(VideoDestination(CardDestination("a", true), AnkiSettings()).ready)
    }
}
