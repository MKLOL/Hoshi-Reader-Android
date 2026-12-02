package moe.antimony.hoshi.features.dictionary

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaPopupBridgeTest {
    private fun selection(word: String, sequence: Long) = ReaderSelectionData(
        word, word, ReaderSelectionRect(1.0, 2.0, 3.0, 4.0), null,
        mangaLoadSequence = 1, mangaSelectionSequence = sequence,
    )

    @Test fun busyDictionaryReleasesTapAndReaderUsesTheSameQueryOnce() = runBlocking {
        val bridge = MangaPopupBridge()
        val word = selection("来れた", 1)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lookups = AtomicInteger()
        val popup = LookupPopupItem(state = LookupPopupState(selection = word, results = emptyList()))
        val result = MangaTapLookup(word, popup, 2, "[2]")
        bridge.lookupAtTap = {
            lookups.incrementAndGet()
            started.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            result
        }
        try {
            assertNull(bridge.resolveWord(word))
            assertTrue(started.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertSame(result, bridge.resolved(word))
        assertEquals(1, lookups.get())
        assertNull("The fallback still needs to draw its first frame", bridge.claimTap(popup))
    }

    @Test fun supersededQueuedWordsSkipTheDictionaryAndCannotBeAdopted() = runBlocking {
        val first = selection("一", 1)
        val skipped = selection("二", 2)
        val current = selection("三", 3)
        val bridge = MangaPopupBridge()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queries = CopyOnWriteArrayList<String>()
        bridge.lookupAtTap = {
            queries.add(it.text)
            if (it == first) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            MangaTapLookup(it, null, 1, "[]")
        }
        try {
            assertNull(bridge.resolveWord(first))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertNull(bridge.resolveWord(skipped))
            assertNull(bridge.resolveWord(current))
        } finally {
            release.countDown()
        }
        assertTrue(runCatching { bridge.resolved(first) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { bridge.resolved(skipped) }.exceptionOrNull() is CancellationException)
        assertEquals(current, bridge.resolved(current)?.selection)
        assertTrue(runCatching { bridge.resolved(first) }.exceptionOrNull() is CancellationException)
        assertEquals(listOf("一", "三"), queries)
    }
}
