package moe.antimony.hoshi.storage

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Concurrent sync/import operations may overlap, but must finish before publishing a restored library. */
internal object BookCollectionAccess {
    private val admission = Mutex()
    private val active = MutableStateFlow(0)
    @Volatile var generation: Long = 0
        private set
    private object Lease : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Lease>
    }

    suspend fun <T> use(context: CoroutineContext = EmptyCoroutineContext, block: suspend CoroutineScope.() -> T): T {
        if (currentCoroutineContext()[Lease.Key] != null) return withContext(context, block)
        admission.withLock { active.update { it + 1 } }
        return try {
            withContext(context + Lease, block)
        } finally {
            active.update { it - 1 }
        }
    }

    /**
     * Nothing new is admitted once this has begun. [stopSync] then ends the one user that can run
     * for hours, a sync transferring books; it starts over with the restored library.
     */
    suspend fun restore(stopSync: () -> Unit = {}, block: () -> Unit) = admission.withLock {
        stopSync()
        active.first { it == 0 }
        block()
        generation++
        Unit
    }
}
