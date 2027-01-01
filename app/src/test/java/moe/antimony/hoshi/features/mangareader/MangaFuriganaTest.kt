package moe.antimony.hoshi.features.mangareader

import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaFuriganaTest {
    @Test
    fun pronounUsesEverydayJapaneseExceptInFormalPlurals() {
        assertTrue(MangaFuriganaSpan(4, 1, "わたし") in MangaFurigana.annotations("（先生）私です。"))
        for (formal in listOf("私ども", "私共")) {
            assertEquals(formal, MangaFuriganaSpan(0, 1, "わたくし"), MangaFurigana.annotations(formal).first())
        }
        assertEquals(MangaFuriganaSpan(0, 2, "しりつ"), MangaFurigana.annotations("私立").single())
    }

    @Test
    fun knownCompoundsUseDictionaryReadingsInHiragana() {
        assertEquals(
            listOf(MangaFuriganaSpan(0, 3, "にほんご"), MangaFuriganaSpan(4, 2, "べんきょう")),
            MangaFurigana.annotations("日本語を勉強する。"),
        )
        // These cannot be read by assigning a fixed reading to each character.
        assertEquals(listOf(MangaFuriganaSpan(0, 2, "おとな")), MangaFurigana.annotations("大人"))
        assertEquals(listOf(MangaFuriganaSpan(0, 2, "きょう")), MangaFurigana.annotations("今日"))
    }

    @Test
    fun oneOrTwoPeopleHaveTheirOwnReadingsButLongerNumbersDoNot() {
        fun readings(text: String) = MangaFurigana.annotations(text).map { text.substring(it.start, it.start + it.length) + it.reading }
        assertEquals(listOf("一人ひとり", "行い"), readings("一人で行く"))
        assertEquals(listOf("二人ふたり", "話はなし"), readings("二人の話"))
        assertEquals(listOf("一人ひとり", "一人ひとり"), readings("一人一人"))
        assertEquals(listOf("十じゅう", "一いち", "人にん"), readings("十一人"))
        assertEquals(listOf("二に", "十じゅう", "二に", "人にん"), readings("二十二人"))
        assertEquals(listOf("三さん", "人にん"), readings("三人"))
        assertEquals(listOf("一いち", "人前にんまえ"), readings("一人前"))
    }

    @Test
    fun wordsTheDictionarySplitsAreReadAsOneWord() {
        fun readings(text: String) = MangaFurigana.annotations(text).map { text.substring(it.start, it.start + it.length) + it.reading }
        for (sentence in listOf("%s", "この%sは強い。", "%sに行く。", "私は%sだ。")) {
            for ((word, reading) in mapOf(
                "王都" to "おうと", "聖剣" to "せいけん", "聖騎士" to "せいきし", "獣人" to "じゅうじん", "剣聖" to "けんせい",
            )) {
                assertTrue("$sentence $word", word + reading in readings(sentence.format(word)))
            }
        }
        assertEquals(listOf("魔導まどう", "書しょ"), readings("魔導書"))
        assertEquals(listOf("聖騎士せいきし", "団だん"), readings("聖騎士団"))
        assertEquals(listOf("鍛冶かじ", "師し"), readings("鍛冶師"))
        // Longer words that only contain the same characters keep their own reading.
        assertEquals(listOf("女王じょおう", "都市とし"), readings("女王都市"))
        assertEquals(listOf("魔王まおう", "都合つごう"), readings("魔王都合"))
        // The dictionary already reads the usual fantasy vocabulary.
        for ((word, reading) in mapOf(
            "王国" to "おうこく", "王女" to "おうじょ", "王宮" to "おうきゅう", "魔王" to "まおう", "勇者" to "ゆうしゃ",
            "帝都" to "ていと", "聖女" to "せいじょ", "騎士団" to "きしだん", "迷宮" to "めいきゅう", "召喚" to "しょうかん",
        )) assertEquals(reading, MangaFurigana.annotations(word).joinToString("") { it.reading })
    }

    @Test
    fun knownReadingsNeverTokenize() {
        val text = "既知の読み方"
        assertNull(MangaFurigana.known(text))
        val spans = MangaFurigana.annotations(text)
        assertEquals(spans, MangaFurigana.known(text))
        assertEquals(emptyList<MangaFuriganaSpan>(), MangaFurigana.known("かなだけ"))
    }

    @Test
    fun inflectionsLeaveOkuriganaInTheBaseText() {
        assertEquals(listOf(MangaFuriganaSpan(0, 1, "た")), MangaFurigana.annotations("食べました"))
        assertEquals(
            listOf(MangaFuriganaSpan(0, 1, "と"), MangaFuriganaSpan(2, 1, "もど")),
            MangaFurigana.annotations("取り戻す"),
        )
        assertEquals(
            listOf(MangaFuriganaSpan(0, 1, "もう"), MangaFuriganaSpan(2, 1, "こ")),
            MangaFurigana.annotations("申し込む"),
        )
        assertEquals(listOf(MangaFuriganaSpan(1, 1, "いわ")), MangaFurigana.annotations("お祝い"))
    }

    @Test
    fun whitespaceNewlinesRepeatedTokensAndEmojiRetainOriginalUtf16Offsets() {
        val text = "😀  日本語\n食べる\n食べる！"
        val spans = MangaFurigana.annotations(text)
        assertEquals(
            listOf(
                MangaFuriganaSpan(4, 3, "にほんご"),
                MangaFuriganaSpan(8, 1, "た"),
                MangaFuriganaSpan(12, 1, "た"),
            ),
            spans,
        )
        assertEquals(listOf("日本語", "食", "食"), spans.map { text.substring(it.start, it.start + it.length) })
        assertEquals(spans, MangaFurigana.annotations(text))
    }

    @Test
    fun kanaPunctuationLatinAndUnknownKanjiDoNotReceiveGuessedReadings() {
        for (text in listOf("", "かなカナです！", "<ruby>hello</ruby>", "𠮷𠮷𠮷")) {
            assertTrue(text, MangaFurigana.annotations(text).isEmpty())
        }
        val text = "𠮷𠮷𠮷\n学校"
        assertEquals(listOf(MangaFuriganaSpan(7, 2, "がっこう")), MangaFurigana.annotations(text))
    }

    @Test
    fun unusuallyLargeOcrInputFallsBackToPlainText() {
        assertTrue(MangaFurigana.annotations("漢".repeat(8_193)).isEmpty())
    }

    @Test
    fun concurrentPageRequestsReturnConsistentReadingsWithoutMutableSharedLists() {
        val executor = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 24).map { index ->
                executor.submit<List<MangaFuriganaSpan>> {
                    MangaFurigana.annotations("${index}番。食べました。日本語。")
                }
            }
            futures.forEachIndexed { index, future ->
                val text = "${index}番。食べました。日本語。"
                val spans = future.get()
                assertFalse(spans.isEmpty())
                assertTrue(spans.any { text.substring(it.start, it.start + it.length) == "食" && it.reading == "た" })
                assertTrue(spans.any { text.substring(it.start, it.start + it.length) == "日本語" && it.reading == "にほんご" })
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
