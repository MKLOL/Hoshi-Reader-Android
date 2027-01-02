package moe.antimony.hoshi.features.reader.sentence

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getTextLayoutResult
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.sp
import moe.antimony.hoshi.features.reader.ReaderSelectionData
import moe.antimony.hoshi.features.reader.ReaderSelectionRect
import moe.antimony.hoshi.ui.theme.LocalPlatformDensity

/** Without this a device in another language draws characters such as 直 and 誤 with their Chinese shapes. */
internal val JapaneseGlyphs = LocaleList(Locale("ja-JP"))

/** For notes that explain Japanese words, whose tables and headings take their styles from the theme. */
internal fun Typography.withJapaneseGlyphs(): Typography {
    fun TextStyle.japanese() = copy(localeList = JapaneseGlyphs)
    return copy(
        titleLarge = titleLarge.japanese(), titleMedium = titleMedium.japanese(), titleSmall = titleSmall.japanese(),
        bodyLarge = bodyLarge.japanese(), bodyMedium = bodyMedium.japanese(), bodySmall = bodySmall.japanese(),
        labelLarge = labelLarge.japanese(), labelMedium = labelMedium.japanese(),
    )
}

/**
 * Native paragraph layout with each complete ruby base in one inline placeholder. Alternate
 * text is the original base, so accessibility, sentence offsets and surrounding text stay intact.
 * The reading participates in measurement instead of being painted over a word that can wrap.
 */
