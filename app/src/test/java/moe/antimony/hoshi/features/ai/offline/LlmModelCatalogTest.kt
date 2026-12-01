package moe.antimony.hoshi.features.ai.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-data checks for [LlmModelCatalog]: the download URL is built correctly, [byId] round-trips
 * every catalog model, the default is part of the catalog, and ids are unique (they're persisted
 * keys, so a collision would silently route to the wrong model).
 */
class LlmModelCatalogTest {
    @Test
    fun gemmaDownloadUrlMatchesHuggingFaceFormat() {
        assertEquals(
            "https://huggingface.co/webbigdata/gemma-2-2b-jpn-it-translate-gguf/resolve/e9c0c0452c774b1528768ffe0980968f116196dc/" +
                "gemma-2-2b-jpn-it-translate-Q8_0.gguf?download=true",
            LlmModelCatalog.GEMMA_TRANSLATE_Q8.downloadUrl,
        )
    }

    @Test
    fun byIdRoundTripsEveryModel() {
        for (model in LlmModelCatalog.ALL) {
            assertTrue(model.revision.matches(Regex("[0-9a-f]{40}")))
            assertTrue(model.sha256.matches(Regex("[0-9a-f]{64}")))
            assertTrue(model.sizeBytes > 0)
            assertEquals(model, LlmModelCatalog.byId(model.id))
        }
    }

    @Test
    fun resumeRequiresTheWholePinnedSuffixAtTheRequestedOffset() {
        assertTrue(matchesModelResponse(100, 40, true, 60, "bytes 40-99/100"))
        assertTrue(matchesModelResponse(100, 40, true, -1, "bytes 40-99/100"))
        assertTrue(!matchesModelResponse(100, 40, true, 60, "bytes 0-59/100"))
        assertTrue(!matchesModelResponse(100, 40, true, 50, "bytes 40-89/100"))
        assertTrue(!matchesModelResponse(100, 40, true, 60, null))
        assertTrue(!matchesModelResponse(100, 0, false, 99, null))
    }

    @Test
    fun byIdReturnsNullForUnknownId() {
        assertNull(LlmModelCatalog.byId("not-a-real-model"))
    }

    @Test
    fun defaultIsInAll() {
        assertNotNull(LlmModelCatalog.byId(LlmModelCatalog.DEFAULT.id))
        assertTrue(LlmModelCatalog.ALL.contains(LlmModelCatalog.DEFAULT))
    }

    @Test
    fun modelIdsAreUnique() {
        val ids = LlmModelCatalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
    }
}
