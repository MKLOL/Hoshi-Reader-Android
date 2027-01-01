package moe.antimony.hoshi.features.video

import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.node.BulletList
import org.commonmark.node.Heading
import org.commonmark.node.StrongEmphasis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStudyContentTest {
    @Test fun historyKeepsBothSpeakersAndStopsBeforeNotesOrVocabulary() {
        val table = "| Word | Reading |\n| --- | --- |\n| 駅 | えき |"
        assertEquals("Where?\nThe station.", videoTranslationPreview("**Where?**\nThe station.\n**Grammar:** notes"))
        assertEquals("At the station.", videoTranslationPreview("At the station.\n" + table))
        assertEquals("First", videoTranslationPreview("## Heading\n\nFirst\n\nSecond"))
        assertNull(videoTranslationPreview(null))
        assertNull(videoTranslationPreview("  "))
        assertNull(videoTranslationPreview("**Grammar:** notes\n\nSecond"))
        assertNull(videoTranslationPreview(table + "\n\nNotes"))
    }

    @Test fun nativeExamplesKeepTheOriginalReadingAndTranslationAndLeaveMarkdownIntact() {
        val blocks = videoLessonBlocks(
            "## Intro\n\n### 1\n\n**Expression** here.\n\n" +
                "駅（えき）まで 歩(ある)く。  \nI walk to the station.\n(Literally, as far as the station.)\n\n" +
                "| Word | Reading |\n| --- | --- |\n| 行（い）く | いく |\n\n- 町（まち）です。",
        )
        assertEquals(6, blocks.size)
        assertTrue((blocks[0] as LessonBlock.Article).document.firstChild is Heading)
        assertEquals("1", (blocks[1] as LessonBlock.Part).number)
        assertTrue((blocks[2] as LessonBlock.Article).document.firstChild.firstChild is StrongEmphasis)
        val example = blocks[3] as LessonBlock.Example
        assertEquals("駅まで 歩く。", example.sentence.text)
        assertEquals(listOf("えき", "ある"), example.sentence.ruby.map { it.reading })
        assertEquals("I walk to the station.\n(Literally, as far as the station.)", example.translation)
        val table = blocks[4] as LessonBlock.Table
        assertTrue(table.document.firstChild is TableBlock)
        assertEquals(2, table.columns)
        assertTrue((blocks[5] as LessonBlock.Article).document.firstChild is BulletList)
    }

    @Test fun codeListsProseAndSpeakerParenthesesNeverBecomeExamples() {
        val markdown = "## 2026\n\nRead 町（まち） here.\n\n（ねこ）です。\n\n**学校（がっこう）です。**\n\n" +
            "\u0060駅（えき）\u0060\n\n> 町（まち）です。\n\n- 町（まち）です。"
        val article = videoLessonBlocks(markdown).single() as LessonBlock.Article
        assertEquals(7, generateSequence(article.document.firstChild) { it.next }.count())
    }

    @Test fun automaticReadingsOnlyFillTheGapsAroundAnExplicitPronunciation() {
        val example = videoLessonBlocks("私（わたくし）は日本語を勉強する。").single() as LessonBlock.Example
        assertEquals("私は日本語を勉強する。", example.sentence.text)
        assertEquals(listOf("わたくし", "にほんご", "べんきょう"), example.sentence.ruby.map { it.reading })
        assertEquals("", example.translation)
    }
}
