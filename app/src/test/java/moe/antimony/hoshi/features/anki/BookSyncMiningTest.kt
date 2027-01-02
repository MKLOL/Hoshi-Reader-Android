package moe.antimony.hoshi.features.anki

import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import moe.sui.booksync.BookSyncMining
import moe.sui.booksync.DuplicateStudyWord
import moe.sui.booksync.HttpSyncException
import moe.sui.booksync.StudyBridge
import moe.sui.booksync.StudyRecord
import moe.sui.booksync.StudyOutbox
import moe.sui.booksync.StudyPending
import moe.sui.booksync.STUDY_NOTE_BYTES
import moe.sui.booksync.studyNoteId
import moe.sui.booksync.STUDY_PICTURE_BYTES
import moe.sui.booksync.STUDY_SOUND_BYTES
import moe.antimony.hoshi.features.sync.http.CardDestination
import moe.antimony.hoshi.features.sync.http.ContentAddressedKv
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.antimony.hoshi.mokuro.MokuroBook
import moe.antimony.hoshi.mokuro.MokuroPage
import moe.antimony.hoshi.mokuro.MokuroTextBox
import org.junit.Assert.*
import org.junit.Test

class BookSyncMiningTest {
    @get:org.junit.Rule val temp = org.junit.rules.TemporaryFolder()

    private fun restart() = StudyOutbox(temp.root, BookSyncMining())