@Composable
internal fun SentenceText(
    sentence: ReaderSentence,
    highlight: IntRange?,
    foreground: Color,
    fontFamily: FontFamily,
    fontSizeSp: Float,
    lineHeightMultiplier: Float,
    showFurigana: Boolean,
    screenOrigin: () -> Offset,
    onTapOutside: () -> Unit,
    onWordTap: (ReaderSelectionData) -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
    textAlign: TextAlign = TextAlign.Start,
    /** A tap on punctuation or a space, where no word can start. */
    onTapSeparator: () -> Unit = onTapOutside,
    balanceLines: Boolean = false,
    /** Leave a read-only preview's taps and accessibility actions to its enclosing list item. */
    preview: Boolean = false,
    /** Optional one-line-per-authored-line sizing, including actual inline ruby widths. */
    fitFont: ((requestedSp: Float, naturalPx: Int, availablePx: Int) -> Float)? = null,
) {
    val density = LocalDensity.current
    val selectionDensity by rememberUpdatedState(LocalPlatformDensity.current ?: density)
    val currentScreenOrigin by rememberUpdatedState(screenOrigin)
    val currentOnTapOutside by rememberUpdatedState(onTapOutside)
    val currentOnTapSeparator by rememberUpdatedState(onTapSeparator)
    val currentOnWordTap by rememberUpdatedState(onWordTap)
    val textMeasurer = rememberTextMeasurer()
    val groups = remember(sentence.text, sentence.ruby) { sentenceRubyGroups(sentence.text, sentence.ruby) }
    var layout by remember(sentence) { mutableStateOf<TextLayoutResult?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val requestedStyle = TextStyle(
        color = foreground,
        fontFamily = fontFamily,
        fontSize = fontSizeSp.sp,
        fontWeight = FontWeight.Normal,
        textAlign = TextAlign.Start,
        localeList = JapaneseGlyphs,
    )

    BoxWithConstraints {
        val availableWidth = with(density) { maxWidth.toPx() }
        val (plainStyle, measuredGroups) = remember(
            sentence.text, groups, requestedStyle, highlight, showFurigana, availableWidth, textMeasurer, density, fitFont,
        ) {
            fun measureAt(plainStyle: TextStyle): List<MeasuredSentenceRuby> {
                val readingStyle = plainStyle.copy(fontSize = plainStyle.fontSize * 0.5f)
                fun measure(group: SentenceRubyGroup): MeasuredSentenceRuby {
                    val readings = if (showFurigana) group.annotations.map { annotation ->
                        annotation to textMeasurer.measure(annotation.reading, readingStyle, softWrap = false, maxLines = 1)
                    } else emptyList()
                    val base = buildAnnotatedString {
                        append(group.base)
                        // A long child reading reserves space over its own base; it must not drift
                        // over an unannotated neighbor just because both belong to one compound.
                        readings.forEach { (annotation, reading) ->
                            val end = annotation.start + annotation.length
                            val child = group.base.substring(annotation.start, end)
                            val childWidth = textMeasurer.measure(child, plainStyle, softWrap = false, maxLines = 1).size.width
                            val extra = (reading.size.width - childWidth).coerceAtLeast(0).toFloat()
                            if (extra > 0f) addStyle(
                                SpanStyle(letterSpacing = with(density) { (extra / child.codePointCount(0, child.length)).toSp() }),
                                annotation.start, end,
                            )
                        }
                        highlight?.let { range ->
                            val start = maxOf(group.start, range.first)
                            val end = minOf(group.end, range.last + 1)
                            if (start < end) addStyle(
                                SpanStyle(background = foreground.copy(alpha = 0.18f)),
                                start - group.start,
                                end - group.start,
                            )
                        }
                    }
                    val baseLayout = textMeasurer.measure(base, plainStyle, softWrap = false, maxLines = 1)
                    val measuredReadings = readings.map { (annotation, reading) ->
                        val bounds = (annotation.start until annotation.start + annotation.length).map { baseLayout.getBoundingBox(it) }
                        val center = (bounds.minOf { it.left } + bounds.maxOf { it.right }) / 2f
                        MeasuredSentenceReading(reading, center - reading.size.width / 2f)
                    }
                    val left = minOf(0f, measuredReadings.minOfOrNull { it.left } ?: 0f)
                    val right = maxOf(baseLayout.size.width.toFloat(), measuredReadings.maxOfOrNull { it.left + it.layout.size.width } ?: 0f)
                    val placement = sentenceRubyPlacement(
                        right - left,
                        baseLayout.size.height.toFloat(),
                        0f,
                        measuredReadings.maxOfOrNull { it.layout.size.height.toFloat() } ?: 0f,
                        availableWidth,
                    )
                    return MeasuredSentenceRuby(
                        group,
                        baseLayout,
                        measuredReadings,
                        placement.copy(baseLeft = placement.baseLeft - left * placement.scale),
                        naturalWidth = right - left,
                    )
                }
                // Measure each atom once: deciding whether a compound fits already measured it.
                val cache = HashMap<SentenceRubyGroup, MeasuredSentenceRuby>()
                fun measured(group: SentenceRubyGroup) = cache.getOrPut(group) { measure(group) }
                return fitSentenceRubyGroups(groups, availableWidth) { measured(it).naturalWidth }.map(::measured)
            }
            val initial = measureAt(requestedStyle)
            if (fitFont == null || !availableWidth.isFinite()) return@remember requestedStyle to initial
            fun width(style: TextStyle, items: List<MeasuredSentenceRuby>) = textMeasurer.measure(
                AnnotatedString(sentence.text), style, softWrap = false,
                placeholders = items.map {
                    AnnotatedString.Range(it.placeholder(density), it.group.start, it.group.end)
                },
            ).size.width
            // Measure without soft wraps, preserving explicit newlines. A reading wider
            // than its base changes both the break point and the tappable glyph positions.
            val fitted = fitFont(fontSizeSp, width(requestedStyle, initial), availableWidth.toInt())
            if (fitted >= fontSizeSp) return@remember requestedStyle to initial
            val style = requestedStyle.copy(fontSize = fitted.sp)
            val adjusted = measureAt(style)
            // Each inline box rounds independently. Retry once with the measured
            // overshoot, keeping the original sizing policy and its readability floor.
            val actual = width(style, adjusted)
            if (actual <= availableWidth) return@remember style to adjusted
            val corrected = fitFont(fontSizeSp, kotlin.math.ceil(actual * fontSizeSp / fitted).toInt(), availableWidth.toInt())
            if (corrected >= fitted) return@remember requestedStyle to initial
            val retryStyle = requestedStyle.copy(fontSize = corrected.sp)
            val retry = measureAt(retryStyle)
            if (width(retryStyle, retry) <= availableWidth) retryStyle to retry else requestedStyle to initial
        }
        // The pointer handler lives for the sentence, but fonts, pane width and visibility change.
        val currentGroups by rememberUpdatedState(measuredGroups)
        // The atoms that fit this pane; placeholders below are numbered in this same order.
        val fittedGroups = measuredGroups.map { it.group }
        val annotated = remember(sentence.text, fittedGroups) {
            buildAnnotatedString {
                var position = 0
                fittedGroups.forEachIndexed { index, group ->
                    append(sentence.text.substring(position, group.start))
                    appendInlineContent("ruby-$index", group.base)
                    position = group.end
                }
                append(sentence.text.substring(position))
            }
        }
        val inlineContent = measuredGroups.mapIndexed { index, measured ->
            "ruby-$index" to InlineTextContent(
                measured.placeholder(density),
            ) {
                val tag = when {
                    !preview -> "sentence-ruby-$index"
                    measured.readings.isEmpty() -> "preview-base-$index"
                    else -> "preview-ruby-$index"
                }
                Canvas(Modifier.fillMaxSize().testTag(tag).semantics {
                    getTextLayoutResult { result -> result.add(measured.base); true }
                    this[SentenceRubyBaseBounds] = Rect(
                        measured.placement.baseLeft,
                        measured.placement.baseTop,
                        measured.placement.baseLeft + measured.base.size.width * measured.placement.scale,
                        measured.placement.baseTop + measured.base.size.height * measured.placement.scale,
                    )
                }) {
                    val placement = measured.placement
                    withTransform({
                        translate(placement.baseLeft, placement.baseTop)
                        scale(placement.scale, placement.scale, pivot = Offset.Zero)
                    }) { drawText(measured.base) }
                    measured.readings.forEach { reading ->
                        withTransform({
                            translate(placement.baseLeft + reading.left * placement.scale, 0f)
                            scale(placement.scale, placement.scale, pivot = Offset.Zero)
                        }) { drawText(reading.layout) }
                    }
                }
            }
        }.toMap()
        val lineHeight = with(density) {
            maxOf(
                plainStyle.fontSize.toPx() * lineHeightMultiplier,
                measuredGroups.maxOfOrNull { it.placement.height } ?: 0f,
            ).toSp()
        }
        Text(
            text = annotated,
            inlineContent = inlineContent,
            style = plainStyle.copy(lineHeight = lineHeight, textAlign = textAlign,
                lineBreak = if (balanceLines) LineBreak(LineBreak.Strategy.Balanced, LineBreak.Strictness.Strict,
                    LineBreak.WordBreak.Phrase) else plainStyle.lineBreak),
            onTextLayout = { layout = it },
            modifier = modifier
                .testTag(if (preview) "preview-text" else "sentence-text")
                .drawBehind {
                    val range = highlight ?: return@drawBehind
                    val paragraph = layout ?: return@drawBehind
                    // A paragraph background spans all the space reserved for readings.
                    // Align plain characters to the inline base, including on wrapped lines.
                    val reference = measuredGroups.indexOfFirst { it.placement.scale == 1f }
                    val placeholder = paragraph.placeholderRects.getOrNull(reference)
                    val base = measuredGroups.getOrNull(reference)?.base
                        ?: textMeasurer.measure("あ", plainStyle)
                    val descent = if (placeholder != null) {
                        val line = paragraph.getLineForOffset(fittedGroups[reference].start)
                        placeholder.bottom - paragraph.getLineBaseline(line)
                    } else base.size.height - base.firstBaseline
                    for (offset in maxOf(0, range.first)..minOf(sentence.text.lastIndex, range.last)) {
                        if (fittedGroups.any { offset >= it.start && offset < it.end }) continue
                        val box = paragraph.getBoundingBox(offset)
                        if (box.width <= 0f) continue
                        val line = paragraph.getLineForOffset(offset)
                        val bottom = paragraph.getLineBaseline(line) + descent
                        drawRect(foreground.copy(alpha = 0.18f), Offset(box.left, bottom - base.size.height),
                            Size(box.width, base.size.height.toFloat()))
                    }
                }
                .onGloballyPositioned { origin = it.positionInRoot() }
                .pointerInput(sentence, preview) {
                    if (preview) return@pointerInput
                    detectTapGestures { tap ->
                        val current = layout
                        if (current == null || sentence.text.isEmpty() || tap.y !in 0f..current.size.height.toFloat()) {
                            currentOnTapOutside()
                            return@detectTapGestures
                        }
                        val inlineIndex = current.placeholderRects.indexOfFirst { it?.contains(tap) == true }
                        val measured = currentGroups.getOrNull(inlineIndex)
                        val hit: Pair<Int, Rect> = if (measured != null) {
                            val placeholder = current.placeholderRects[inlineIndex]!!
                            val placement = measured.placement
                            val baseOrigin = placeholder.topLeft + Offset(placement.baseLeft, placement.baseTop)
                            val local = (tap - baseOrigin) / placement.scale
                            val offset = sentenceRubyHitOffset(
                                measured.group,
                                characterAt(measured.base, local.copy(y = measured.base.size.height / 2f)),
                            )
                            val bounds = measured.base.getBoundingBox(offset - measured.group.start)
                            offset to Rect(
                                baseOrigin + bounds.topLeft * placement.scale,
                                baseOrigin + bounds.bottomRight * placement.scale,
                            )
                        } else {
                            val line = current.getLineForVerticalPosition(tap.y)
                            if (tap.x < current.getLineLeft(line) || tap.x > current.getLineRight(line)) {
                                currentOnTapOutside()
                                return@detectTapGestures
                            }
                            val offset = characterAt(current, tap)
                            offset to current.getBoundingBox(offset)
                        }
                        val query = sentenceLookupQuery(sentence.text, hit.first)
                        if (query == null || query.text.isBlank()) {
                            currentOnTapSeparator()
                            return@detectTapGestures
                        }
                        val box = hit.second
                        val shift = origin - currentScreenOrigin()
                        val rect = with(selectionDensity) {
                            ReaderSelectionRect(
                                x = (box.left + shift.x).toDp().value.toDouble(),
                                y = (box.top + shift.y).toDp().value.toDouble(),
                                width = box.width.toDp().value.toDouble(),
                                height = box.height.toDp().value.toDouble(),
                            )
                        }
                        currentOnWordTap(
                            ReaderSelectionData(
                                text = query.text,
                                sentence = sentence.text,
                                rect = rect,
                                normalizedOffset = sentence.start + EpubSentenceSegmenter.matchableCount(sentence.text, query.startOffset),
                                sentenceOffset = query.startOffset,
                            ),
                        )
                    }
                },
        )
    }
}

private data class MeasuredSentenceRuby(
    val group: SentenceRubyGroup,
    val base: TextLayoutResult,
    val readings: List<MeasuredSentenceReading>,
    val placement: SentenceRubyPlacement,
    /** Unscaled width of the base plus any reading overhang, before fitting the pane. */
    val naturalWidth: Float,
)

private data class MeasuredSentenceReading(val layout: TextLayoutResult, val left: Float)

/** Relative visual base bounds, also useful to inspect a shrunken word in accessibility tests. */
internal val SentenceRubyBaseBounds = SemanticsPropertyKey<Rect>("SentenceRubyBaseBounds")

/** Text hit testing returns a caret; use the glyph under the finger on either side of it. */
private fun characterAt(layout: TextLayoutResult, point: Offset): Int {
    val text = layout.layoutInput.text.text
    return sentenceCharacterHit(text, layout.getOffsetForPosition(point), point.x, point.y) { start, end ->
        var bounds = layout.getBoundingBox(start)
        for (offset in start + 1 until end) {
            val next = layout.getBoundingBox(offset)
            bounds = Rect(
                minOf(bounds.left, next.left), minOf(bounds.top, next.top),
                maxOf(bounds.right, next.right), maxOf(bounds.bottom, next.bottom),
            )
        }
        SentenceGlyphBounds(bounds.left, bounds.top, bounds.right, bounds.bottom)
    }
}

private fun MeasuredSentenceRuby.placeholder(density: Density) = with(density) {
    Placeholder(placement.width.toSp(), placement.height.toSp(), PlaceholderVerticalAlign.TextBottom)
}
