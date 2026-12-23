package moe.antimony.hoshi.storage

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** A restore ended a [BookCollectionAccess.useUntilRestore]. */
internal class LibraryBeingReplacedException : IOException("The library is being replaced.")

/** Concurrent sync/import operations may overlap, but must finish before publishing a restored library. */
internal object BookCollectionAccess {
    private val admission = Mutex()
    private val active = MutableStateFlow(0)
    @Volatile var generation: Long = 0
        private set
    /** What [useUntilRestore] is running. */
    private val interruptible = ConcurrentHashMap.newKeySet<Job>()
    private object Lease : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Lease>
    }

    suspend fun <T> use(context: CoroutineContext = EmptyCoroutineContext, block: suspend CoroutineScope.() -> T): T =
        lease(context, null, block)

    /**
     * [use] for an exchange with a server that starts over by itself soon after. On a slow
     * connection it can hold the library for minutes, so a restore ends it. The caller goes on: it
     * gets a [LibraryBeingReplacedException], a failure like a lost connection, not a cancellation.
     */
    suspend fun <T> useUntilRestore(context: CoroutineContext = EmptyCoroutineContext, block: suspend CoroutineScope.() -> T): T {
        if (currentCoroutineContext()[Lease.Key] != null) return withContext(context, block)
        val exchange = Job(currentCoroutineContext()[Job])
        return try {
            lease(context + exchange, exchange, block)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw if (exchange.isCancelled) LibraryBeingReplacedException() else cancelled
        } finally {
            interruptible -= exchange
            exchange.complete()
        }
    }

    private suspend fun <T> lease(context: CoroutineContext, exchange: Job?, block: suspend CoroutineScope.() -> T): T {
        if (currentCoroutineContext()[Lease.Key] != null) return withContext(context, block)
        admission.withLock {
            active.update { it + 1 }
            exchange?.let(interruptible::add)
        }
        return try {
            withContext(context + Lease, block)
        } finally {
            active.update { it - 1 }
        }
    }

    /**
     * Nothing new is admitted once this has begun. [stopSync] then ends the one user that can run
     * for hours, a sync transferring books, and the shorter exchanges end with it; they start over
     * with the restored library. Cancelling this while it waits for the others leaves the library as
     * it is and lets them in again.
     */
    suspend fun restore(stopSync: () -> Unit = {}, block: suspend () -> Unit) = admission.withLock {
        stopSync()
        interruptible.forEach { it.cancel() }
        active.first { it == 0 }
        block()
        generation++
        Unit
    }
}
