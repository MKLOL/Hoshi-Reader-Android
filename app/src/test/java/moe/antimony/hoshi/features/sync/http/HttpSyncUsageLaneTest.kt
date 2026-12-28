package moe.antimony.hoshi.features.sync.http

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import moe.antimony.hoshi.epub.BookRepository
import moe.antimony.hoshi.epub.DeviceIdentity
import moe.antimony.hoshi.features.usage.UsageEvent
import moe.antimony.hoshi.features.usage.UsageEventType
import moe.antimony.hoshi.features.usage.UsageLog
import moe.antimony.hoshi.features.usage.loadUsageStatistics
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.util.concurrent.Executors

/** Lookups, bubbles and reading spans from every device count on every device. */
class HttpSyncUsageLaneTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private val newYork = ZoneId.of("America/New_York")
    private val today = LocalDate.parse("2026-10-04")
    private var nowMs = 1_000_000L
    private val json = Json { explicitNulls = false }

    private inner class Device(val id: String) {
        val directory: File = temporaryFolder.newFolder(id)
        val log = UsageLog(directory, zone = { newYork }, dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher())
        var lane = HttpSyncUsageLane(log, now = { nowMs }, today = { today })

        fun write(date: String, vararg events: UsageEvent) {
            File(directory, "$date.ndjson").appendText(events.joinToString("") { json.encodeToString(UsageEvent.serializer(), it) + "\n" })
        }
    }

    private fun lookup(at: String, term: String) = UsageEvent(
        at = LocalDateTime.parse(at).atZone(newYork).toInstant().toEpochMilli(), utcOffset = "-04:00",
        type = UsageEventType.WordLookedUp, session = "s-$term", bookTitle = "Book", term = term, outcome = "found",
    )

    private fun bubble(at: String) = UsageEvent(
        at = LocalDateTime.parse(at).atZone(newYork).toInstant().toEpochMilli(), utcOffset = "-04:00",
        type = UsageEventType.BubbleRevealed, session = "b", bookTitle = "Manga",
    )

    @Test
    fun everyDevicesLookupsAndBubblesCountEverywhereAndEachWritesOnlyItsOwnKeys() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val tablet = Device("tablet")
        phone.write("2026-10-03", lookup("2026-10-03T21:00", "天気"), lookup("2026-10-03T21:05", "食べる"))
        tablet.write("2026-10-03", lookup("2026-10-03T22:00", "天気"), bubble("2026-10-03T22:01"))

        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        tablet.lane.run(server, server.listing(), "tablet", flush = false, retryFailed = false)
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)

        assertEquals(
            setOf(usageDayKey("phone", LocalDate.parse("2026-10-03")), usageDayKey("tablet", LocalDate.parse("2026-10-03"))),
            server.keys().filter { it.startsWith(USAGE_PREFIX) }.toSet(),
        )
        for (device in listOf(phone, tablet)) {
            val usage = loadUsageStatistics(device.log, LocalDate.parse("2026-10-03"), historyDays = 1, resetHour = 3)
            assertEquals("${device.id} sees every device's lookups", 3, usage.today.wordLookups)
            assertEquals(1, usage.today.bubblesRevealed)
            assertEquals("天気 was looked up on both devices", listOf("天気"), usage.today.repeatedWords.map { it.word })
        }
        assertFalse(phone.lane.needsRun(server, server.listing(), "phone"))
        assertFalse(tablet.lane.needsRun(server, server.listing(), "tablet"))
    }

    @Test
    fun todayGoesUpOnItsCadenceAndAtOnceOnAFlush() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        phone.write("2026-10-04", lookup("2026-10-04T10:00", "猫"))
        phone.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)
        assertEquals(1, server.puts)

        // A new lookup a minute later waits for the two-minute cadence, unless flushed.
        nowMs += 60_000
        phone.write("2026-10-04", lookup("2026-10-04T10:01", "犬"))
        assertFalse(phone.lane.needsRun(server, server.listing(), "phone"))
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        assertEquals(1, server.puts)
        phone.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)
        assertEquals(2, server.puts)

        // A past day that changes goes up without waiting.
        phone.write("2026-10-02", lookup("2026-10-02T10:00", "鳥"))
        assertTrue(phone.lane.needsRun(server, server.listing(), "phone"))
    }

    @Test
    fun aReinstalledDeviceTakesBackItsDayBeforeSendingIt() = runBlocking {
        val server = ContentAddressedKv()
        val before = Device("phone")
        before.write("2026-10-04", lookup("2026-10-04T09:00", "朝"))
        before.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)

        // Reinstalled: same device id, empty log, one new lookup today.
        val after = Device("phone-reinstalled")
        after.write("2026-10-04", lookup("2026-10-04T11:00", "昼"))
        after.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)

        val stored = HttpSyncUsageLane.gunzip(server.body(usageDayKey("phone", today))).toString(Charsets.UTF_8)
        assertTrue("the earlier install's lookup is kept", "朝" in stored)
        assertTrue("昼" in stored)
        assertEquals(2, after.log.eventsOn(today).size)
    }

    @Test
    fun aFinishedMonthHasOneSnapshotAndKeepsItsDailyBackups() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val tablet = Device("tablet")
        // September's days went up as day keys while September was the current month.
        phone.write("2026-09-29", lookup("2026-09-29T21:00", "雨"))
        phone.write("2026-09-30", lookup("2026-09-30T21:00", "雪"))
        phone.lane = HttpSyncUsageLane(phone.log, now = { nowMs }, today = { LocalDate.parse("2026-09-30") })
        phone.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)
        tablet.lane.run(server, server.listing(), "tablet", flush = false, retryFailed = false)
        assertEquals(2, server.keys().count { it.startsWith(USAGE_PREFIX) })

        // October: September goes up as one snapshot. DELETE on this server is unconditional.
        phone.lane = HttpSyncUsageLane(phone.log, now = { nowMs }, today = { today })
        assertTrue(phone.lane.needsRun(server, server.listing(), "phone"))
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        assertEquals(setOf(
            "sync/maps/usage/phone/2026-09.ndjson.gz",
            "sync/maps/usage/phone/2026-09-29.ndjson.gz",
            "sync/maps/usage/phone/2026-09-30.ndjson.gz",
        ), server.keys().filter { it.startsWith(USAGE_PREFIX) }.toSet())
        assertFalse(phone.lane.needsRun(server, server.listing(), "phone"))

        // Another device keeps every day, also one that only ever arrives in the month's key.
        phone.write("2026-09-15", lookup("2026-09-15T21:00", "風"))
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        tablet.lane.run(server, server.listing(), "tablet", flush = false, retryFailed = false)
        for (date in listOf("2026-09-15", "2026-09-29", "2026-09-30")) {
            assertEquals(date, 1, tablet.log.eventsOn(LocalDate.parse(date)).size)
        }
        assertFalse(tablet.lane.needsRun(server, server.listing(), "tablet"))
    }

    private fun compressed(event: UsageEvent): ByteArray =
        HttpSyncUsageLane.gzip((json.encodeToString(UsageEvent.serializer(), event) + "\n").toByteArray())

    @Test
    fun twoInstallsWithTheSameDeviceIdConvergeDespiteOppositeAppendOrders() = runBlocking {
        val server = ContentAddressedKv()
        val first = Device("first")
        val second = Device("second")
        val id = "phone"
        suspend fun sync(device: Device) {
            val errors = device.lane.run(server, server.listing(), id, flush = true, retryFailed = false)
            assertTrue(errors.toString(), errors.isEmpty())
        }
        val days = listOf(today, LocalDate.parse("2026-09-30"))
        fun line(date: LocalDate, field: String): String {
            val event = lookup("${date}T10:00", "朝")
            return json.encodeToString(UsageEvent.serializer(), event).dropLast(1) + ",\"future\":\"$field\"}"
        }
        fun append(device: Device, date: LocalDate, field: String) =
            File(device.directory, "$date.ndjson").appendText(line(date, field) + "\n")
        for (day in days) {
            append(first, day, "A")
            append(second, day, "B")
        }
        sync(first)
        sync(second)
        // An extra identical occurrence is new history even when both records are known.
        for (day in days) append(second, day, "B")
        sync(second)
        for ((day, key) in days.zip(listOf(usageDayKey(id, today), usageMonthKey(id, YearMonth.parse("2026-09"))))) {
            val records = HttpSyncUsageLane.gunzip(server.body(key)).decodeToString().lineSequence().filterNot { it.isBlank() }
            assertEquals(mapOf(line(day, "A") to 1, line(day, "B") to 2), records.groupingBy { it }.eachCount())
        }
        server.resetCounts()
        sync(first)
        sync(second)
        assertEquals("A,B,B and B,A,B represent the same history", 0, server.puts)
        server.resetCounts()
        for (device in listOf(first, second)) {
            assertFalse(device.lane.needsRun(server, server.listing(), id))
            sync(device)
        }
        assertEquals("no requests after convergence", 0, server.gets + server.puts)
    }

    @Test
    fun replacingAnOwnMonthKeepsRecordsWithoutReadableTimestamps() = runBlocking {
        for (scenario in listOf("listed", "queued", "cached")) {
            val server = ContentAddressedKv()
            val phone = Device(scenario)
            val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
            val unknown = """{"futureTime":"later","details":{"term":"風"}}"""
            val known = json.encodeToString(UsageEvent.serializer(), lookup("2026-09-21T08:00", "雲"))
            val original = "$unknown\n$known\n$unknown\n"
            val savedMonth = server.put(month, "application/gzip", HttpSyncUsageLane.gzip(original.toByteArray()))
            if (scenario == "cached") {
                // A previous reader acknowledged the month but restored only recognized records.
                File(phone.directory, "2026-09-21.ndjson").writeText("$known\n")
                phone.log.syncIndexFile.writeText(
                    """{"scope":"${server.cacheIdentity}","published":{"$month":"${savedMonth.etag}"},"sentStamps":{"$month":"old"}}"""
                )
            }
            phone.write("2026-09-30", lookup("2026-09-30T08:00", "雨"))
            val listing = if (scenario == "queued") emptyList() else server.listing()
            val errors = phone.lane.run(server, listing, phone.id, flush = true, retryFailed = true)
            assertTrue(errors.toString(), errors.isEmpty())
            val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString().lines()
            assertEquals(2, saved.count { it == unknown })
            assertEquals(1, saved.count { it == known })
            assertTrue(saved.any { "雨" in it })
            assertFalse(phone.lane.needsRun(server, server.listing(), phone.id))

            val peer = Device("peer-$scenario")
            assertTrue(peer.lane.run(server, server.listing(), peer.id, flush = true, retryFailed = true).isEmpty())
            assertEquals("雲", peer.log.eventsOn(LocalDate.parse("2026-09-21")).single().term)
        }
    }

    @Test
    fun unknownMonthlyRecordsAlreadyKeptOnOtherDaysAreNotDuplicated() = runBlocking {
        val phone = Device("phone")
        val server = ContentAddressedKv()
        val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
        val day = usageDayKey(phone.id, LocalDate.parse("2026-09-17"))
        val unknown = """{"futureTime":"later","details":{"term":"風"}}"""
        val ownCopy = """{"unrecognized":"local"}"""
        File(phone.directory, "2026-09-22.ndjson").writeText("$ownCopy\n")
        server.put(day, "application/gzip", HttpSyncUsageLane.gzip("$unknown\n$unknown\n".toByteArray()))
        val original = "$unknown\n$unknown\n$unknown\n$ownCopy\n"
        server.put(month, "application/gzip", HttpSyncUsageLane.gzip(original.toByteArray()))
        phone.write("2026-09-30", lookup("2026-09-30T08:00", "雨"))
        // Even a queued listing in month-first order must merge the retained day first.
        val listing = server.listing().sortedBy { it.key != month }
        server.resetCounts()
        val errors = phone.lane.run(server, listing, phone.id, flush = true, retryFailed = true)
        assertTrue(errors.toString(), errors.isEmpty())
        val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString().lines()
        assertEquals(3, saved.count { it == unknown })
        assertEquals(1, saved.count { it == ownCopy })
        assertTrue(saved.any { "雨" in it })
        assertEquals(listOf(month), server.putKeys)
        assertFalse(phone.lane.needsRun(server, server.listing(), phone.id))
        assertTrue(phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true).isEmpty())
        assertEquals(1, server.puts)
    }

    @Test
    fun anEventKeptUnderTheDayBeforeCountsOnceEverywhere() = runBlocking {
        val server = ContentAddressedKv()
        val tablet = Device("tablet")
        val phone = Device("phone")
        // Written just before the tablet's clock changed zone: the file is the 9th, the event the 10th.
        tablet.write("2026-09-09", lookup("2026-09-09T21:00", "雨"), lookup("2026-09-10T00:20", "雪"))
        val september = { LocalDate.parse("2026-09-20") }
        tablet.lane = HttpSyncUsageLane(tablet.log, now = { nowMs }, today = september)
        tablet.lane.run(server, server.listing(), "tablet", flush = true, retryFailed = false)
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)

        tablet.lane = HttpSyncUsageLane(tablet.log, now = { nowMs }, today = { today })
        tablet.lane.run(server, server.listing(), "tablet", flush = true, retryFailed = false)
        assertTrue(usageMonthKey("tablet", YearMonth.of(2026, 9)) in server.keys())
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        val reinstalled = Device("tablet-reinstalled")
        reinstalled.lane.run(server, server.listing(), "tablet", flush = true, retryFailed = false)

        for (folder in listOf(File(phone.directory, "devices/tablet"), reinstalled.directory)) {
            val lines = folder.listFiles { file -> file.name.endsWith(".ndjson") }.orEmpty().flatMap { it.readLines() }
            assertEquals("$folder", 2, lines.size)
            assertEquals("$folder", 2, lines.toSet().size)
        }
    }

    @Test
    fun manualSyncForwardsTheCreationGuardAndTheWinningVersion() = runBlocking {
        val phone = Device("phone")
        val repository = BookRepository(temporaryFolder.newFolder(), deviceIdentity = DeviceIdentity(phone.id, "Phone"))
        val state = HttpSyncBatchState(repository, usageLog = phone.log)
        val server = ContentAddressedKv()
        state.publishMaps(server)
        phone.write("2026-09-30", lookup("2026-09-30T10:00", "朝"))
        val guards = mutableListOf<String?>()
        lateinit var winner: HttpSyncKvWriteResponse
        val racing = object : HttpSyncKvTransport by server {
            override suspend fun putIfUnchanged(
                key: String, contentType: String, body: ByteArray, expectedEtag: String?,
            ): HttpSyncKvWriteResponse {
                if (guards.isEmpty()) winner = server.put(key, contentType, compressed(lookup("2026-09-30T19:00", "夜")))
                guards.add(expectedEtag)
                return server.putIfUnchanged(key, contentType, body, expectedEtag)
            }
        }
        val sync = HttpSyncFastSync(state, HttpSyncFullCycleRunner(this)) { racing }
        val result = sync.syncNow(HttpSyncSettings(baseUrl = "https://example.invalid", bearerToken = "test")) { _, _, _ ->
            error("Usage sync must not trigger a full book scan")
        }
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals(listOf(null, winner.etag), guards)
        val saved = HttpSyncUsageLane.gunzip(server.body(winner.key)).decodeToString()
        assertTrue("朝" in saved && "夜" in saved)
    }

    @Test
    fun staleDayCreateAndStaleMonthReplacementMergeTheWinningWriteBeforeRetrying() = runBlocking {
        fun etag(body: ByteArray) = "sha256:" + MessageDigest.getInstance("SHA-256").digest(body)
            .joinToString("") { "%02x".format(it) }
        for (month in listOf(false, true)) MockWebServer().use { server ->
            val phone = Device(if (month) "month" else "day")
            val date = if (month) "2026-09-30" else today.toString()
            val key = if (month) usageMonthKey(phone.id, YearMonth.parse("2026-09")) else usageDayKey(phone.id, today)
            val local = lookup("${date}T10:00", "朝")
            val first = lookup("2026-09-28T12:00", "昼")
            val winner = lookup(if (month) "2026-09-29T19:00" else "${date}T19:00", "夜")
            phone.write(date, local)
            // The listing is empty. The target can already exist and can change again after GET.
            val initial = if (month) compressed(first) else null
            val latest = compressed(winner)
            val merged = if (month) listOf(first, winner, local) else listOf(local, winner)
            val bytes = HttpSyncUsageLane.gzip(merged.joinToString("") { json.encodeToString(UsageEvent.serializer(), it) + "\n" }.toByteArray())
            val receipt = HttpSyncKvWriteResponse(key, "now", etag(bytes), bytes.size.toLong(), "application/gzip")
            server.enqueue(if (initial == null) MockResponse().setResponseCode(404) else
                MockResponse().setBody(Buffer().write(initial)).setHeader("ETag", etag(initial)))
            server.enqueue(MockResponse().setResponseCode(412))
            server.enqueue(MockResponse().setBody(Buffer().write(latest)).setHeader("ETag", "\"${etag(latest)}\""))
            server.enqueue(MockResponse().setBody(json.encodeToString(HttpSyncKvWriteResponse.serializer(), receipt)))
            val client = HttpSyncKvClient(server.url("/api/book_sync").toString(), "test-token")
            val errors = phone.lane.run(client, emptyList(), phone.id, flush = true, retryFailed = false)
            assertTrue(errors.toString(), errors.isEmpty())
            assertEquals(4, server.requestCount)
            assertEquals("GET", server.takeRequest().method)
            val stale = server.takeRequest()
            assertEquals("PUT", stale.method)
            assertEquals(if (month) null else "*", stale.getHeader("If-None-Match"))
            assertEquals(initial?.let { "\"${etag(it)}\"" }, stale.getHeader("If-Match"))
            assertEquals("GET", server.takeRequest().method)
            val retry = server.takeRequest()
            assertEquals("PUT", retry.method)
            assertEquals(null, retry.getHeader("If-None-Match"))
            assertEquals("\"${etag(latest)}\"", retry.getHeader("If-Match"))
            assertEquals(bytes.toList(), retry.body.readByteArray().toList())

            val listing = listOf(HttpSyncKvKeyMeta(key, "now", receipt.etag, receipt.size, receipt.contentType))
            assertFalse(phone.lane.needsRun(client, listing, phone.id))
            assertTrue(phone.lane.run(client, listing, phone.id, flush = true, retryFailed = true).isEmpty())
            assertEquals("no requests once converged", 4, server.requestCount)
        }
    }

    @Test
    fun aQueuedDayOnlyListingCannotReplaceANewerMonth() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
        val day = usageDayKey(phone.id, LocalDate.parse("2026-09-30"))
        val snow = lookup("2026-09-30T19:00", "雪")
        server.put(day, "application/gzip", compressed(snow))
        val queued = server.listing()
        // The month was written but the daily key has not been removed.
        val interrupted = object : HttpSyncKvTransport by server {
            override suspend fun delete(key: String) = throw HttpSyncException("Deletion failed")
        }
        phone.lane.run(interrupted, queued, phone.id, flush = true, retryFailed = true)
        assertTrue(month in server.keys() && day in server.keys())

        // Another writer restores a record after the queued pass took its listing.
        server.put(month, "application/gzip", compressed(lookup("2026-09-29T17:00", "雨")))
        phone.lane.run(server, queued, phone.id, flush = true, retryFailed = true)
        assertTrue("the queued pass must not erase the restored record",
            "雨" in HttpSyncUsageLane.gunzip(server.body(month)).decodeToString())
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true)
        val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString()
        assertTrue("雨" in saved && "雪" in saved)
    }

    @Test
    fun aServerWithoutConditionalDeleteKeepsDaysAndConverges() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
        val day = usageDayKey(phone.id, LocalDate.parse("2026-09-30"))
        server.put(day, "application/gzip", compressed(lookup("2026-09-30T19:00", "雪")))
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true)
        assertTrue(month in server.keys() && day in server.keys())
        assertFalse(phone.lane.needsRun(server, server.listing(), phone.id))
        server.resetCounts()
        val lists = server.lists
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true)
        assertEquals("covered days do not trigger repeat compaction", 0, server.gets + server.puts + server.lists - lists)
    }

    @Test
    fun aLateDailyBackupCannotHideAPeersMonthlyEvents() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val date = LocalDate.parse("2026-09-30")
        val month = usageMonthKey("tablet", YearMonth.from(date))
        val day = usageDayKey("tablet", date)
        val rain = lookup("2026-09-30T17:00", "雨")
        val snow = lookup("2026-09-30T18:00", "雪")
        server.put(month, "application/gzip", compressed(rain))
        phone.lane.run(server, server.listing(), phone.id, flush = false, retryFailed = false)
        server.put(day, "application/gzip", compressed(snow))
        phone.lane.run(server, server.listing(), phone.id, flush = false, retryFailed = false)
        assertEquals(listOf(rain, snow), phone.log.eventsOn(date))

        val both = listOf(rain, snow).joinToString("") { json.encodeToString(UsageEvent.serializer(), it) + "\n" }
        server.put(month, "application/gzip", HttpSyncUsageLane.gzip(both.toByteArray()))
        phone.lane.run(server, server.listing(), phone.id, flush = false, retryFailed = false)
        assertEquals("overlap is counted once", listOf(rain, snow), phone.log.eventsOn(date))
    }

    @Test
    fun aTruncatedOwnDayCannotReplaceItsIntactServerMonth() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
        val rain = lookup("2026-09-29T17:00", "雨")
        phone.write("2026-09-29", rain, lookup("2026-09-29T18:00", "雪"))
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)
        File(phone.directory, "2026-09-29.ndjson").writeText(json.encodeToString(UsageEvent.serializer(), rain) + "\n")
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true)
        assertTrue("雪" in HttpSyncUsageLane.gunzip(server.body(month)).decodeToString())
        assertEquals(2, phone.log.eventsOn(LocalDate.parse("2026-09-29")).size)
    }

    @Test
    fun aFailedUsageReadPreventsSuccessUntilRecovery() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val repository = BookRepository(temporaryFolder.newFolder(), deviceIdentity = DeviceIdentity(phone.id, "Phone"))
        val lane = HttpSyncStatisticsLane(repository, HttpSyncBookLocks(), usageLane = phone.lane)
        val day = usageDayKey("tablet", today)
        server.put(day, "application/gzip", byteArrayOf(0))
        assertTrue(lane.run(server, server.listing()).errors.isNotEmpty())
        assertTrue(lane.status.value.problem != null)
        lane.markChecked()
        assertTrue("the retry pause is not a successful sync", lane.status.value.problem != null)
        server.put(day, "application/gzip", compressed(lookup("2026-10-04T12:00", "雲")))
        assertTrue(lane.run(server, server.listing()).errors.isEmpty())
        assertTrue(lane.status.value.problem == null)
    }

    @Test
    fun aFailedKeyTheServerNoLongerListsStopsShowingAProblem() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val repository = BookRepository(temporaryFolder.newFolder(), deviceIdentity = DeviceIdentity(phone.id, "Phone"))
        val lane = HttpSyncStatisticsLane(repository, HttpSyncBookLocks(), usageLane = phone.lane)
        val day = usageDayKey("tablet", today)
        server.put(day, "application/gzip", byteArrayOf(0))
        assertTrue(lane.run(server, server.listing()).errors.isNotEmpty())
        assertFalse(lane.needsRun(server, server.listing()))
        lane.markChecked()
        assertTrue("the key is still listed", lane.status.value.problem != null)

        server.delete(day)
        assertFalse("nothing is left to transfer", lane.needsRun(server, server.listing()))
        lane.markChecked()
        assertEquals(null, lane.status.value.problem)
    }

    @Test
    fun aLineCutInsideACharacterLosesOnlyItself() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val tablet = Device("tablet")
        // Today travels as a day, September as a whole month.
        val dates = listOf(today, LocalDate.parse("2026-09-30"))
        for (date in dates) {
            phone.write("$date", lookup("${date}T10:00", "猫"))
            // A full disk cut this line after the first byte of 食. The next event starts a new line.
            val whole = json.encodeToString(UsageEvent.serializer(), lookup("${date}T10:01", "食"))
            File(phone.directory, "$date.ndjson")
                .appendBytes(whole.substringBefore("食").toByteArray() + "食".toByteArray().first() + '\n'.code.toByte())
            phone.write("$date", lookup("${date}T10:02", "犬"))
        }
        suspend fun sync(device: Device, id: String = device.id) {
            val errors = device.lane.run(server, server.listing(), id, flush = true, retryFailed = false)
            assertTrue(errors.toString(), errors.isEmpty())
            assertFalse(device.lane.needsRun(server, server.listing(), id))
        }
        sync(phone)
        sync(tablet)
        for (date in dates) assertEquals(listOf("猫", "犬"), tablet.log.eventsOn(date).map { it.term })

        for (date in dates) phone.write("$date", lookup("${date}T10:03", "鳥"))
        sync(phone)
        sync(tablet)
        val reinstalled = Device("reinstalled")
        sync(reinstalled, phone.id)
        for (date in dates) {
            for (device in listOf(tablet, reinstalled)) {
                assertEquals(device.id, listOf("猫", "犬", "鳥"), device.log.eventsOn(date).map { it.term })
            }
            assertEquals("the damaged line is kept once", 4, File(phone.directory, "$date.ndjson").readLines().size)
        }
        server.resetCounts()
        sync(phone)
        sync(reinstalled, phone.id)
        assertEquals("both installs have settled", 0, server.gets + server.puts)
    }

    @Test
    fun anOwnDayOrMonthWithoutEventsSettlesAfterAReinstall() = runBlocking {
        // A full disk can create a day's file without its first line.
        for (date in listOf("2026-10-02", "2026-09-20")) {
            val server = ContentAddressedKv()
            val before = Device("before-$date")
            File(before.directory, "$date.ndjson").writeBytes(ByteArray(0))
            assertTrue(before.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false).isEmpty())
            assertEquals(1, server.keys().size)

            val after = Device("after-$date")
            assertTrue(after.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false).isEmpty())
            assertFalse(date, after.lane.needsRun(server, server.listing(), "phone"))
            server.resetCounts()
            assertTrue(after.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false).isEmpty())
            assertEquals(date, 0, server.gets + server.puts)

            after.write(date, lookup("${date}T10:00", "朝"))
            assertTrue(after.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false).isEmpty())
            assertTrue("朝" in HttpSyncUsageLane.gunzip(server.body(server.keys().single())).decodeToString())
        }
    }

    @Test
    fun aFailedMonthlyUpdateKeepsTheNewDayUntilARetrySucceeds() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
        val day = usageDayKey(phone.id, LocalDate.parse("2026-09-30"))
        phone.write("2026-09-29", lookup("2026-09-29T21:00", "雨"))
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)

        // An older install uploaded another day after this install compacted September.
        server.put(day, "application/gzip", compressed(lookup("2026-09-30T21:00", "雪")))
        server.failPuts = { it == month }
        val errors = phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)
        assertTrue(errors.isNotEmpty())
        assertTrue("the day is the server's only copy", day in server.keys())

        server.failPuts = { false }
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)
        assertTrue("backoff must also keep the day", day in server.keys())
        phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = true)
        assertTrue(day in server.keys())
        val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString()
        assertTrue("雨" in saved && "雪" in saved)
    }

    @Test
    fun aChangedOrMissingMonthIsRestoredAndDailyBackupsSurvive() = runBlocking {
        for (missing in listOf(false, true)) {
            val server = ContentAddressedKv(opaqueEtags = true)
            val phone = Device(if (missing) "missing" else "changed")
            val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
            val day = usageDayKey(phone.id, LocalDate.parse("2026-09-30"))
            val rain = lookup("2026-09-29T21:00", "雨")
            val snow = lookup("2026-09-30T21:00", "雪")
            phone.write("2026-09-29", rain)
            phone.write("2026-09-30", snow)
            phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)

            // Neither restored record adds local lines. The old stamp alone cannot prove coverage.
            if (missing) server.delete(month) else server.put(month, "application/gzip", compressed(rain))
            server.put(day, "application/gzip", compressed(snow))
            phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)
            assertTrue(month in server.keys())
            val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString()
            assertTrue("雨" in saved && "雪" in saved)
            assertTrue(day in server.keys())
        }
    }

    @Test
    fun replacementDuringMonthlyUploadKeepsTheDayForTheNextPass() = runBlocking {
        for (replaceDay in listOf(true, false)) {
            val server = ContentAddressedKv()
            val phone = Device(if (replaceDay) "day" else "month")
            val month = usageMonthKey(phone.id, YearMonth.parse("2026-09"))
            val day = usageDayKey(phone.id, LocalDate.parse("2026-09-30"))
            server.put(day, "application/gzip", compressed(lookup("2026-09-30T20:00", "雨")))
            val racing = object : HttpSyncKvTransport by server {
                override suspend fun putIfUnchanged(
                    key: String, contentType: String, body: ByteArray, expectedEtag: String?,
                ): HttpSyncKvWriteResponse {
                    val receipt = server.putIfUnchanged(key, contentType, body, expectedEtag)
                    if (key == month) {
                        val target = if (replaceDay) day else month
                        server.put(target, contentType, compressed(lookup("2026-09-30T21:00", "雪")))
                    }
                    return receipt
                }
            }
            phone.lane.run(racing, server.listing(), phone.id, flush = true, retryFailed = false)
            assertTrue("a concurrent change must prevent deletion", day in server.keys())
            phone.lane.run(server, server.listing(), phone.id, flush = true, retryFailed = false)
            assertTrue(day in server.keys())
            val saved = HttpSyncUsageLane.gunzip(server.body(month)).decodeToString()
            assertTrue("雨" in saved && "雪" in saved)
        }
    }

    @Test
    fun unreadableUsageBodiesAreNeverPublished() = runBlocking {
        for (compressedLimit in listOf(true, false)) {
            val server = ContentAddressedKv()
            val lane = moe.sui.booksync.UsageExchange(
                ownDays = { listOf(moe.sui.booksync.UsageDay(today, "stamp")) },
                snapshotDays = {
                    val bytes = if (compressedLimit) kotlin.random.Random(1).nextBytes(16 * 1024 * 1024)
                        else ByteArray(64 * 1024 * 1024 + 1)
                    "stamp" to bytes
                },
                mergeOwnDay = { _, _ -> }, storeDeviceDay = { _, _, _ -> }, clearDeviceDays = {},
                usageInstantZone = { _, _ -> newYork }, readIndex = { "" }, hasIndex = { false },
                saveIndexText = {}, today = { today },
            )
            val errors = lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)
            assertEquals(0, server.puts)
            assertTrue(errors.isNotEmpty())
        }
    }

    @Test
    fun legacyEventsAtCompactedMonthBoundariesKeepTheirRecordedDay() = runBlocking {
        val server = ContentAddressedKv()
        val tablet = Device("tablet")
        suspend fun upload(month: String, event: UsageEvent) {
            val line = json.encodeToString(UsageEvent.serializer(), event) + "\n"
            server.put(usageMonthKey("phone", YearMonth.parse(month)), "application/gzip", HttpSyncUsageLane.gzip(line.toByteArray()))
        }
        val known = lookup("2026-01-31T20:00", "雨").copy(utcOffset = "-05:00")
        val legacy = UsageEvent(
            at = Instant.parse("2026-02-01T02:00:00Z").toEpochMilli(),
            type = UsageEventType.WordLookedUp,
            term = "雪",
        )
        upload("2026-01", known)
        upload("2026-02", legacy)

        val listing = server.listing()
        assertTrue(tablet.lane.run(server, listing, tablet.id, flush = true, retryFailed = false).isEmpty())
        val january = LocalDate.parse("2026-01-31")
        val february = january.plusDays(1)
        // Month caches keep both records. The summary uses Eastern for the line without a zone.
        assertEquals(listOf(known), tablet.log.eventsOn(january))
        assertEquals(listOf(legacy), tablet.log.eventsOn(february))
        val usage = loadUsageStatistics(tablet.log, february, historyDays = 2, resetHour = 3)
        assertEquals(2, usage.days[january]?.wordLookups)
        assertEquals(0, usage.today.wordLookups)
        assertFalse(tablet.lane.needsRun(server, listing, tablet.id))
    }

    @Test
    fun aDayTheServerLostIsSentAgainAndAVanishedKeyDoesNotRunEveryPoll() = runBlocking {
        val server = ContentAddressedKv()
        val phone = Device("phone")
        phone.write("2026-10-02", lookup("2026-10-02T21:00", "月"))
        phone.lane.run(server, server.listing(), "phone", flush = true, retryFailed = false)
        val key = usageDayKey("phone", LocalDate.parse("2026-10-02"))

        // The server was wiped while this process was still running.
        server.delete(key)
        assertTrue(phone.lane.needsRun(server, server.listing(), "phone"))
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        assertTrue(key in server.keys())

        // Also restore after an app restart with only the persisted index.
        server.delete(key)
        phone.lane = HttpSyncUsageLane(phone.log, now = { nowMs }, today = { today })
        assertTrue(phone.lane.needsRun(server, server.listing(), "phone"))
        phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false)
        assertTrue(key in server.keys())

        // Another device's key a stale listing still shows: one try, then a quiet pause.
        server.listGhost(usageDayKey("tablet", LocalDate.parse("2026-10-01")))
        assertTrue(phone.lane.needsRun(server, server.listing(), "phone"))
        assertTrue(phone.lane.run(server, server.listing(), "phone", flush = false, retryFailed = false).isEmpty())
        assertFalse(phone.lane.needsRun(server, server.listing(), "phone"))
    }

    @Test
    fun theSameDayAlwaysHasTheSameBody() {
        val bytes = "{\"at\":1}\n".toByteArray()
        assertEquals(HttpSyncUsageLane.gzip(bytes).toList(), HttpSyncUsageLane.gzip(bytes).toList())
    }
}
