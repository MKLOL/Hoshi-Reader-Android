package moe.antimony.hoshi.features.video

import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.R
import moe.antimony.hoshi.features.anki.*
import moe.antimony.hoshi.features.sync.http.CardDestination
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.sui.booksync.BookSyncMining
import moe.sui.booksync.StudyOutbox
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
    private var clock = day.atTime(12, 0).atZone(java.time.ZoneOffset.UTC)

    private suspend fun CoroutineScope.open(): VideoSavedStudy {
        val store = VideoSavedStudy(temp.root, this) { clock }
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
        store.send(chosen, 3) { item, content ->
            assertEquals(raw, content)
            sent += item
            when (item) {
                other -> VideoCardResult.Failed()
                offline -> VideoCardResult.Accepted(false)
                else -> VideoCardResult.Accepted(true)
            }
        }
        store.send(chosen, 3) { _, _ -> error("second tap") }
        assertEquals(VideoBatch(3, added = 1, offline = 1, failed = 1, finished = true), store.finish())
        assertEquals(chosen, sent)
        val next = open()
        assertEquals(listOf(hidden, other), next.state.value?.items)
        next.send(listOf(other), 3) { _, _ -> VideoCardResult.Accepted(true) }
        assertEquals(2, next.finish().celebration(next.state.value, clock, 3))
        next.dismiss()
        clock = clock.plusDays(1)
        next.send(listOf(hidden), 3) { _, _ -> VideoCardResult.Accepted(true) }
        assertEquals(1, next.finish().celebration(next.state.value, clock, 3))
        assertTrue(checkNotNull(open().state.value).items.isEmpty())
    }

    @Test fun completeReceiptsStayCurrentOnlyOnTheStudyDayOfConfirmation() = runBlocking {
        val store = open()
        clock = clock.withHour(2).withMinute(59)
        assertTrue(store.add(mark, raw))
        store.send(listOf(mark), 3) { _, _ -> VideoCardResult.Accepted(true) }
        val receipt = store.finish()
        assertEquals(1, receipt.celebration(store.state.value, clock, 3))
        store.queuedBatchDelivered()
        assertEquals(2, receipt.celebration(store.state.value, clock, 3))
        assertNull(receipt.celebration(store.state.value, clock, 0))
        clock = clock.plusMinutes(1)
        store.queuedBatchDelivered()
        assertNull(receipt.celebration(store.state.value, clock, 3))
        assertEquals(mapOf(day.minusDays(1) to 2, day to 1), checkNotNull(open().state.value).dailyAdds(3))
    }

    @Test fun optionalPronunciationDoesNotChangeTheDeliveryStatus() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second"), mark.word)
        listOf(mark, other).forEach { assertTrue(store.add(it, raw)) }
        store.send(listOf(mark, other), 3) { item, _ ->
            videoSubmission { submitted, receipt ->
                submitted()
                receipt(item == mark, true)
            }
        }
        val receipt = store.finish()
        assertEquals(2, receipt.missingPronunciation)
        assertEquals(1, receipt.added)
        assertEquals(1, receipt.offline)
        assertEquals(0, receipt.remaining)
        assertNull(receipt.celebration(store.state.value, clock, 3))
        assertTrue(checkNotNull(open().state.value).items.isEmpty())
    }

    @Test fun savedSearchMatchesAuthoredReadingsAndSendsCheckedMatchesOldestFirst() {
        val first = mark.copy(
            subtitle = line.copy(cue = VideoCue(500, 2500, "朝", readings = listOf(VideoReading(0, "朝", "あさ")))),
            word = SavedWord("朝", "ちょう", "朝", 0, "morning"),
        )
        val second = first.copy(id = "second")
        val hidden = mark.copy(id = "hidden")
        val index = SavedStudyIndex(listOf(second, hidden, first))
        assertEquals(setOf(first.id, second.id), index.bulkIds("あさ"))
        assertEquals(listOf(first, second), index.selected(index.bulkIds(""), "あさ"))
    }

    @Test fun translationAndRubyUpdatesKeepTheSameBookmarkWordAndOriginalLesson() = runBlocking {
        val revised = line.copy(cue = line.cue.copy(translation = "New notes",
            readings = listOf(VideoReading(0, "飼", "か"))))
        assertTrue(line.sameLine(revised))
        assertEquals(revised.cue, listOf(revised.cue).firstOrNull(line::sameCue))
        assertFalse(line.sameLine(revised.copy(movieId = "other")))
        assertFalse(line.sameCue(revised.cue.copy(endMs = 2700)))
        assertFalse(line.sameCue(revised.cue.copy(text = "違う")))
        val broken = line.copy(audio = -1)
        assertEquals(line, broken.withPlayableClip(revised))
        val saved = open()
        val bookmark = VideoMark(line)
        assertTrue(saved.add(bookmark))
        assertTrue(saved.add(VideoMark(revised)))
        assertTrue(saved.add(mark, raw))
        assertTrue(saved.add(VideoMark(revised, mark.word), raw))
        assertEquals(listOf(mark, bookmark), open().state.value?.items)
    }

    @Test fun savedFramesKeepTheCuedCropAndOlderBookmarksKeepTheirEntireImage() = runBlocking {
        val crop = VideoCrop.aspect(16f / 9f, 4f / 3f)
        val picture = mark.copy(subtitle = line.copy(crop = crop))
        assertTrue(open().add(picture, raw))
        val restored = checkNotNull(open().state.value).items.single().subtitle
        assertEquals(crop, restored.crop)
        assertEquals(androidx.compose.ui.unit.IntRect(160, 0, 1120, 720), restored.crop.pixelBounds(1280, 720))
        val legacy = Json.decodeFromString<SavedSubtitle>(Json.encodeToString(line))
        assertEquals(androidx.compose.ui.unit.IntRect(0, 0, 1280, 720), legacy.crop.pixelBounds(1280, 720))
        assertEquals(crop, line.copy(audio = -1).withPlayableClip(restored).crop)
    }

    @Test fun missingLocalPayloadIsRetryableWithoutBlockingTheFollowingWord() = runBlocking {
        val store = open()
        val second = VideoMark(line.copy(movieId = "other"), mark.word)
        val items = listOf(mark, second)
        items.forEach { assertTrue(store.add(it, raw)) }
        val note = temp.root.resolve("${mark.id}.note")
        assertTrue(note.renameTo(temp.root.resolve("unavailable")))
        val sent = mutableListOf<VideoMark>()
        store.send(items, 3) { item, _ -> sent += item; VideoCardResult.Accepted(true) }
        assertEquals(VideoBatch(2, added = 1, failed = 1, finished = true), store.finish())
        assertEquals(listOf(second), sent)
        assertEquals(mapOf(mark.id to R.string.video_bad_storage), store.problems.value)
        assertEquals(listOf(mark), open().state.value?.items)
    }

    @Test fun queueConsentSurvivesRestartAndFollowsTheAccountDeckAndProvider() = runBlocking {
        val settings = AnkiSettings(selectedDeckName = "Mining")
        val target = VideoDestination(CardDestination("first", true), settings, "Student")
        assertTrue(open().add(mark.copy(destination = target.key), raw))
        val items = checkNotNull(open().state.value).items
        assertFalse(target.needsRetarget(items))
        assertFalse(target.copy(username = "Renamed").needsRetarget(items))
        assertTrue(target.copy(account = CardDestination("second", true)).needsRetarget(items))
        assertTrue(target.copy(settings = settings.copy(selectedDeckName = "Different")).needsRetarget(items))
        assertTrue(target.copy(account = CardDestination("first", false)).needsRetarget(items))
        assertTrue(target.needsRetarget(items + mark)) // A legacy word has no stored destination.
        val local = VideoDestination(CardDestination(), settings.copy(backendKind = AnkiBackendKind.AnkiConnect,
            ankiConnectUrl = "https://first.example"))
        assertNotEquals(local.key, local.copy(settings = local.settings.copy(ankiConnectUrl = "https://second.example")).key)
        assertFalse(local.key.contains("first.example"))
    }

    @Test fun destinationChangeDuringCaptureNamesTheLibraryInsteadOfTheFrame() = runBlocking {
        val original = VideoDestination(CardDestination("first", true), AnkiSettings())
        for (changed in listOf(
            original.copy(account = CardDestination("second", true)),
            original.copy(settings = original.settings.copy(selectedDeckName = "Other")),
        )) {
            val result = videoSubmission { _, _ ->
                original.requireCurrent(original.account, original.settings)
                original.requireCurrent(changed.account, changed.settings)
            }
            assertEquals(VideoCardResult.Failed(R.string.study_card_destination_changed), result)
        }
    }

    @Test fun missingTrackCanOnlyBeRepairedFromTheSameCueAndMovie() = runBlocking {
        val silent = line.copy(audio = -1, trackCount = 0)
        val missing = mark.copy(subtitle = silent)
        assertFalse(silent.canExport)
        assertFalse(line.copy(audio = line.trackCount).canExport)
        assertFalse(line.copy(delay = -3000).canExport)
        assertEquals(line, line.withPlayableClip(line.copy(delay = 0)))
        val store = open()
        assertTrue(store.add(VideoMark(silent))) // Read-only lessons still work.
        assertFalse(store.add(missing, raw))

        val old = missing.copy(unconfirmed = true, destination = "previous")
        temp.root.resolve("index.json").writeText(Json.encodeToString(SavedStudyIndex(listOf(old))))
        temp.root.resolve("${old.id}.note").writeText(raw)
        val restored = open()
        val index = checkNotNull(restored.state.value)
        assertTrue(index.selected(setOf(old.id), "").isEmpty())
        assertFalse(restored.repair(old, line.copy(movieId = "other")))
        assertFalse(restored.repair(old, line.copy(cue = line.cue.copy(startMs = 100))))
        assertFalse(restored.repair(old, silent))
        assertTrue(restored.repair(old, line))
        val reopened = open()
        assertEquals(listOf(old.copy(subtitle = line)), reopened.state.value?.items)
        assertEquals(raw, reopened.payload(old))
        assertTrue(checkNotNull(reopened.state.value).bulkIds("").isEmpty())
    }

    @Test fun confirmedCardsFollowStudyDaysAcrossRestartsAndKeepTheOriginalEpisodeCounts() = runBlocking {
        val store = open()
        val second = VideoMark(line.copy(movieId = "second"), mark.word)
        val failed = VideoMark(line.copy(movieId = "failed"), mark.word)
        val pending = VideoMark(line.copy(movieId = "pending"), mark.word)
        val items = listOf(mark, second, failed, pending)
        items.forEach { assertTrue(store.add(it, raw)) }
        store.send(items, 3) { item, _ ->
            clock = clock.withHour(if (item == mark) 2 else 3)
            when (item) {
                failed -> VideoCardResult.Failed()
                pending -> VideoCardResult.Accepted(false)
                else -> VideoCardResult.Accepted(true)
            }
        }
        val result = store.finish()
        assertNull(result.celebration(store.state.value, clock, 3))
        assertEquals(2, result.added)
        val index = checkNotNull(open().state.value)
        val counts = index.dailyAdds(3)
        assertEquals(mapOf(day.minusDays(1) to 1, day to 1), counts)
        assertEquals(mapOf(day to 2), index.dailyAdds(0))
        val original = VideoDashboard.build(day, mapOf(day to VideoStudyDay(VideoStudyMetrics(cards = 5), 10)),
            10, emptyList(), false, 0, false, 3)
        val combined = original.includingBatchCards(counts)
        assertEquals(7L, combined.totals.cards)
        assertEquals(6L, combined.days.getValue(day).metrics.cards)
        assertEquals(1L, combined.days.getValue(day.minusDays(1)).metrics.cards)
        assertEquals(5L, original.totals.cards)
        assertEquals(original.streak, combined.streak)
        assertEquals(original.episodes, combined.episodes)
        assertEquals(mapOf(day to 3), SavedStudyIndex(addedDay = day.toString(), addedToday = 3).dailyAdds(3))
    }

    @Test fun deliveredBatchCountsOnceOnTheDayOfConfirmationEvenBeforeTheQueueOpens() = runBlocking {
        val store = open()
        val kv = ContentAddressedKv("first")
        val outboxDir = temp.newFolder("pending")
        val outbox = StudyOutbox(outboxDir, BookSyncMining(), store::queuedBatchDelivered)
        val payload = AnkiMiningPayload.fromJson(raw)
        val fields = line.videoFields(checkNotNull(mark.word))
        val record = studyNote(payload, AnkiMiningContext(fields.sentence), AnkiSettings(), fields,
            byteArrayOf(1), byteArrayOf(2), null)
        assertTrue(store.add(mark, raw))
        store.send(listOf(mark), 3) { _, _ ->
            videoSubmission { started, receipt ->
                receipt(outbox.add(kv, record, tryNow = false, batch = true, onPersisted = started), false)
            }
        }
        assertEquals(1, store.finish().offline)
        assertTrue(checkNotNull(store.state.value).dailyAdds(3).isEmpty())

        clock = clock.plusDays(1).withHour(3)
        val restarted = VideoSavedStudy(temp.root, this) { clock }
        val worker = StudyOutbox(outboxDir, BookSyncMining(), restarted::queuedBatchDelivered)
        assertTrue(worker.flush(ContentAddressedKv("other")))
        assertTrue(worker.flush(kv))
        assertTrue(worker.flush(kv))
        assertEquals(1, kv.puts)
        assertEquals(mapOf(day.plusDays(1) to 1), checkNotNull(open().state.value).dailyAdds(3))
        val next = open()
        assertTrue(next.add(mark, raw))
        next.send(listOf(mark), 3) { _, _ -> VideoCardResult.Accepted(true) }
        assertEquals(2, next.finish().celebration(next.state.value, clock, 3))
    }

    @Test fun ankiDroidPreflightDuplicateDoesNotInterruptTheNextWrite() = runBlocking {
        var writes = 0
        val backend = AnkiDroidBackendAdapter(object : AnkiContentApi {
            override fun deckList() = mapOf(1L to "Mining")
            override fun modelList() = mapOf(2L to "Basic")
            override fun fieldList(modelId: Long) = listOf("Front")
            override fun findDuplicateNotes(deck: AnkiDeck, modelId: Long, key: String,
                duplicateScope: AnkiDuplicateScope, checkAllModels: Boolean) = key == "duplicate"
            override fun addNote(modelId: Long, deckId: Long, fields: Array<String>, tags: Set<String>): Long {
                writes++
                return 42
            }
        })
        val second = VideoMark(line.copy(movieId = "second"), mark.word)
        val store = open()
        listOf(mark, second).forEach { assertTrue(store.add(it, raw)) }
        store.send(listOf(mark, second), 3) { item, _ ->
            videoSubmission { submitted, receipt ->
                val value = if (item == mark) "duplicate" else "new"
                if (backend.addNote(AnkiDeck(1, "Mining"), AnkiNoteType(2, "Basic", listOf("Front")),
                        mapOf("Front" to value), emptySet(), false, AnkiDuplicateScope.Collection, false, submitted)
                ) receipt(true, false)
            }
        }
        assertEquals(VideoBatch(2, added = 1, failed = 1, finished = true), store.finish())
        assertEquals(1, writes)
        assertEquals(mapOf(mark.id to R.string.video_batch_duplicate_anki), store.problems.value)
        store.dismiss()
        store.send(listOf(mark), 3) { _, _ -> VideoCardResult.Failed(R.string.video_frame_retry) }
        assertEquals(1, store.finish().failed)
        assertEquals(mapOf(mark.id to R.string.video_frame_retry), store.problems.value)
        assertEquals(listOf(mark), open().state.value?.items)
    }

    @Test fun ankiConnectDistinguishesExplicitDuplicateFromLostResponse() = runBlocking {
        suspend fun send(response: String) = videoSubmission { submitted, receipt ->
            val backend = AnkiConnectBackend("https://test.example", { _, _, _ -> response })
            if (backend.addNote(AnkiDeck(1, "Mining"), AnkiNoteType(2, "Basic", listOf("Front")),
                    mapOf("Front" to "word"), emptySet(), false, AnkiDuplicateScope.Collection, false, submitted)
            ) receipt(true, false)
        }
        assertEquals(VideoCardResult.Failed(R.string.video_batch_duplicate_anki), send("""{"result":null,"error":"cannot create note because it is a duplicate"}"""))
        assertEquals(VideoCardResult.Unconfirmed, send(""))
        assertEquals(VideoCardResult.Accepted(true), send("""{"result":42,"error":null}"""))
    }

    @Test fun lostReplySurvivesRestartAndStopsBeforeTheNextWord() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second"), mark.word)
        store.add(mark, raw)
        store.add(other, raw)
        store.send(listOf(mark, other), 3) { _, _ -> throw java.io.IOException() }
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

    @Test fun aLostReplyRemembersTheActualDestinationAndIsExcludedFromBulkRetries() = runBlocking {
        val store = open()
        val original = mark.copy(destination = "before")
        assertTrue(store.add(original, raw))
        store.send(listOf(original), 3, destination = "after") { _, _ -> VideoCardResult.Unconfirmed }
        assertEquals(1, store.finish().remaining)
        val restored = checkNotNull(open().state.value)
        assertTrue(restored.bulkIds("").isEmpty())
        assertEquals(original.copy(unconfirmed = true, destination = "after"), restored.items.single())
    }

    @Test fun preflightRejectionLostReplyAndSyncFailureAreDifferentOutcomes() = runBlocking {
        assertEquals(VideoCardResult.Failed(), videoSubmission { _, _ -> throw java.io.IOException() })
        assertEquals(VideoCardResult.Failed(), videoSubmission { _, _ -> })
        assertEquals(VideoCardResult.Unconfirmed, videoSubmission { send, _ -> send() })
        assertEquals(VideoCardResult.Unconfirmed, videoSubmission { send, _ -> send(); throw java.io.IOException() })
        assertEquals(VideoCardResult.Accepted(true), videoSubmission { send, receipt ->
            send()
            receipt(true, false)
            throw java.io.IOException()
        })
        assertEquals(VideoCardResult.Accepted(false), videoSubmission { send, receipt -> send(); receipt(false, false) })
    }

    @Test fun stopFinishesOnlyTheInFlightWord() = runBlocking {
        val store = open()
        val other = VideoMark(line.copy(movieId = "second"), mark.word)
        store.add(mark, raw)
        store.add(other, raw)
        store.send(listOf(mark, other), 3) { _, _ ->
            store.stop()
            VideoCardResult.Accepted(true)
        }
        val receipt = store.finish()
        assertEquals(1, receipt.added)
        assertEquals(1, receipt.remaining)
        assertNull(receipt.celebration(store.state.value, clock, 3))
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