    @Test fun persistenceCallbackRunsOnlyAfterThePendingFileIsDurableEvenOffline() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        var callbacks = 0
        val blocked = StudyOutbox(temp.newFile(), BookSyncMining())
        val failure = runCatching { blocked.add(kv, note(), onPersisted = { callbacks++ }) }
        assertTrue(failure.isFailure)
        assertEquals(0, callbacks)
        assertFalse(restart().add(kv, note(), tryNow = false, onPersisted = {
            assertEquals(StudyPending(queued = 1), restart().status("test"))
            callbacks++
        }))
        assertEquals(1, callbacks)
        assertEquals(0, kv.gets)
        assertTrue(restart().flush(kv))
        assertEquals(1, callbacks)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun confirmedImmediateBatchDeliverySurvivesTimeoutDuringReceiptHandling() = runTest {
        val kv = ContentAddressedKv()
        val clock = testScheduler
        val racing = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                delay(2_499)
                val receipt = kv.putIfUnchanged(key, contentType, body, expectedEtag)
                // Cross the timeout during synchronous work after a successful PUT.
                clock.advanceTimeBy(2)
                return receipt
            }
        }
        var delayed = 0
        val outbox = StudyOutbox(temp.root, BookSyncMining()) { delayed++ }
        assertTrue(outbox.add(racing, note(), batch = true))
        assertEquals(StudyPending(), outbox.status("test"))
        assertTrue(outbox.flush(kv))
        assertEquals(0, delayed)
        assertEquals(1, kv.puts)
    }

    @Test fun undeletedBatchReceiptCountsOnceOnRecovery() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        val racing = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                val receipt = kv.putIfUnchanged(key, contentType, body, expectedEtag)
                val file = temp.root.walk().single { it.extension == "pending" }
                // Keep the journal intact but make deletion by its current path fail.
                assertTrue(file.renameTo(file.resolveSibling(file.name + ".held")))
                return receipt
            }
        }
        var delayed = 0
        val outbox = StudyOutbox(temp.root, BookSyncMining()) { delayed++ }
        assertFalse(outbox.add(racing, note(), batch = true))
        assertEquals(0, delayed)
        val held = temp.root.walk().single { it.extension == "held" }
        assertTrue(held.renameTo(held.resolveSibling(held.nameWithoutExtension)))
        assertTrue(outbox.flush(kv))
        assertTrue(outbox.flush(kv))
        assertEquals(1, delayed)
        assertEquals(1, kv.puts)
        assertEquals(StudyPending(), outbox.status("test"))
    }

    @Test fun anActiveDrainPicksUpConcurrentAddsWithoutAnotherWorkerOrRetry() = runBlocking<Unit> {
        val store = ContentAddressedKv()
        val queue = restart()
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val remote = object : HttpSyncKvTransport by store {
            override suspend fun getBounded(key: String, maxBytes: Int): moe.sui.booksync.HttpSyncKvFetched? {
                blocked.complete(Unit)
                release.await()
                return store.getBounded(key, maxBytes)
            }
        }
        assertFalse(queue.add(remote, note(), tryNow = false))
        val worker = launch { assertTrue(queue.flush(remote)) }
        try {
            withTimeout(2000) { blocked.await() }
            val second = studyNote(payload.copy(expression = "橋"), context, defaults, null, null, null, null)
            assertFalse(queue.add(remote, second))
            assertEquals(2, queue.status("test").queued)
        } finally {
            release.complete(Unit)
        }
        withTimeout(3000) { worker.join() }
        assertEquals(2, store.puts)
        assertEquals(StudyPending(), restart().status("test"))
    }

    @Test fun heldWordDetailsAreLimitedAndAccountScopedAndNeverResendConflicts() = runBlocking<Unit> {
        val store = ContentAddressedKv()
        val queue = restart()
        val words = listOf("山", "橋", "犬", "月")
        for ((index, expression) in words.withIndex()) {
            val remote = studyNote(payload.copy(expression = expression), context, defaults, null, null, null, null)
            assertTrue(queue.add(store, remote))
            assertFalse(queue.add(store, remote.copy(created = 100L + index), tryNow = false))
        }
        assertTrue(queue.flush(store))
        assertTrue(queue.flush(store))
        assertEquals(4, store.puts)
        assertEquals(StudyPending(conflicts = 4), queue.status("test"))
        assertEquals(words.take(3), queue.status("test", includeWords = true).conflictWords)
        assertEquals(StudyPending(), queue.status("other", includeWords = true))
        val item = queue.status("test", includeWords = true).heldDuplicates.first()
        assertEquals(context.sentence, item.sentence)
        assertFalse(queue.discardConflict("other", item))
        assertFalse(queue.discardConflict("test", item.copy(id = "../" + item.id)))
        assertFalse(queue.discardConflict("test", item.copy(word = "月")))
        assertTrue(queue.discardConflict("test", item))
        assertFalse(queue.discardConflict("test", item))
        assertEquals(words.drop(1), restart().status("test", includeWords = true).conflictWords)
        assertEquals(4, store.puts)
        assertEquals(4, store.keys().size)
    }

    @Test fun uploadStatusReflectsEachReceiptBeforeTheNextDeliveryFinishes() = runBlocking<Unit> {
        val store = ContentAddressedKv()
        val queue = restart()
        val blocked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val remote = object : HttpSyncKvTransport by store {
            override suspend fun getBounded(key: String, maxBytes: Int): moe.sui.booksync.HttpSyncKvFetched? {
                if (store.puts == 1) {
                    blocked.complete(Unit)
                    release.await()
                }
                return store.getBounded(key, maxBytes)
            }
        }
        val second = studyNote(payload.copy(expression = "橋"), context, defaults, null, null, null, null)
        assertFalse(queue.add(remote, note(), tryNow = false))
        assertFalse(queue.add(remote, second, tryNow = false))
        val before = queue.changes.value
        val worker = launch { assertTrue(queue.flush(remote)) }
        try {
            withTimeout(3000) { blocked.await() }
            assertTrue(queue.changes.value > before)
            assertEquals(1, queue.status("test").queued)
        } finally {
            release.complete(Unit)
        }
        worker.join()
        assertEquals(StudyPending(), queue.status("test"))
    }

    @Test fun secondTapPersistsEvenWhileTheRecoveryWorkerIsStuckWithoutConnectivity() = runBlocking<Unit> {
        val store = ContentAddressedKv()
        val blocked = CompletableDeferred<Unit>()
        val unreachable = object : HttpSyncKvTransport by store {
            override suspend fun getBounded(key: String, maxBytes: Int): Nothing {
                blocked.complete(Unit)
                awaitCancellation()
            }
        }
        val queue = restart()
        assertFalse(queue.add(unreachable, note(), tryNow = false))
        assertFalse(blocked.isCompleted) // A known-offline tap should not need a single HTTP call.
        val worker = launch { queue.flush(unreachable) }
        try {
            withTimeout(2000) { blocked.await() }
            val second = studyNote(payload.copy(expression = "橋"), context, defaults, null, null, null, null)
            assertFalse(withTimeout(1000) { queue.add(unreachable, second) })
            assertEquals(StudyPending(queued = 2), queue.status("test"))
        } finally {
            worker.cancelAndJoin()
        }
        assertTrue(restart().flush(store))
        assertEquals(2, store.puts)
        assertEquals(StudyPending(), restart().status("test"))
    }

    @Test fun durableCompleteCardUploadsAfterRestartOnlyForTheOriginalAccount() = runBlocking<Unit> {
        val account = ContentAddressedKv("first")
        val offline = object : HttpSyncKvTransport by account {
            override suspend fun getBounded(key: String, maxBytes: Int): Nothing = throw java.io.IOException("offline")
        }
        val card = studyNote(payload, context, defaults, video, byteArrayOf(6), byteArrayOf(7), null)
        assertFalse(restart().add(offline, card))
        assertEquals(StudyPending(queued = 1), restart().status("first"))
        assertTrue(account.keys().isEmpty())
        val other = ContentAddressedKv("other")
        assertTrue(restart().flush(other))
        assertTrue(other.keys().isEmpty())
        assertFalse(restart().flush(offline))
        assertTrue(restart().flush(account))
        val uploaded = Json.decodeFromString<StudyRecord>(account.body("study/v1/notes/" + card.id).decodeToString())
        assertEquals(card, uploaded)
        assertEquals(StudyPending(), restart().status("first"))
        assertTrue(restart().flush(account))
        assertEquals(1, account.puts)
    }

    @Test fun lostAcknowledgementFollowedByProcessDeathKeepsTheSameRandomDuplicateId() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
        assertTrue(restart().add(kv, note()))
        val lost = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?): HttpSyncKvWriteResponse {
                kv.putIfUnchanged(key, contentType, body, expectedEtag)
                throw java.io.IOException("interrupted after write")
            }
        }
        assertFalse(restart().add(lost, note().copy(meaning = "another sense")))
        // The prior write really succeeded, so a policy change should never cause a conflict or a third card.
        kv.put("study/v1/duplicates", "application/json", "false".toByteArray())
        assertTrue(restart().flush(kv))
        assertEquals(StudyPending(), restart().status("test"))
        assertEquals(2, kv.keys().count { it.startsWith("study/v1/notes/") })
        assertEquals(2, kv.putKeys.count { it.startsWith("study/v1/notes/") })
    }

    @Test fun offlineCollisionStaysVisibleUntilAnExplicitRetryWithPermission() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        kv.failPuts = { true }
        assertFalse(restart().add(kv, note().copy(meaning = "offline")))
        kv.failPuts = { false }
        val other = note().copy(meaning = "remote")
        assertTrue(restart().add(kv, other))
        assertTrue(restart().flush(kv))
        assertEquals(StudyPending(conflicts = 1), restart().status("test"))
        assertTrue(restart().flush(kv, retryConflicts = true))
        assertEquals(StudyPending(conflicts = 1), restart().status("test"))
        kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
        assertTrue(restart().flush(kv))
        assertEquals(StudyPending(conflicts = 1), restart().status("test"))
        assertTrue(restart().flush(kv, retryConflicts = true))
        assertEquals(StudyPending(), restart().status("test"))
        val original = Json.decodeFromString<StudyRecord>(kv.body("study/v1/notes/" + other.id).decodeToString())
        assertEquals(other, original)
        assertEquals(2, kv.keys().count { it.startsWith("study/v1/notes/") })
    }

    @Test fun permittedCanonicalCollisionAfterRestartFallsBackOnceAndJournalsTheCopyBeforePut() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
        val local = note().copy(meaning = "offline")
        kv.failPuts = { true }
        assertFalse(restart().add(kv, local))
        kv.failPuts = { false }
        val other = note().copy(meaning = "remote")
        assertTrue(restart().add(kv, other))
        val canonical = "study/v1/notes/" + other.id
        val lost = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                assertNotEquals(canonical, key)
                val journal = temp.root.walk().single { it.extension == "pending" }
                assertEquals(key.substringAfterLast('/'), journal.nameWithoutExtension.substringAfter('.'))
                kv.putIfUnchanged(key, contentType, body, expectedEtag)
                throw java.io.IOException("lost duplicate acknowledgement")
            }
        }
        assertFalse(restart().flush(lost))
        val writes = kv.puts
        assertTrue(restart().flush(kv))
        assertEquals(writes, kv.puts)
        assertEquals(StudyPending(), restart().status("test"))
        val copy = kv.keys().single { it.startsWith("study/v1/notes/") && it != canonical }
        assertEquals(other, Json.decodeFromString<StudyRecord>(kv.body(canonical).decodeToString()))
        assertEquals(local.copy(id = copy.substringAfterLast('/')), Json.decodeFromString<StudyRecord>(kv.body(copy).decodeToString()))
    }

    @Test fun immediateAllowedCollisionRetriesCanonicalKeyOnceButNeverRerollsACopy() = runBlocking<Unit> {
        for (status in listOf(409, 412)) for (collisionOnCopy in listOf(false, true)) {
            val kv = ContentAddressedKv()
            kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
            val canonical = "study/v1/notes/" + note().id
            val calls = mutableListOf<String>()
            val racing = object : HttpSyncKvTransport by kv {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    calls += key
                    assertTrue(calls.size <= 2)
                    assertNull(expectedEtag)
                    if (key == canonical || collisionOnCopy) {
                        kv.put(key, contentType, "remote".toByteArray())
                        throw HttpSyncException("conflict", status)
                    }
                    return kv.putIfUnchanged(key, contentType, body, expectedEtag)
                }
            }
            val result = runCatching { restart().add(racing, note()) }
            if (collisionOnCopy) assertTrue(result.exceptionOrNull() is DuplicateStudyWord)
            else assertTrue(result.getOrThrow())
            assertEquals(2, calls.size)
            assertEquals(canonical, calls.first())
            assertNotEquals(canonical, calls.last())
            assertEquals("remote", kv.body(canonical).decodeToString())
            assertEquals(StudyPending(), restart().status("test"))
        }
    }

    @Test fun preferenceReadErrorsKeepTheWholeBacklogPending() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        assertFalse(restart().add(kv, note(), tryNow = false))
        val second = studyNote(payload.copy(expression = "橋"), context, defaults, null, null, null, null)
        assertFalse(restart().add(kv, second, tryNow = false))
        for (status in listOf(400, 413, 422)) {
            var reads = 0
            val unavailable = object : HttpSyncKvTransport by kv {
                override suspend fun getBounded(key: String, maxBytes: Int): Nothing {
                    assertEquals("study/v1/duplicates", key)
                    reads++
                    throw HttpSyncException("failed preference read", status)
                }
            }
            assertFalse(restart().flush(unavailable))
            assertEquals(1, reads)
            assertEquals(StudyPending(queued = 2), restart().status("test"))
        }
        assertTrue(restart().flush(kv))
        assertEquals(2, kv.puts)
    }

    @Test fun readFailureWhileVerifyingAnOpaqueReceiptNeverRejectsTheCommittedNote() = runBlocking<Unit> {
        val kv = ContentAddressedKv(opaqueEtags = true)
        assertFalse(restart().add(kv, note(), tryNow = false))
        val unavailable = object : HttpSyncKvTransport by kv {
            override suspend fun getBounded(key: String, maxBytes: Int): moe.sui.booksync.HttpSyncKvFetched? {
                if (kv.puts > 0) throw HttpSyncException("failed verification read", 422)
                return kv.getBounded(key, maxBytes)
            }
        }
        assertFalse(restart().flush(unavailable))
        assertEquals(StudyPending(queued = 1), restart().status("test"))
        assertTrue(restart().flush(kv))
        assertEquals(1, kv.puts)
        assertEquals(StudyPending(), restart().status("test"))
    }

    @Test fun aCorruptOrRejectedItemDoesNotBlockTheRestOfTheQueue() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        kv.failPuts = { true }
        assertFalse(restart().add(kv, note().copy(created = 101)))
        val corrupted = temp.root.walk().single { it.extension == "pending" }
        corrupted.writeText(corrupted.readText().replace("to come", "changed"))
        for ((time, word) in listOf(102L to "猫", 103L to "本")) {
            val next = studyNote(payload.copy(expression = word), context, defaults, null, null, null, null)
            assertFalse(restart().add(kv, next.copy(created = time)))
        }
        kv.failPuts = { false }
        val rejectedKey = "study/v1/notes/" + studyNoteId("猫")
        val rejecting = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?): HttpSyncKvWriteResponse {
                if (key == rejectedKey) throw moe.sui.booksync.HttpSyncException("invalid attachment", 422)
                return kv.putIfUnchanged(key, contentType, body, expectedEtag)
            }
        }
        assertTrue(restart().flush(rejecting))
        assertEquals(listOf("猫"), restart().status("test", includeWords = true).failedWords)
        assertEquals(StudyPending(failed = 2), restart().status("test"))
        assertEquals(setOf("study/v1/notes/" + studyNoteId("本")), kv.keys())
        assertTrue(restart().flush(kv, retryConflicts = true))
        assertEquals(StudyPending(failed = 1), restart().status("test"))
        assertTrue(rejectedKey in kv.keys())
    }

    @Test fun largerRemoteNoteDoesNotBlockAQueuedSuccessorAfterRestart() = runBlocking<Unit> {
        val store = ContentAddressedKv()
        store.failPuts = { true }
        val first = note().copy(created = 101)
        assertFalse(restart().add(store, first)) // The destination is already journaled.
        store.failPuts = { false }
        val key = "study/v1/notes/" + first.id
        val remote = ByteArray(STUDY_NOTE_BYTES + 1)
        store.put(key, "application/json", remote)
        val next = studyNote(payload.copy(expression = "橋"), context, defaults, null, null, null, null)
        assertFalse(restart().add(store, next.copy(created = 102), tryNow = false))

        assertTrue(restart().flush(store))
        assertEquals(StudyPending(conflicts = 1), restart().status("test"))
        assertArrayEquals(remote, store.body(key))
        assertTrue("study/v1/notes/" + next.id in store.keys())
    }

    @Test fun competingAndAcknowledgedNoteCreatesHandleBothConflictCodes() = runBlocking<Unit> {
        for (status in listOf(409, 412)) for (same in listOf(false, true)) {
            val store = ContentAddressedKv()
            val racing = object : HttpSyncKvTransport by store {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    assertNull(expectedEtag)
                    store.put(key, contentType, if (same) body else ByteArray(STUDY_NOTE_BYTES + 1))
                    throw HttpSyncException("conflict", status)
                }
            }
            val outcome = runCatching { restart().add(racing, note()) }
            if (same) assertTrue(outcome.getOrThrow())
            else assertTrue(outcome.exceptionOrNull() is DuplicateStudyWord)
            assertEquals(1, store.puts)
            assertEquals(StudyPending(), restart().status("test"))
        }
    }

    @Test fun reviewRetriesOnlyConfirmTheSameEventAndDoNotOverwriteAnotherRating() = runBlocking<Unit> {
        val id = "b7ac9780-96ee-4080-9df7-66fcd14ea941"
        val key = "study/v1/events/" + id
        val grade = """{"v":1,"id":"$id","type":"rate","card":"a","time":10,"rating":3}"""
        for (status in listOf(409, 412)) {
            val store = ContentAddressedKv(opaqueEtags = true)
            val transport = object : HttpSyncKvTransport by store {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    assertNull(expectedEtag)
                    if (key in store.keys()) throw HttpSyncException("conflict", status)
                    store.putIfUnchanged(key, contentType, body, expectedEtag)
                    throw java.io.IOException("lost reply")
                }
            }
            val bridge = StudyBridge(transport, "test")
            assertTrue(runCatching { bridge.run("put", key, grade) }.exceptionOrNull() is java.io.IOException)
            assertEquals(true, bridge.run("put", key, grade))
            val changed = grade.replace("\"rating\":3", "\"rating\":1")
            assertTrue(runCatching { bridge.run("put", key, changed) }.isFailure)
            assertEquals(1, store.puts)
            assertArrayEquals(grade.toByteArray(), store.body(key))
        }
    }

    @Test fun duplicatePreferenceRemainsMutableAndNewReviewsVerifyTheirReceipts() = runBlocking<Unit> {
        val kv = ContentAddressedKv(opaqueEtags = true)
        val bridge = StudyBridge(kv, "test")
        val policy = "study/v1/duplicates"
        for (value in listOf("true", "false")) assertEquals(true, bridge.run("put", policy, value))
        assertEquals("false", kv.body(policy).decodeToString())
        val id = "db7b4025-4385-437f-8756-6865a6677efd"
        val key = "study/v1/events/" + id
        val event = """{"v":1,"id":"$id","type":"undo","time":20,"target":"a"}"""
        assertEquals(true, bridge.run("put", key, event))
        assertArrayEquals(event.toByteArray(), kv.body(key))
        val falseReceipt = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?) =
                HttpSyncKvWriteResponse(key, "", "opaque", body.size.toLong(), contentType)
        }
        val other = event.replace("\"time\":20", "\"time\":30")
        assertTrue(runCatching { StudyBridge(falseReceipt, "test").run("put", key, other) }.isFailure)
    }

    @Test fun malformedOrOversizedCardsAndOnlineDuplicatesNeverEnterQueue() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        for (bad in listOf(note().copy(source = "video"), note().copy(source = "manga"),
            note().copy(meaning = "x".repeat(STUDY_NOTE_BYTES)))) {
            assertTrue(runCatching { restart().add(kv, bad) }.isFailure)
        }
        assertTrue(kv.keys().isEmpty())
        assertTrue(restart().add(kv, note()))
        assertTrue(runCatching { restart().add(kv, note()) }.exceptionOrNull() is DuplicateStudyWord)
        assertEquals(StudyPending(), restart().status("test"))
        assertEquals(1, kv.puts)
    }

    private val payload = AnkiMiningPayload(
        expression = "来る", reading = "くる", matched = "来た", glossaryFirst = "to come", glossary = "to arrive",
    )
    private val context = AnkiMiningContext("猫が来た", sentenceOffset = 2)
    private val video = AnkiVideoFields("猫が来た", "video", "猫[ねこ]が 来[き]た", "A cat came.")
    private val defaults = AnkiSettings()
    private fun note() = studyNote(payload, context, defaults, null, null, null, null)

    @Test fun stableIdTrimsAndNormalizesComposedJapanese() {
        assertEquals("e3b21956ce958d2599e4e122f5395b8bb776552bd4ceae0c6bec80e4f73a2905", studyNoteId(" か\u3099 "))
        assertEquals(studyNoteId("か\u3099"), studyNoteId("が"))
    }

    @Test fun studyDoesNotRequireAnkiDroidOrAnkiConnectCatalog() {
        val cloud = AnkiUiState(settings = defaults.copy(allowDupes = true), cardDestination = CardDestination("fixture", true))
        assertTrue(cloud.popupSettings.isConfigured)
        assertTrue(cloud.popupSettings.needsSasayakiAudio)
        assertTrue(cloud.popupSettings.needsAudio)
        assertFalse(cloud.popupSettings.allowDupes)
        assertFalse(cloud.popupSettings.useAnkiConnect)
        assertFalse(cloud.copy(cardDestination = CardDestination("fixture", false)).popupSettings.isConfigured)
    }

    @Test fun studyMeaningUsesTheEscapedExcerptThenChosenDictionaryBeforeFallingBack() {
        val chosen = payload.copy(
            selectedDictionary = "B [2026-01-01]",
            singleGlossaries = mapOf("A" to "first", "B" to "<em>chosen</em>", "C" to "  "),
        )
        fun card(input: AnkiMiningPayload) = studyNote(input, context, defaults, null, null, null, null)
        val excerpt = card(chosen.copy(popupSelectionText = "a < b & c\n[sound:test.mp3]"))
        assertEquals("a &lt; b &amp; c<br>&#91;sound:test.mp3]", excerpt.meaning)
        assertEquals(excerpt.meaning, excerpt.fields["MainDefinition"])
        assertEquals(excerpt.meaning, excerpt.fields["SelectionText"])
        assertEquals(payload.glossary, excerpt.fields["Glossary"])
        val dictionary = card(chosen.copy(popupSelectionText = " \n"))
        assertEquals("<em>chosen</em>", dictionary.meaning)
        assertEquals(dictionary.meaning, dictionary.fields["MainDefinition"])
        assertFalse("SelectionText" in dictionary.fields)
        assertEquals(payload.glossary, dictionary.fields["Glossary"])
        assertEquals(payload.glossaryFirst, card(chosen.copy(selectedDictionary = "C")).meaning)
        assertEquals(payload.glossary, card(chosen.copy(selectedDictionary = "missing", glossaryFirst = " ")).meaning)
    }

    @Test fun bothVideoMediaRequiredAndMappedWithTheSameSentence() {
        val frame = byteArrayOf(5, 10)
        val clip = byteArrayOf(6, 11)
        val voice = byteArrayOf(7, 12)
        val card = studyNote(payload, context, defaults, video, frame, clip, voice)
        assertEquals("video", card.source)
        assertEquals("video", card.fields["DocumentTitle"])
        assertEquals("猫が<b>来た</b>", card.fields["Sentence"])
        assertEquals(video.translation, card.fields["SentenceTranslation"])
        assertEquals(video.readings, card.fields["SentenceFurigana"])
        assertEquals(3, card.media.size)
        for ((field, expected) in mapOf("Picture" to frame, "SentenceAudio" to clip, "ExpressionAudio" to voice)) {
            val attachment = card.media.single { it.name in card.fields.getValue(field) }
            assertArrayEquals(expected, Base64.getDecoder().decode(attachment.data))
            assertEquals(if (field == "Picture") "image/jpeg" else "audio/mp4", attachment.mime)
        }
        assertThrows(StudySaveFailure::class.java) { studyNote(payload, context, defaults, video, null, clip, voice) }
        assertThrows(StudySaveFailure::class.java) { studyNote(payload, context, defaults, video, frame, null, voice) }
        assertThrows(StudySaveFailure::class.java) {
            studyNote(payload, context, defaults, video, frame, ByteArray(STUDY_SOUND_BYTES + 1), voice)
        }
    }

    @Test fun originalMangaBoxFollowsSourceIndexNotFilteredArrayOrDisplayedSize() {
        val box = MokuroTextBox(3, 40, 60, 80, 70, true, listOf("来た"), blockIndex = 7, originalFontSize = 15)
        val page = MokuroPage(2, "images/3.jpg", 100, 130, listOf(box))
        val book = MokuroBook("Book", listOf(page), null)
        assertEquals(BubbleCrop("images/3.jpg", 0, 25, 78, 130, 100, 130), bubbleCrop(book, "p2b7"))
        assertNull(bubbleCrop(book, "p2b0"))
        assertNull(bubbleCrop(book, "../p2b7"))
        val manga = context.copy(mangaBubble = { null })
        assertThrows(StudySaveFailure::class.java) { studyNote(payload, manga, defaults, null, null, null, null) }
        assertThrows(StudySaveFailure::class.java) {
            studyNote(payload, manga, defaults, null, ByteArray(STUDY_PICTURE_BYTES + 1), null, null)
        }
        val card = studyNote(payload, manga, defaults, null, byteArrayOf(1), null, null)
        assertEquals("manga", card.source)
        assertTrue(card.media.single().name in card.fields.getValue("Picture"))
    }

    @Test fun duplicateAcrossDevicesOrConcurrentCreateNeverReplacesTheFirstCard() = runBlocking<Unit> {
        val transport = ContentAddressedKv()
        val client = BookSyncMining()
        val first = note()
        assertFalse(client.isDuplicate(transport, first.word))
        client.save(transport, first)
        val key = "study/v1/notes/" + first.id
        assertEquals(first, Json.decodeFromString<StudyRecord>(transport.body(key).decodeToString()))
        assertTrue(client.isDuplicate(transport, first.word))
        val secondDevice = BookSyncMining()
        assertTrue(secondDevice.isDuplicate(transport, first.word))
        val error = runCatching { secondDevice.save(transport, first.copy(meaning = "replacement")) }.exceptionOrNull()
        assertTrue(error is DuplicateStudyWord)
        assertEquals(1, transport.puts)
        assertEquals(first, Json.decodeFromString<StudyRecord>(transport.body(key).decodeToString()))
    }

    @Test fun knownImportedWordsStayWithTheirOwnAccountAndCannotBeMinedTwice() = runBlocking<Unit> {
        val client = BookSyncMining()
        val first = ContentAddressedKv("one")
        val second = ContentAddressedKv("two")
        val card = note()
        first.put("study/v1/known", "application/json", ("[\"" + card.id + "\"]").toByteArray())
        assertTrue(client.isDuplicate(first, card.word))
        assertTrue(client.isDuplicate(first, card.word))
        assertEquals(2, first.gets) // Imported set and duplicate preference, both cached.
        assertFalse(client.isDuplicate(second, card.word))
        assertTrue(runCatching { client.save(first, card) }.exceptionOrNull() is DuplicateStudyWord)
        assertEquals(setOf("study/v1/known"), first.keys())
        client.save(second, card)
        assertTrue(client.isDuplicate(second, card.word))
    }

    @Test fun verifiesThePersistedBodyForOpaqueReceiptsAndRejectsFalseAcknowledgement() = runBlocking<Unit> {
        val client = BookSyncMining()
        val opaque = ContentAddressedKv(opaqueEtags = true)
        client.save(opaque, note())
        assertEquals(1, opaque.keys().size)
        val lost = object : HttpSyncKvTransport by ContentAddressedKv("other") {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?) =
                HttpSyncKvWriteResponse(key, "", "opaque", body.size.toLong(), contentType)
        }
        assertTrue(runCatching { client.save(lost, note()) }.exceptionOrNull() is IllegalStateException)
        assertFalse(client.isDuplicate(lost, note().word))
    }

    @Test fun freshPreflightProtectsAgainstAnOldServerIgnoringCreationConditions() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        val client = BookSyncMining()
        val card = note()
        assertFalse(client.isDuplicate(kv, card.word))
        val key = "study/v1/notes/" + card.id
        kv.put(key, "application/json", byteArrayOf(3))
        val old = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?) =
                kv.put(key, contentType, body)
        }
        assertTrue(runCatching { client.save(old, card) }.exceptionOrNull() is DuplicateStudyWord)
        assertArrayEquals(byteArrayOf(3), kv.body(key))
    }

    @Test fun duplicatePermissionAppliesToImportedAndPreviouslyMinedWords() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        val client = BookSyncMining()
        kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
        val first = note()
        client.save(kv, first)
        assertTrue("study/v1/notes/" + first.id in kv.keys())
        assertFalse(client.isDuplicate(kv, first.word))
        val second = note().copy(meaning = "another sense")
        client.save(kv, second)
        client.save(kv, second) // a retry is not an explicit new Add
        val keys = kv.keys().filter { it.startsWith("study/v1/notes/") }
        assertEquals(2, keys.size)
        val other = keys.single { it != "study/v1/notes/" + first.id }
        assertTrue(other.substringAfterLast('/').matches(Regex("[a-f0-9]{64}")))
        val extra = Json.decodeFromString<StudyRecord>(kv.body(other).decodeToString())
        assertEquals(other.substringAfterLast('/'), extra.id)
        assertEquals("another sense", extra.meaning)
        // Server policy wins even during the advisory popup cache window.
        kv.put("study/v1/duplicates", "application/json", "false".toByteArray())
        assertTrue(runCatching { client.save(kv, note()) }.exceptionOrNull() is DuplicateStudyWord)
        val imported = ContentAddressedKv("other")
        imported.put("study/v1/known", "application/json", ("[\"" + first.id + "\"]").toByteArray())
        imported.put("study/v1/duplicates", "application/json", "true".toByteArray())
        assertFalse(client.isDuplicate(imported, first.word))
        client.save(imported, note())
        val key = imported.keys().single { it.startsWith("study/v1/notes/") }
        assertNotEquals(first.id, key.substringAfterLast('/'))
    }

    @Test fun losingDuplicateAcknowledgementRetriesTheSameKey() = runBlocking<Unit> {
        val client = BookSyncMining()
        val kv = ContentAddressedKv()
        kv.put("study/v1/duplicates", "application/json", "true".toByteArray())
        client.save(kv, note())
        val lostAck = object : HttpSyncKvTransport by kv {
            override suspend fun putIfUnchanged(key: String, contentType: String, body: ByteArray, expectedEtag: String?): HttpSyncKvWriteResponse {
                kv.putIfUnchanged(key, contentType, body, expectedEtag)
                error("lost acknowledgement")
            }
        }
        val second = note()
        assertTrue(runCatching { client.save(lostAck, second) }.isFailure)
        client.save(kv, second)
        assertEquals(2, kv.keys().count { it.startsWith("study/v1/notes/") })
        assertEquals(2, kv.putKeys.count { it.startsWith("study/v1/notes/") })
    }

    @Test fun malformedDuplicatePermissionNeverAuthorizesAnUpload() = runBlocking<Unit> {
        val kv = ContentAddressedKv()
        kv.put("study/v1/duplicates", "application/json", "TRUE".toByteArray())
        assertTrue(runCatching { BookSyncMining().save(kv, note()) }.isFailure)
        assertEquals(setOf("study/v1/duplicates"), kv.keys())
    }

    @Test fun interruptedPutLeavesRetryAvailable() = runBlocking<Unit> {
        val client = BookSyncMining()
        val kv = ContentAddressedKv()
        val card = note()
        kv.failPuts = { true }
        assertTrue(runCatching { client.save(kv, card) }.isFailure)
        assertFalse(client.isDuplicate(kv, card.word))
        kv.failPuts = { false }
        client.save(kv, card)
        assertTrue(client.isDuplicate(kv, card.word))
    }
}
