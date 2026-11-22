package moe.antimony.hoshi.data.dictionary

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import de.manhhao.hoshi.HoshiDicts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class DictionaryRankingParityTest {
    @Test
    fun equalMinimumFrequencyUsesNextDictionary() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val root = File(instrumentation.targetContext.cacheDir, "dictionary-ranking-${UUID.randomUUID()}")
        assertTrue(root.mkdirs())
        val session = HoshiDicts.createLookupObject()
        assertTrue(session != 0L)
        try {
            val terms = importFixture(root, "Terms")
            val primary = importFixture(root, "Primary")
            val secondary = importFixture(root, "Secondary")
            HoshiDicts.rebuildQuery(session, arrayOf(terms), arrayOf(primary, secondary), emptyArray())

            val results = HoshiDicts.lookup(session, "橋を渡る", 16, 16)
            assertEquals(listOf("はし", "きょう"), results.map { it.term.reading })
            assertTrue(results.all { it.matched == "橋" })
            assertEquals(listOf(12, 99), results.first().term.frequencies
                .single { it.dictName == "Primary" }.frequencies.map { it.value }.sorted())
            assertEquals("はし", HoshiDicts.lookup(session, "橋", 1, 1).single().term.reading)
            assertEquals("はし", HoshiDicts.lookup(session, "はし", 16, 16).single().term.reading)
        } finally {
            HoshiDicts.destroyLookupObject(session)
            root.deleteRecursively()
        }
    }

    private fun importFixture(root: File, title: String): String {
        val archive = File(root, "$title.zip")
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        assets.open("dictionary-ranking/$title.zip").use { source ->
            archive.outputStream().use { destination -> source.copyTo(destination) }
        }
        assertTrue("Failed to import $title", HoshiDicts.importDictionary(archive.absolutePath, root.absolutePath, true).success)
        return File(root, title).absolutePath
    }
}
