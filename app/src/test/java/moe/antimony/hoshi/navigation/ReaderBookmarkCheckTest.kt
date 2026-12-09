package moe.antimony.hoshi.navigation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderBookmarkCheckTest {
    @Test fun slowNetworkCannotOpenTheStalePageAndLateSuccessAutomaticallyOpensTheNewPage() = runTest {
        val remote = CompletableDeferred<Boolean>()
        val check = ReaderBookmarkCheck({ remote }, waitMillis = 100)
        var localPage = 29
        val opened = async { check.awaitBookmark(); localPage }
        assertTrue(check.prompt.filterNotNull().first().waiting)
        assertFalse(opened.isCompleted)
        localPage = 36
        remote.complete(true)
        assertEquals(36, opened.await())
        assertNull(check.prompt.value)
    }

    @Test fun failedCheckRequiresRetryOrExplicitOfflineReading() = runTest {
        var calls = 0
        val check = ReaderBookmarkCheck({ CompletableDeferred(++calls == 2) })
        val opened = async { check.awaitBookmark() }
        val failure = check.prompt.filterNotNull().first()
        assertFalse(failure.waiting)
        assertFalse(opened.isCompleted)
        failure.choose(ReaderBookmarkCheck.Choice.Retry)
        opened.await()
        assertEquals(2, calls)

        val offline = async { check.awaitBookmark() }
        check.prompt.filterNotNull().first().choose(ReaderBookmarkCheck.Choice.SavedPage)
        offline.await()
        assertEquals(3, calls)
    }

    @Test fun leavingTheBookDuringASlowCheckDoesNotOpenItOrCancelTheSharedPull() = runTest {
        val remote = CompletableDeferred<Boolean>()
        val check = ReaderBookmarkCheck({ remote }, waitMillis = 100)
        val opened = async { check.awaitBookmark() }
        check.prompt.filterNotNull().first()
        opened.cancelAndJoin()
        assertNull(check.prompt.value)
        assertTrue(remote.isActive)
        remote.complete(true)
    }
}
