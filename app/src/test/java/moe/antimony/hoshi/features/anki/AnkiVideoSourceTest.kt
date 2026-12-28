package moe.antimony.hoshi.features.anki

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnkiVideoSourceTest {
    @Test fun onlyExactDefaultsGetTheVideoSpecificMapping() {
        val model = AnkiNoteType(1L, "Lapis", listOf(
            "Expression", "Picture", "SentenceFurigana", "SentenceTranslation", "Glossary",
        ))
        val defaults = model.defaultMappings()
        for (image in listOf("{book-cover}", " {video-screenshot} ")) {
            val saved = defaults + ("Picture" to image)
            val video = model.videoMappings(saved, hasTranslation = true)
            assertEquals("{sentence-furigana}", video["SentenceFurigana"])
            assertEquals("{sentence-translation}", video["SentenceTranslation"])
            assertEquals("{glossary}", video["Glossary"])
            assertEquals(image, video["Picture"])
            assertEquals("{sentence}", saved["SentenceFurigana"])
            assertNull(saved["SentenceTranslation"])
            assertNull(model.videoMappings(saved, hasTranslation = false)["SentenceTranslation"])
        }
        for (custom in listOf(defaults - "Picture", defaults + ("Glossary" to "custom"), emptyMap())) {
            assertEquals(custom, model.videoMappings(custom, true))
        }
    }

    @Test fun aLapisVariantWithoutTranslationFieldAddsTranslationToGlossaryOnlyWhenPresent() {
        val model = AnkiNoteType(2L, "Lapis Variant", listOf("Expression", "Definition"))
        val saved = model.defaultMappings()
        assertEquals(saved, model.videoMappings(saved, false))
        assertTrue(model.videoMappings(saved, true).getValue("Definition").contains("{sentence-translation}"))
    }

    @Test fun basicAndSeiunAudioNotesGetOneFrameAndBothRecordingsWithoutChangingSettings() {
        val models = listOf(
            AnkiNoteType(1L, "Basic", listOf("Front", "Back")),
            AnkiNoteType(2L, "Seiun Audio", listOf("Word", "Reading", "Meaning", "Sentence", "Word Audio", "Sentence Audio")),
        )
        for (model in models) {
            val defaults = model.defaultMappings()
            val video = model.videoMappings(defaults, false)
            for (marker in listOf("{video-screenshot}", "{audio}", "{sasayaki-audio}")) {
                assertEquals(1, video.values.count { marker in it })
            }
            assertFalse(defaults.values.any { "{video-screenshot}" in it })
            val custom = defaults + (model.fields[1] to "my template")
            assertEquals(custom, model.videoMappings(custom, true))
        }
    }

    @Test fun spokenWordPrefersTheActualReadingAndAvoidsSpeakingMarkup() {
        assertEquals("せい", pronunciationText("生", " せい "))
        assertEquals("ニホン", pronunciationText("日本", "ニホン"))
        assertEquals("日本", pronunciationText("日本", "日本[にほん]"))
        assertEquals("鳥", pronunciationText("鳥", ""))
        assertNull(pronunciationText("<ruby>犬</ruby>", ""))
        assertNull(pronunciationText("語".repeat(129), ""))
        assertNull(pronunciationText(" ", ""))
    }

    @Test fun aMissingOrTruncatedVoiceIsNotImportedAsAnAudioFile() {
        assertFalse(ByteArray(44).isWordWave())
        assertFalse(ByteArray(100).isWordWave())
        val wav = "RIFFabcdWAVE".toByteArray() + ByteArray(100)
        assertTrue(wav.isWordWave())
    }
}
