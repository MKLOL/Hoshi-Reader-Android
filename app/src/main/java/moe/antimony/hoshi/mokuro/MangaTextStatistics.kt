package moe.antimony.hoshi.mokuro

import moe.antimony.hoshi.epub.DeviceIdentity
import moe.antimony.hoshi.epub.StatisticsMerge

typealias MangaTextStatistic = moe.sui.booksync.MangaTextStatistic

/** Collapses duplicate (day, device) entries, keeping the most recently modified one, like `statistics.json`. */
fun List<MangaTextStatistic>.deduplicateMangaTextStatistics(): List<MangaTextStatistic> =
    StatisticsMerge.mangaText(this)

/** Entries recorded before devices were tracked belong to [device], the device that wrote them. */
fun List<MangaTextStatistic>.attributedTo(device: DeviceIdentity): List<MangaTextStatistic> =
    map { if (it.deviceId == null) it.copy(deviceId = device.id, deviceName = device.name) else it }

/** Characters of OCR text on the page; whitespace between columns is not text that was read. */
fun MokuroPage.ocrCharacterCount(): Int =
    textBoxes.sumOf { box -> box.lines.sumOf { line -> line.count { !it.isWhitespace() } } }

/**
 * OCR characters on the pages a forward turn from [fromPageIndex] to [toPageIndex] leaves
 * behind, i.e. pages `[from, to)`. A backward turn or a jump to the same page reads nothing
 * new, matching how pages are counted.
 */
fun MokuroBook.ocrCharactersTurnedPast(fromPageIndex: Int, toPageIndex: Int): Int {
    val from = fromPageIndex.coerceAtLeast(0)
    val to = toPageIndex.coerceAtMost(pages.size)
    if (to <= from) return 0
    var total = 0
    for (index in from until to) {
        total += pages[index].ocrCharacterCount()
    }
    return total
}
