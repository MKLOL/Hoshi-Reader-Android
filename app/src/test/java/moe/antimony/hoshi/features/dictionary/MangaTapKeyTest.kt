package moe.antimony.hoshi.features.dictionary

import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MangaTapKeyTest {
    private fun tap(prefix: String) = ReaderSelectionData(
        text = "そうだ",
        sentence = prefix + "そうだ。",
        rect = ReaderSelectionRect(1.0, 2.0, 3.0, 4.0),
        normalizedOffset = null,
        sentenceOffset = prefix.length,
    )

    @Test fun repeatLookupsCanReuseOnlyTheSameImmediateContext() {
        val first = tap("美味し")
        val cache = mapOf(MangaTapKey(first) to "looks", MangaTapKey(tap("きっと")) to "so")
        assertEquals("looks", cache[MangaTapKey(tap("これは美味し").copy(mangaSelectionSequence = 10L))])
        assertEquals("so", cache[MangaTapKey(tap("きっと"))])
        assertNull(cache[MangaTapKey(first.copy(sentenceOffset = null))])
        assertNull(cache[MangaTapKey(tap("行き"))])
    }

    @Test fun ordinaryAndLessonPopupsCannotReuseEachOthersDefinitions() {
        val ordinary = tap("きっと")
        val lesson = ordinary.copy(studySurface = "そうだ", studyReading = "そうだ", studyMeaning = "that's right")
        val cache = mapOf(MangaTapKey(lesson) to "lesson")
        assertNull(cache[MangaTapKey(ordinary)])
        assertNull(cache[MangaTapKey(lesson.copy(studyMeaning = "I heard"))])
        assertNull(cache[MangaTapKey(lesson.copy(studyReading = "ソウダ"))])
        assertNull(cache[MangaTapKey(lesson.copy(studySurface = "そう"))])
    }
}
