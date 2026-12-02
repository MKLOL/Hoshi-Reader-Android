package moe.antimony.hoshi.features.mangareader

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntRect
import androidx.core.view.ViewCompat
import kotlin.math.roundToInt

/** The camera can occupy a single corner. Reserve its height only for controls in its path. */
@Composable
internal fun Modifier.mangaTopControlInsets(): Modifier {
    val top = WindowInsets.displayCutout.getTop(LocalDensity.current)
    val cutouts = ViewCompat.getRootWindowInsets(LocalView.current)?.displayCutout?.boundingRects.orEmpty()
        .map { IntRect(it.left, it.top, it.right, it.bottom) }
    val sides = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)
    return windowInsetsPadding(sides).windowInsetsPadding(WindowInsets.systemBars.only(WindowInsetsSides.Top))
        .mangaCameraClearance(top, cutouts)
}

@Composable
internal fun Modifier.mangaCameraClearance(safeTop: Int, cutouts: List<IntRect>): Modifier {
    if (safeTop == 0) return this
    var bounds by remember { mutableStateOf<IntRect?>(null) }
    val gap = bounds?.let { row ->
        val topCutouts = cutouts.filter { it.top < safeTop && it.bottom > 0 }
        val bottom = if (topCutouts.isEmpty()) safeTop else topCutouts
            .filter { it.left < row.right && it.right > row.left }
            .maxOfOrNull { it.bottom } ?: 0
        (bottom - row.top).coerceAtLeast(0)
    } ?: safeTop
    return onGloballyPositioned {
        val origin = it.positionInWindow()
        val left = origin.x.roundToInt()
        val top = origin.y.roundToInt()
        bounds = IntRect(left, top, left + it.size.width, top)
    }.padding(top = with(LocalDensity.current) { gap.toDp() })
}
