package moe.antimony.hoshi.features.sync.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullSyncRetryTest {
    private var now = 1_000_000L
    private val retry = FullSyncRetry { now }

    /** Fails [work] again as soon as it is due, and returns the minutes until then. */
    private fun failAgain(work: String, vararg transferred: String): Int {
        var minutes = 0
        while (!retry.isDue(work)) {
            now += 60_000
            minutes += 1
        }
        retry.failed(work, transferred.toSet())
        return minutes
    }

    @Test
    fun repeatedFailuresOfTheSameWorkPauseUpToHalfAnHour() {
        assertEquals(listOf(0, 1, 2, 4, 8, 16, 30, 30), (1..8).map { failAgain("work") })
        // An edit is new work, and a pass that worked forgets everything.
        assertFalse(retry.isDue("other"))
        now += 60_000
        assertTrue(retry.isDue("other"))
        assertFalse(retry.isDue("work"))
        retry.reset()
        assertTrue(retry.isDue("work"))
    }

    @Test
    fun anInterruptedTransferThatGetsFurtherIsTriedAgainSoon() {
        assertEquals(listOf(0, 1, 1, 1, 1), (1..5).map { part -> failAgain("work", "book-parts/$part") })
        // The same archive, sent or downloaded again for nothing, is no progress.
        assertEquals(listOf(1, 2, 4, 8), (1..4).map { failAgain("work", "book-parts/5") })
        assertEquals(16, failAgain("work", "book-parts/6"))
        assertEquals(1, failAgain("work"))
    }
}
