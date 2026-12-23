package moe.antimony.hoshi.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LookupTextTest {
    private val high = '\uD842'
    private val low = '\uDFB7'
    private val replacement = '�'

    @Test
    fun textWithoutSurrogatesIsReturnedAsIs() {
        val text = "吉野家で食べる abc 123"
        assertSame(text, text.asNativeLookupText())
    }

    @Test
    fun completeSurrogatePairsAreKept() {
        val text = "𠮷野家"
        assertEquals(text, text.asNativeLookupText())
    }

    @Test
    fun loneHighSurrogateAtEndIsReplaced() {
        assertEquals("野家${replacement}", "野家${high}".asNativeLookupText())
    }

    @Test
    fun loneLowSurrogateAtStartIsReplaced() {
        assertEquals("${replacement}野家", "${low}野家".asNativeLookupText())
    }

    @Test
    fun highSurrogateFollowedByNonLowIsReplacedAndTheFollowingCharacterKept() {
        assertEquals("${replacement}野", "${high}野".asNativeLookupText())
    }

    @Test
    fun loneLowSurrogateBeforeACompletePairIsReplacedAndThePairKept() {
        assertEquals("${replacement}𠮷", "${low}𠮷".asNativeLookupText())
        assertEquals("𠮷${replacement}𠮷", "𠮷${low}𠮷".asNativeLookupText())
    }

    @Test
    fun consecutiveLoneSurrogatesAreEachReplaced() {
        assertEquals("$replacement${replacement}", "$high${high}".asNativeLookupText())
        assertEquals("$replacement${replacement}", "$low${low}".asNativeLookupText())
        assertEquals("$replacement${replacement}", "$low${high}".asNativeLookupText())
    }

    @Test
    fun mixedTextKeepsPairsAndReplacesOnlyTheBrokenUnits() {
        val text = "a${high}b𠮷${low}"
        assertEquals("a${replacement}b𠮷${replacement}", text.asNativeLookupText())
    }

    @Test
    fun nulIsReplacedBecauseTheNativeDecoderRejectsIt() {
        assertEquals("猫${replacement}", "猫\u0000".asNativeLookupText())
        assertEquals("${replacement}a${replacement}𠮷", "\u0000a\u0000𠮷".asNativeLookupText())
    }

    @Test
    fun utf16LengthAndCodePointCountArePreserved() {
        for (text in listOf("野家${high}", "${low}野家", "a${high}b𠮷${low}", "$high${high}", "𠮷${high}𠮷")) {
            val sanitized = text.asNativeLookupText()
            assertEquals(text, text.length, sanitized.length)
            assertEquals(text, text.codePointCount(0, text.length), sanitized.codePointCount(0, sanitized.length))
        }
    }
}
