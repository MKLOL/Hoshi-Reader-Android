package moe.antimony.hoshi.features.video

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CardInProgressTest {
    @Test
    fun aLookupStaysOpenUntilItsCardIsMade() = runTest {
        val card = CardInProgress(backgroundScope)
        assertFalse(card.holdsLookup)
        card.begin()
        card.begin() // a second card, from a nested definition
        advanceTimeBy(5_000)
        card.end()
        assertTrue(card.holdsLookup)
        card.end()
        assertFalse(card.holdsLookup)
    }

    @Test
    fun aSlowCardDoesNotHoldThePlayerForever() = runTest {
        val card = CardInProgress(backgroundScope, limitMs = 10_000)
        card.begin()
        advanceTimeBy(9_999)
        assertTrue(card.holdsLookup)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(card.holdsLookup)
        card.end()
        card.end()
        card.begin()
        assertTrue("the next card holds it again", card.holdsLookup)
    }
}
