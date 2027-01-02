package moe.antimony.hoshi.features.anki

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.enableEdgeToEdge
import moe.antimony.hoshi.ui.theme.HoshiReaderTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import moe.antimony.hoshi.features.report.BugReport
import moe.antimony.hoshi.features.report.BugReportForm
import moe.antimony.hoshi.features.report.ReportResult
import moe.antimony.hoshi.features.report.ReportArea
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import moe.antimony.hoshi.HoshiApplication
import moe.antimony.hoshi.LocalHoshiAppContainer
import moe.antimony.hoshi.R
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.features.sync.http.HttpSyncKvFetched
import moe.antimony.hoshi.features.sync.http.HttpSyncKvKeyMeta
import moe.antimony.hoshi.features.sync.http.HttpSyncKvList
import moe.antimony.hoshi.features.sync.http.HttpSyncKvTransport
import moe.antimony.hoshi.features.sync.http.HttpSyncKvWriteResponse
import moe.sui.anki.StudyNote as CoreStudyNote
import moe.sui.booksync.StudyBridge
import moe.sui.booksync.BookSyncMining
import moe.sui.booksync.StudyOutbox
import moe.sui.booksync.StudyPending
import moe.sui.booksync.studyNoteId
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Runs the bundled reviewer, native bridge and real WebView IndexedDB without an account or network. */
class StudyScreenInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun screenshotReportKeepsTheOpenAnswerAndRequiresAnExplicitSubmission() {
        val server = Fixture(lesson = true)
        val bridge = StudyBridge(server, UUID.randomUUID().toString())
        val container = (compose.activity.application as HoshiApplication).appContainer
        val current = mutableStateOf(true)
        val sent = CopyOnWriteArrayList<BugReport>()
        compose.runOnUiThread { compose.activity.enableEdgeToEdge() }
        compose.setContent {
            CompositionLocalProvider(LocalHoshiAppContainer provides container) {
                HoshiReaderTheme {
                    StudyPage(bridge, isCurrent = { current.value }, reportDialog = { image, close ->
                        BugReportForm(
                            available = true,
                            send = { report ->
                                sent.add(report)
                                ReportResult.Sent
                            },
                            close = close, initialArea = ReportArea.Anki, initialScreenshot = image,
                        )
                    }) {}
                }
            }
        }
        waitFor("document.getElementById('offline')?.textContent === 'Ready offline' && !document.getElementById('sync').disabled")
        expectVisible(".deckname")
        captureStudy("01-decks")
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.question .word rt')?.textContent === 'はし'")
        expectVisible(".question .word")
        captureStudy("02-front")
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.answer')?.textContent.includes('bridge') && document.querySelectorAll('.grade').length === 4")
        expectVisible(".answer .meaning")
        captureStudy("03-answer")
        js("document.getElementById('more').click()")
        waitFor("document.getElementById('report')?.getBoundingClientRect().height > 0")
        expectVisible("#report")
        captureStudy("04-more")
        js("document.getElementById('report').click()")
        val preview = compose.activity.getString(R.string.report_preview)
        compose.waitUntil(10000) { compose.onAllNodesWithContentDescription(preview).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, server.saved.get())
        assertEquals("0", js("document.getElementById('report')?.getBoundingClientRect().height"))
        compose.onNodeWithText(compose.activity.getString(R.string.report_send)).assertIsDisplayed().assertIsEnabled()
        captureStudy("05-report")
        assertTrue(sent.isEmpty())
        compose.onNodeWithText(compose.activity.getString(R.string.report_send)).performClick()
        compose.waitUntil(5000) { sent.isNotEmpty() }
        compose.onNodeWithText(compose.activity.getString(R.string.report_sent)).assertIsDisplayed()
        val report = sent.single()
        assertEquals(ReportArea.Anki, report.area)
        assertTrue(report.ready)
        val bytes = checkNotNull(report.screenshot)
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        assertTrue(image.width > 100 && image.height > 100)
        image.recycle()
        captureStudy("10-receipt")
        compose.onNodeWithText(compose.activity.getString(R.string.action_done)).performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithContentDescription(preview).fetchSemanticsNodes().isEmpty() }
        waitFor("document.querySelector('.answer')?.textContent.includes('bridge') && document.querySelectorAll('.grade').length === 4")
        expectVisible(".answer .meaning")
        assertEquals(1, sent.size)
        assertEquals(0, server.saved.get())
        // A delayed message from the previous route cannot start a report.
        current.value = false
        js("""(() => {
            const respond = window.SeiunCards.onmessage;
            window.SeiunCards.onmessage = message => {
                const data = JSON.parse(message.data);
                if (data.id === 'hidden') window.hiddenResult = data.result;
                else respond(message);
            };
            window.SeiunCards.postMessage(JSON.stringify({op:'report',id:'hidden',key:'',value:''}));
        })()""")
        waitFor("window.hiddenResult === false")
        assertTrue(compose.onAllNodesWithContentDescription(preview).fetchSemanticsNodes().isEmpty())
        assertEquals(0, server.saved.get())
        current.value = true
        server.offline = true
        js("document.querySelector('button.grade.g3').click()")
        waitFor("document.querySelector('.overview') && document.getElementById('notice').textContent.includes('offline')")
        captureStudy("06-offline")
        assertEquals(0, server.saved.get())
    }

    @Test fun offlineMinedCardSurvivesRecreatingTheNativeQueueThenUploadsExactlyOnce() = runBlocking<Unit> {
        val server = Fixture()
        val note = studyNote(AnkiMiningPayload("猫", glossaryFirst = "cat"), AnkiMiningContext("猫だ。"),
            AnkiSettings(), null, null, null, null)
        val dir = compose.activity.noBackupFilesDir.resolve("study-test-" + UUID.randomUUID())
        fun restart() = StudyOutbox(dir, BookSyncMining())
        try {
            server.offline = true
            assertFalse(restart().add(server, note))
            assertEquals(StudyPending(queued = 1), restart().status(server.cacheIdentity))
            assertEquals(0, server.saved.get())
            server.offline = false
            assertTrue(restart().flush(server))
            assertEquals(StudyPending(), restart().status(server.cacheIdentity))
            assertTrue(restart().flush(server))
            assertEquals(1, server.saved.get())
            assertEquals(Json.encodeToString(note), server.values.getValue("study/v1/notes/" + note.id).decodeToString())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun importedImageIsCachedBeforeFirstStudyAndAvailableAfterOfflineColdOpen() {
        val server = Fixture(imported = true)
        val account = UUID.randomUUID().toString()
        val open = mutableStateOf(true)
        compose.setContent {
            if (open.value) {
                val bridge = androidx.compose.runtime.remember { StudyBridge(server, account) }
                StudyPage(bridge) { open.value = false }
            }
        }
        waitForReady()
        assertEquals(2, server.imageRequests.get())
        // Simulate a lost connection and a fresh WebView before this image has ever been revealed.
        server.offline = true
        closeAndReopen(open)
        waitForReady()
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.question .word')?.textContent.includes('猫')")
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.answer img')?.naturalWidth === 13")
        assertEquals("7", js("document.querySelector('.answer img').naturalHeight"))
        assertEquals(2, server.imageRequests.get())
    }

    private fun waitForReady() {
        waitFor("document.querySelector('.deckname')?.textContent.includes('Fixture') && " +
            "document.getElementById('offline')?.textContent === 'Ready offline' && !document.getElementById('sync').disabled")
    }

    private fun closeAndReopen(open: androidx.compose.runtime.MutableState<Boolean>) {
        js("document.getElementById('back').click()")
        compose.waitUntil(5000) { !open.value }
        compose.waitForIdle()
        compose.runOnUiThread { open.value = true }
    }

    @Test fun offlineRatingSurvivesNativeCloseAndReopenThenSyncsOnce() {
        val server = Fixture()
        val bridge = StudyBridge(server, UUID.randomUUID().toString())
        val open = mutableStateOf(true)
        compose.setContent { if (open.value) StudyPage(bridge) { open.value = false } }
        waitForReady()
        server.offline = true
        closeAndReopen(open)
        waitForReady()
        assertEquals("1", js("document.querySelector('.deck .new').textContent"))
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.question .word')?.textContent.includes('本')")
        js("document.querySelector('#buttons .primary').click()")
        waitFor("document.querySelector('.answer')?.textContent.includes('book') && document.querySelectorAll('.grade').length === 4")
        waitFor("document.querySelector('.answer img')?.naturalWidth === 13")
        // Leave activation to the focused button. A document shortcut must never grade Good here.
        assertEquals("true", js("document.querySelector('button.grade.g3').dispatchEvent(" +
            "new KeyboardEvent('keydown',{key:'Enter',bubbles:true,cancelable:true}))"))
        js("document.querySelector('button.grade.g3').click()")
        waitFor("document.querySelector('.overview') && document.getElementById('notice').textContent.includes('offline')")
        assertEquals(0, server.saved.get())
        js("document.getElementById('back').click()")
        waitFor("document.querySelector('.deckname')")
        closeAndReopen(open)
        // No data is reachable, including the manifest. Only IndexedDB can restore the card.
        waitFor("document.querySelector('.deckname') && !document.getElementById('sync').disabled")
        assertEquals("000", js("document.querySelector('.deck .counts').textContent"))
        assertEquals(0, server.saved.get())
        server.offline = false
        js("document.getElementById('sync').click()")
        compose.waitUntil(10000) { server.saved.get() == 1 }
        waitFor("!document.getElementById('sync').disabled && document.getElementById('notice').hidden")
        val event = JSONObject(server.values.entries.single { it.key.startsWith("study/v1/events/") }.value.decodeToString())
        assertEquals("rate", event.getString("type"))
        assertEquals("m-" + studyNoteId("本"), event.getString("card"))
        assertEquals(4, event.getInt("rating"))
        assertTrue(event.getLong("due") > event.getLong("time"))
        js("document.getElementById('sync').click()")
        waitFor("!document.getElementById('sync').disabled")
        assertEquals(1, server.saved.get())
        assertEquals("000", js("document.querySelector('.deck .counts').textContent"))
    }

    @Test fun bridgeDoesNotExposeCredentialsOrNonStudyResources() = runBlocking<Unit> {
        val server = Fixture()
        val bridge = StudyBridge(server, "private-test-id")
        assertEquals("private-test-id", bridge.run("identity", "", ""))
        val since = "2027-01-01T12:00:00Z"
        val rows = bridge.run("list", "study/v1/notes/", since) as org.json.JSONArray
        assertEquals(since, server.requestedSince)
        assertTrue(rows.getJSONObject(0).has("lastModified"))
        bridge.run("list", "study/v1/events/", "")
        assertNull(server.requestedSince)
        for ((op, key) in listOf(
            "list" to "books/", "get" to "books/key", "get" to "study/v1/data/../../books",
            "put" to "study/v1/manifest", "put" to "study/v1/events/" + UUID.randomUUID(),
            "delete" to "study/v1/manifest",
        )) {
            assertTrue(runCatching { bridge.run(op, key, "{}") }.isFailure)
        }
        assertEquals(0, server.saved.get())
    }

    @Test fun duplicateSwitchAcceptsOnlyBooleansAndRefreshesTheMiningButton() = runBlocking<Unit> {
        val server = Fixture()
        val bridge = StudyBridge(server, "fixture")
        val mining = BookSyncMining()
        val key = "study/v1/duplicates"
        assertTrue(mining.isDuplicate(server, "本"))
        for (bad in listOf("\"true\"", "TRUE", "1", "{}", "true ", "")) {
            assertTrue(runCatching { bridge.run("put", key, bad) }.isFailure)
        }
        assertEquals(true, bridge.run("put", key, "true"))
        assertEquals("dHJ1ZQ==", bridge.run("get", key, ""))
        assertFalse(mining.isDuplicate(server, "本"))
        assertEquals(true, bridge.run("put", key, "false"))
        assertTrue(mining.isDuplicate(server, "本"))
    }

    // Opt-in, disposable emulator only. A local pack with one due card per deck,
    // no credentials and autoplay disabled. Never log text from a private fixture.
    @Test fun offlineImportedDeckLayout() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("studySnapshot") == "true")
        val files = compose.activity.cacheDir.resolve("study-layout")
        val server = Fixture().apply {
            values.clear()
            values["study/v1/manifest"] = files.resolve("manifest").readBytes()
            for (file in files.resolve("data").listFiles().orEmpty()) {
                val data = file.readBytes()
                require(file.name == CoreStudyNote.hash(data))
                values["study/v1/data/" + file.name] = data
            }
        }
        val bridge = StudyBridge(server, UUID.randomUUID().toString())
        val open = mutableStateOf(true)
        compose.runOnUiThread { compose.activity.enableEdgeToEdge() }
        compose.setContent {
            if (open.value) HoshiReaderTheme {
                StudyPage(bridge, reportDialog = { image, close ->
                    BugReportForm(available = true, send = { error("Preview only") }, close = close,
                        initialArea = ReportArea.Anki, initialScreenshot = image)
                }) { open.value = false }
            }
        }
        fun until(predicate: String) {
            compose.waitUntil(60000) { js("Boolean(" + predicate + ")") == "true" }
        }
        until("document.getElementById('offline')?.textContent === 'Ready offline' && !document.getElementById('sync').disabled")
        server.offline = true
        closeAndReopen(open)
        until("document.querySelector('.deck') && !document.getElementById('sync').disabled")
        js("window.Audio=class {play(){throw Error('disabled')}}; window.speechSynthesis.speak=()=>{}; true")
        val count = js("document.querySelectorAll('.deck').length").toInt()
        assertTrue(count in 1..20)
        repeat(count) { i ->
            js("document.querySelectorAll('.deck')[$i].click()")
            until("document.querySelector('.overview')")
            js("document.querySelector('#buttons .primary').click()")
            until("document.querySelector('.question')?.innerText.trim() && document.fonts.status==='loaded'")
            expectVisible("#buttons .primary")
            captureStudy("original-$i-front")
            js("document.querySelector('#buttons .primary').click()")
            until("document.querySelector('.answer')?.innerText.trim() && document.querySelectorAll('.grade').length===4 && Array.from(document.images).every(img=>img.naturalWidth>0)")
            expectVisible(".grade.g2")
            assertEquals("true", js("document.querySelector('main').scrollWidth<=document.querySelector('main').clientWidth+1"))
            captureStudy("original-$i-back")
            if (i == 0) {
                js("document.getElementById('more').click()")
                until("document.querySelector('#reportMenu').open")
                expectVisible("#report")
                captureStudy("original-more")
                js("document.getElementById('report').click()")
                val image = compose.activity.getString(R.string.report_preview)
                compose.waitUntil(10000) { compose.onAllNodesWithContentDescription(image).fetchSemanticsNodes().isNotEmpty() }
                captureStudy("original-report")
                compose.onNodeWithText(compose.activity.getString(R.string.action_done)).performClick()
                compose.waitUntil(5000) { compose.onAllNodesWithContentDescription(image).fetchSemanticsNodes().isEmpty() }
                expectVisible(".grade.g3")
                js("document.querySelector('.grade.g3').click()")
                until("document.querySelector('.overview') && !document.getElementById('undo').hidden")
                js("document.getElementById('undo').click()")
                until("document.querySelector('.overview') && document.getElementById('undo').hidden")
            } else js("document.getElementById('back').click()")
            until("document.querySelector('.overview')")
            js("document.getElementById('back').click()")
            until("document.querySelector('.deck')")
        }
        assertEquals(0, server.saved.get())
        closeAndReopen(open)
        until("document.querySelector('.deck') && !document.getElementById('sync').disabled")
        server.offline = false
        js("document.getElementById('sync').click()")
        compose.waitUntil(10000) { server.saved.get() == 2 }
        until("!document.getElementById('sync').disabled")
        val events = server.values.filterKeys { it.startsWith("study/v1/events/") }.values.map { JSONObject(it.decodeToString()) }
        assertEquals(setOf("rate", "undo"), events.map { it.getString("type") }.toSet())
        assertEquals(events.single { it.getString("type") == "rate" }.getString("id"),
            events.single { it.getString("type") == "undo" }.getString("target"))
    }

    private fun expectVisible(selector: String) {
        val viewHeight = compose.runOnUiThread { checkNotNull(find(compose.activity.window.decorView)).measuredHeight }
        val metrics = js("[innerHeight,document.documentElement.clientHeight,document.querySelector('main').clientHeight,devicePixelRatio]")
        val measures = org.json.JSONArray(metrics)
        android.util.Log.i("StudyViewport", "$selector measured=$viewHeight css=$metrics")
        assertTrue("WebView height $viewHeight vs $metrics", measures.getDouble(0) * measures.getDouble(3) > viewHeight * 0.9)
        assertTrue("Collapsed review $metrics", measures.getDouble(2) >= measures.getDouble(0) * 0.3)
        val hit = js("""(() => {
            const el = document.querySelector('$selector'), rect = el.getBoundingClientRect();
            const hit = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
            return !!(rect.width && rect.height && el.contains(hit));
        })()""")
        assertEquals("$selector must actually be on screen and reachable", "true", hit)
    }

    private fun waitFor(expression: String) {
        try {
            compose.waitUntil(20000) { js("Boolean(" + expression + ")") == "true" }
        } catch (error: Throwable) {
            // Fixture content only, never a real account.
            throw AssertionError("Waiting for $expression in " + js("document.body?.innerText?.slice(0,200)"), error)
        }
    }

    private fun find(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun js(expression: String): String {
        val latch = CountDownLatch(1)
        val result = AtomicReference("")
        compose.runOnUiThread {
            val view = find(compose.activity.window.decorView)
            if (view == null) latch.countDown()
            else view.evaluateJavascript(expression) { output -> result.set(output.trim('"')); latch.countDown() }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    private class Fixture(imported: Boolean = false, lesson: Boolean = false) : HttpSyncKvTransport {
        override val cacheIdentity = "test"
        val values = ConcurrentHashMap<String, ByteArray>()
        val saved = AtomicInteger()
        @Volatile var offline = false
        var requestedSince: String? = null
        val imageRequests = AtomicInteger()
        private val imageKeys = mutableSetOf<String>()
        init {
            val bitmap = Bitmap.createBitmap(13, 7, Bitmap.Config.ARGB_8888)
            val image = ByteArrayOutputStream().apply { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, this) }.toByteArray()
            bitmap.recycle()
            val parts = org.json.JSONArray()
            val offlineHashes = org.json.JSONArray()
            val media = JSONObject()
            val cards = org.json.JSONArray()
            if (imported) {
                for (piece in listOf(image.copyOfRange(0, 80), image.copyOfRange(80, image.size))) {
                    val hash = CoreStudyNote.hash(piece)
                    val key = "study/v1/data/$hash"
                    values[key] = piece
                    imageKeys.add(key)
                    parts.put(org.json.JSONArray().put(hash).put(0).put(piece.size))
                    offlineHashes.put(hash)
                }
                media.put("fixture.jpg", org.json.JSONArray().put("image/jpeg").put(parts))
                cards.put(JSONObject("""{"id":"101","deckId":"1","state":0,"interval":0,"due":0,"reps":0,"lapses":0,"position":1,"word":"猫","back":"cat <img src='fixture.jpg'>"}"""))
            }
            if (lesson) {
                cards.put(JSONObject("""{"id":"102","deckId":"1","state":0,"interval":0,"due":0,"reps":0,"lapses":0,"position":1,"word":"橋","reading":"はし","meaning":"bridge","sentence":"川にかかる橋を渡った。","translation":"I crossed the bridge over the river."}"""))
            }
            val name = if (lesson) "Japanese" else "Fixture"
            val doc = """
               {"v":1,"decks":[{"id":"1","name":"$name","autoplay":false,"options":{"rollover":4,"retention":0.9}}],
                "cards":$cards,"media":$media,"defaultDeck":"1","offline":$offlineHashes}
            """.trimIndent().toByteArray()
            val output = ByteArrayOutputStream()
            GZIPOutputStream(output).use { it.write(doc) }
            val compressed = output.toByteArray()
            val hash = CoreStudyNote.hash(compressed)
            values["study/v1/data/$hash"] = compressed
            values["study/v1/manifest"] = """{"v":1,"fsrs":7,"cards":${cards.length()},"media":${media.length()},"root":["$hash"]}""".toByteArray()
            val note = studyNote(
                AnkiMiningPayload("本", reading = "ほん", glossaryFirst = "book"),
                AnkiMiningContext("本だ。", mangaBubble = { image }), AnkiSettings(), null, image, null, null,
            )
            if (!imported && !lesson) values["study/v1/notes/" + note.id] = Json.encodeToString(note).toByteArray()
        }
        override suspend fun get(key: String): HttpSyncKvFetched? {
            if (key in imageKeys) imageRequests.incrementAndGet()
            check(!offline)
            return values[key]?.let { HttpSyncKvFetched(it, "application/json", "", "sha256:" + CoreStudyNote.hash(it)) }
        }
        override suspend fun list(prefix: String?, since: String?, cursor: String?, limit: Int?): HttpSyncKvList {
            check(!offline)
            requestedSince = since
            return HttpSyncKvList(values.filterKeys { it.startsWith(requireNotNull(prefix)) }.map { (k, bytes) ->
                HttpSyncKvKeyMeta(k, "", "sha256:" + CoreStudyNote.hash(bytes), bytes.size.toLong(), "application/json")
            })
        }
        override suspend fun putIfUnchanged(
            key: String, contentType: String, body: ByteArray, expectedEtag: String?,
        ): HttpSyncKvWriteResponse {
            check(!offline && expectedEtag == null)
            check(key.startsWith("study/v1/notes/") || key.startsWith("study/v1/events/"))
            check(values.putIfAbsent(key, body) == null)
            saved.incrementAndGet()
            return HttpSyncKvWriteResponse(key, "", "sha256:" + CoreStudyNote.hash(body), body.size.toLong(), contentType)
        }
        override suspend fun put(key: String, contentType: String, body: ByteArray): HttpSyncKvWriteResponse {
            check(!offline && key == "study/v1/duplicates")
            values[key] = body
            saved.incrementAndGet()
            return HttpSyncKvWriteResponse(key, "", "sha256:" + CoreStudyNote.hash(body), body.size.toLong(), contentType)
        }
        override suspend fun delete(key: String) = error("No deletions permitted")
    }
}

/** Opt-in screenshots of the synthetic, non-audio fixtures for manual visual review. */
internal fun captureStudy(name: String) {
    if (InstrumentationRegistry.getArguments().getString("studyScreens") != "true") return
    val test = InstrumentationRegistry.getInstrumentation()
    test.waitForIdleSync()
    android.os.SystemClock.sleep(300)
    val bitmap = checkNotNull(test.uiAutomation.takeScreenshot())
    try {
        test.targetContext.cacheDir.resolve("$name.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    } finally {
        bitmap.recycle()
    }
}
