package moe.antimony.hoshi.features.news.pretranslate

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class NewsQueueAdmissionTest {
    @Test
    fun refusedStartCanBeRetriedAndDuplicateEnqueueKeepsOneJob() {
        val request = PretranslationRequest(UUID.randomUUID().toString(), "article", "Test",
            PretranslationConfig(PretranslationEngine.Cloud("test-model")))
        var refuse = true
        var starts = 0
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun startService(service: Intent): ComponentName? {
                starts++
                if (refuse) throw IllegalStateException("Service unavailable")
                return service.component
            }
        }
        try {
            NewsPretranslationManager.enqueue(context, request)
            assertTrue(NewsPretranslationManager.jobs.value[request.bookId] is PretranslationJobState.Failed)
            assertFalse(NewsPretranslationManager.hasPendingWork)
            refuse = false
            repeat(2) { NewsPretranslationManager.enqueue(context, request) }
            assertEquals(2, starts)
            assertTrue(NewsPretranslationManager.hasPendingWork)
            NewsPretranslationManager.stopForServiceLimit()
            assertFalse(NewsPretranslationManager.hasPendingWork)
            assertTrue(NewsPretranslationManager.jobs.value[request.bookId] is PretranslationJobState.Failed)
        } finally {
            NewsPretranslationManager.cancel(request.bookId)
            NewsPretranslationManager.dismiss(request.bookId)
        }
    }
}
