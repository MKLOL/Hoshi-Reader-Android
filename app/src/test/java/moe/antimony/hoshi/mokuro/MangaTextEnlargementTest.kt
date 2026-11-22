package moe.antimony.hoshi.mokuro

import org.junit.Assert.assertEquals
import org.junit.Test

class MangaTextEnlargementTest {
    @Test
    fun everySupportedSettingPreservesTextSizeOrder() {
        val drafts = MangaSmallTextRules.configuration
        val originals = (1..120).toList()
        for (threshold in drafts.threshold.min..drafts.threshold.max) {
            for (amount in drafts.amount.min..drafts.amount.max) {
                val output = MangaSmallTextRules.fontSizes(originals, true, amount, threshold)
                assertEquals(originals.size, output.size)
                check(output.zipWithNext().all { (smaller, larger) -> smaller <= larger }) {
                    "Size order changed at amount $amount cutoff $threshold"
                }
                originals.zip(output).forEach { (original, result) ->
                    check(if (original < threshold) result in original..threshold else result == original) {
                        "Invalid size $result at source $original amount $amount cutoff $threshold"
                    }
                }
            }
        }
    }

    @Test
    fun presetAndSliderValuesKeepTheAndroidBaseline() {
        val configuration = MangaSmallTextRules.configuration
        assertEquals(MangaTextSlider(0, 100, 5), configuration.amount)
        assertEquals(MangaTextSlider(10, 60, 1), configuration.threshold)
        assertEquals(19, configuration.amount.sliderSteps)
        assertEquals(49, configuration.threshold.sliderSteps)
        assertEquals(
            listOf(
                MangaTextPreset("subtle", 25, 24), MangaTextPreset("balanced", 50, 30),
                MangaTextPreset("strong", 75, 40),
            ),
            configuration.presets,
        )
        val originals = listOf(12, 20, 30, 40, 12)
        assertEquals(
            listOf(listOf(15, 21, 30, 40, 15), listOf(21, 25, 30, 40, 21), listOf(33, 35, 37, 40, 33)),
            configuration.presets.map { MangaSmallTextRules.fontSizes(originals, true, it.amount, it.threshold) },
        )
    }

    @Test
    fun corruptedStoredSizesClampToAndroidLimitsAndPreserveBatchOrder() {
        val originals = listOf(Int.MIN_VALUE, -10, 0, 1, 6, 50, Int.MAX_VALUE)
        assertEquals(
            listOf(10, 10, 10, 10, 10, 50, Int.MAX_VALUE),
            MangaSmallTextRules.fontSizes(originals, true, Int.MAX_VALUE, Int.MIN_VALUE),
        )
        assertEquals(
            listOf(1, 1, 1, 1, 6, 50, Int.MAX_VALUE),
            MangaSmallTextRules.fontSizes(originals, false, Int.MAX_VALUE, Int.MAX_VALUE),
        )
        assertEquals(emptyList<Int>(), MangaSmallTextRules.fontSizes(emptyList(), true))
    }

    @Test
    fun defaultMatchesPreviousCurveAndLeavesLargeTextAlone() {
        assertEquals(listOf(21, 25, 30, 40), listOf(12, 20, 30, 40).map { mangaRevealFontSize(it, true) })
        assertEquals(27, mangaRevealFontSize(25, true))
    }

    @Test
    fun amountFillsTheGapToTheCutoffWithoutChangingLargerText() {
        assertEquals(30, mangaRevealFontSize(1, true, 58, 51))
        assertEquals(15, mangaRevealFontSize(12, true, 25, 24))
        assertEquals(33, mangaRevealFontSize(12, true, 75, 40))
        assertEquals(20, mangaRevealFontSize(20, true, 0, 60))
        assertEquals(60, mangaRevealFontSize(20, true, 100, 60))
        assertEquals(80, mangaRevealFontSize(80, true, 100, 60))
        assertEquals(12, mangaRevealFontSize(12, false, 100, 60))
    }

    @Test
    fun settingsAreAppliedToOriginalOcrSizeWithoutCompoundingThePreviousBoost() {
        val box = MokuroTextBox(0, 0, 100, 100, 21, false, listOf("文字"), originalFontSize = 12)
        assertEquals(12, box.revealFontSize(false))
        assertEquals(21, box.revealFontSize(true))
        assertEquals(33, box.revealFontSize(true, 75, 40))
        assertEquals(21, box.revealFontSize(true))
    }
}
