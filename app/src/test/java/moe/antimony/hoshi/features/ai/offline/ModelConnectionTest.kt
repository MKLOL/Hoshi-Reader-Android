package moe.antimony.hoshi.features.ai.offline

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelConnectionTest {
    @Test fun cancellingABlockedReadSurfacesCancellationEvenWhenDisconnectThrowsASocketError() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val disconnected = CountDownLatch(1)
        val outcome = CompletableDeferred<Throwable>()
        val transfer = launch(Dispatchers.IO) {
            try {
                withModelConnection(disconnected::countDown) {
                    reading.complete(Unit)
                    check(disconnected.await(5, TimeUnit.SECONDS))
                    throw IOException("connection closed")
                }
            } catch (error: Exception) {
                outcome.complete(error)
            }
        }
        reading.await()
        transfer.cancel()
        transfer.join()
        assertTrue(outcome.await() is CancellationException)
    }

    @Test fun aNetworkFailureWithoutCancellationIsPreserved() = runBlocking {
        val failure = IOException("network unavailable")
        val disconnected = CountDownLatch(1)
        val result = runCatching { withModelConnection(disconnected::countDown) { throw failure } }
        val error = result.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(failure.message, error?.message)
        assertTrue(disconnected.await(1, TimeUnit.SECONDS))
    }
}
