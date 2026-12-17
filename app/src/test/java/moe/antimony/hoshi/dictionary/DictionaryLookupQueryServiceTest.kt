package moe.antimony.hoshi.dictionary

import moe.antimony.hoshi.features.dictionary.loadJapaneseBoundaryAsset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

class DictionaryLookupQueryServiceTest {
    @Test
    fun missingTapModelWarnsOnceBeforeFirstRebuildAndKeepsDictionariesAvailable() {
        val missing = FileNotFoundException()
        val warnings = mutableListOf<IOException>()
        val events = mutableListOf<String>()
        val bridge = RecordingDictionaryNativeBridge { events.add("rebuild") }
        val service = DictionaryLookupQueryService(bridge) {
            loadJapaneseBoundaryAsset(
                open = { name ->
                    events.add(name)
                    throw missing
                },
                warn = { warnings.add(it) },
            )
        }
        assertEquals(emptyList<String>(), events)
        repeat(2) {
            service.rebuild(emptyList(), emptyList(), emptyList())
        }
        assertSame(missing, warnings.single())
        assertEquals(listOf("japanese-boundary.bin", "rebuild", "rebuild"), events)
    }

    @Test
    fun truncatedBoundaryAssetIsClosedEvenWhenTheLoaderRejectsIt() {
        val asset = object : ByteArrayInputStream(byteArrayOf(1)) {
            var closed = false
            override fun close() {
                closed = true
                super.close()
            }
        }
        val warnings = mutableListOf<IOException>()
        loadJapaneseBoundaryAsset({ asset }, { warnings.add(it) })
        assertTrue(asset.closed)
        assertEquals(1, warnings.size)
    }

    @Test
    fun rebuildForwardsEnabledPathsByDictionaryTypeToNativeBridge() {
        val bridge = RecordingDictionaryNativeBridge()
        val service = DictionaryLookupQueryService(bridge)

        service.rebuild(
            termDictionaries = listOf(File("/dicts/Term/JMdict")),
            frequencyDictionaries = listOf(File("/dicts/Frequency/Freq")),
            pitchDictionaries = listOf(File("/dicts/Pitch/Pitch")),
        )

        assertArrayEquals(arrayOf("/dicts/Term/JMdict"), bridge.termPaths)
        assertArrayEquals(arrayOf("/dicts/Frequency/Freq"), bridge.freqPaths)
        assertArrayEquals(arrayOf("/dicts/Pitch/Pitch"), bridge.pitchPaths)
    }

    private class RecordingDictionaryNativeBridge(
        private val onRebuild: () -> Unit = {},
    ) : DictionaryNativeBridge {
        lateinit var termPaths: Array<String>
        lateinit var freqPaths: Array<String>
        lateinit var pitchPaths: Array<String>

        override fun importDictionary(zipPath: String, outputDir: String, lowRam: Boolean): NativeDictionaryImportResult =
            NativeDictionaryImportResult(
                success = true,
                title = "",
                termCount = 1,
                metaCount = 0,
                freqCount = 0,
                pitchCount = 0,
                mediaCount = 0,
            )

        override fun rebuildQuery(
            termPaths: Array<String>,
            freqPaths: Array<String>,
            pitchPaths: Array<String>,
        ) {
            onRebuild()
            this.termPaths = termPaths
            this.freqPaths = freqPaths
            this.pitchPaths = pitchPaths
        }
    }
}
