package moe.antimony.hoshi.features.sync.http

import java.time.Duration
import java.time.Instant
import moe.antimony.hoshi.features.sync.http.HttpSyncRefusedUploads.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HttpSyncRefusedUploadsTest {
    @get:Rule val temp = TemporaryFolder()
    private var now = Instant.parse("2026-12-22T10:00:00Z")

    @Test
    fun aRefusalCoversOnlyWhatWasTriedAndASizeLimitIsTriedAgainAfterADay() {
        val refused = HttpSyncRefusedUploads(temp.root) { now }
        refused.record("account", "manga", "content", null, Reason.TooLarge)
        refused.record("account", "novel", "content", "server", Reason.StorageFormat)

        // Read by another instance, as after a restart.
        val later = HttpSyncRefusedUploads(temp.root) { now }
        assertEquals(Reason.TooLarge, later.find("account", "manga", "content", null))
        assertNull("another account", later.find("other", "manga", "content", null))
        assertNull("other content", later.find("account", "manga", "changed", null))
        assertNull("another server copy", later.find("account", "novel", "content", "newer"))

        now += Duration.ofHours(23)
        assertEquals(Reason.TooLarge, later.find("account", "manga", "content", null))
        now += Duration.ofHours(1)
        assertNull(later.find("account", "manga", "content", null))
        assertEquals("the format does not change by waiting", Reason.StorageFormat, later.find("account", "novel", "content", "server"))

        now -= Duration.ofDays(400)
        assertNull("a clock set back does not extend the wait", later.find("account", "manga", "content", null))
    }

    @Test
    fun anUnreadableListOnlyCostsAnotherTry() {
        temp.root.resolve(HttpSyncRefusedUploads.FILE_NAME).writeText("not json")
        val refused = HttpSyncRefusedUploads(temp.root) { now }
        assertNull(refused.find("account", "manga", "content", null))
        refused.record("account", "manga", "content", null, Reason.TooLarge)
        assertEquals(Reason.TooLarge, refused.find("account", "manga", "content", null))
    }

    @Test
    fun repeatedFailuresOfTheSameWorkPauseUpToHalfAnHour() {
        val minutes = (1..8).map { HttpSyncBookmarkScheduler.fullSyncRetryPause(it) / 60_000 }
        assertEquals(listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L), minutes)
    }
}
