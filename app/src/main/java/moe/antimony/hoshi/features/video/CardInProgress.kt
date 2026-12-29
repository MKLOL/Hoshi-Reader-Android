package moe.antimony.hoshi.features.video

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps a video's lookup open while its Anki card is being made. The picture and the sound come from
 * the paused player, so closing the lookup gave the card up without a word. It never holds the player
 * for longer than [limitMs], however long Anki takes.
 */
internal class CardInProgress(private val scope: CoroutineScope, private val limitMs: Long = 10_000L) {
    var holdsLookup by mutableStateOf(false)
        private set
    private var cards = 0
    private var release: Job? = null

    fun begin() {
        cards++
        holdsLookup = true
        release?.cancel()
        release = scope.launch {
            delay(limitMs)
            holdsLookup = false
        }
    }

    fun end() {
        cards = (cards - 1).coerceAtLeast(0)
        if (cards > 0) return
        release?.cancel()
        holdsLookup = false
    }
}

/** While [holds], touches that begin outside the card reach nothing. The dictionary itself still scrolls. */
internal fun Modifier.consumeTouchesOutsideCard(holds: () -> Boolean, isOnCard: (Offset) -> Boolean): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!holds() || isOnCard(down.position)) return@awaitEachGesture
            down.consume()
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
