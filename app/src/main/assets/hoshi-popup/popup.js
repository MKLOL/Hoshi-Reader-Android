//
//  popup.js
//  Hoshi Reader
//
//  Copyright © 2026 Manhhao.
//  Copyright © 2023-2025 Yomitan Authors.
//  Copyright © 2021-2022 Yomichan Authors.
//  SPDX-License-Identifier: GPL-3.0-or-later
//

const KANJI_RANGE = '\u4E00-\u9FFF\u3400-\u4DBF\uF900-\uFAFF\u3005';
const KANJI_PATTERN = new RegExp(`[${KANJI_RANGE}]`);
const KANJI_SEGMENT_PATTERN = new RegExp(`[${KANJI_RANGE}]+|[^${KANJI_RANGE}]+`, 'g');
const KANA_PATTERN = /[\u3040-\u30FF\uFF66-\uFF9F]/;
const DEFAULT_HARMONIC_RANK = '9999999';
const SMALL_KANA_SET = new Set('ぁぃぅぇぉゃゅょゎァィゥェォャュョヮ');
const NUMERIC_TAG = /^\d+$/;
// this might not cover every tag
const POS_TAGS = new Set(['n', 'adj-i', 'adj-na', 'adj-no', 'v1', 'vk', 'vs', 'vs-i', 'vs-s', 'vz', 'vi', 'vt']);
let audioUrls = new Map();
let audioRequests = null;
let currentDictionaryMedia = null;
let selectedDictionaries = {};
let dictionaryMediaObserver = null;
let renderGeneration = 0;
let redirectRequest = 0;

if (typeof window.nativePopupButtons !== 'boolean') {
    window.nativePopupButtons = true;
}

function getPopupSelectionText() {
    return window.hoshiSelection?.selection?.text || window.getSelection()?.toString() || '';
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/language/ja/japanese.js#L332
function isStringPartiallyJapanese(str) {
    if (!str) {
        return false;
    }
    for (const c of str) {
        if (window.hoshiSelection?.isCodePointJapanese(c.codePointAt(0))) {
            return true;
        }
    }
    return false;
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L171

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L242

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L182

function getDictionaryMediaUrl(dictionary, path) {
    if (window.dictionaryMediaRequestEndpoint) {
        return `${window.dictionaryMediaRequestEndpoint}?dictionary=${encodeURIComponent(dictionary)}&path=${encodeURIComponent(path)}`;
    }
    return `image://?dictionary=${encodeURIComponent(dictionary)}&path=${encodeURIComponent(path)}`;
}

function observeDictionaryMedia(target, load) {
    if (typeof IntersectionObserver !== 'function') {
        load();
        return;
    }
    if (!dictionaryMediaObserver) {
        dictionaryMediaObserver = new IntersectionObserver((entries, observer) => {
            for (const entry of entries) {
                if (!entry.isIntersecting) continue;
                observer.unobserve(entry.target);
                const fn = entry.target._loadDictionaryMedia;
                delete entry.target._loadDictionaryMedia;
                fn?.();
            }
        }, { root: null, rootMargin: '200px' });
    }
    target._loadDictionaryMedia = load;
    dictionaryMediaObserver.observe(target);
}

function resetDictionaryMediaObserver() {
    dictionaryMediaObserver?.disconnect();
    dictionaryMediaObserver = null;
}

function observePendingDictionaryMedia(root) {
    root.querySelectorAll?.('.gloss-image-container').forEach(target => {
        const fn = target._loadDictionaryMedia;
        if (fn) {
            observeDictionaryMedia(target, fn);
        }
    });
}

function applyDictionaryImageContainerFixes(imageContainer) {
    if (window.disablePopupImageViewportMaxHeight) {
        imageContainer.style.maxHeight = 'none';
    }
}

const COMPACT_GLOSSARIES_ANKI = `.yomitan-glossary ul[data-sc-content="glossary"] > li:not(:first-child)::before, .yomitan-glossary .glossary-list > li:not(:first-child)::before { white-space: pre-wrap; content: " | "; display: inline; color: rgb(119, 119, 119); }
.yomitan-glossary ul[data-sc-content="glossary"] > li, .yomitan-glossary .glossary-list > li { display: inline; }
.yomitan-glossary ul[data-sc-content="glossary"], .yomitan-glossary .glossary-list { display: inline; list-style: none; padding-left: 0px; }`;

// https://github.com/yomidevs/yomitan/blob/d810b2f0842536d24ab82b6cd75d00841710e57b/ext/js/display/structured-content-generator.js#L64
function createDefinitionImage(data, dictionary, exporting = false) {
    const {
        path,
        width = 100,
        height = 100,
        preferredWidth,
        preferredHeight,
        title,
        pixelated,
        imageRendering,
        appearance,
        background,
        collapsed,
        collapsible,
        verticalAlign,
        border,
        borderRadius,
        sizeUnits,
        data: nodeData,
    } = data;

    const hasPreferredWidth = (typeof preferredWidth === 'number');
    const hasPreferredHeight = (typeof preferredHeight === 'number');
    const hasDimensions = (hasPreferredWidth || hasPreferredHeight || typeof data.width === 'number' || typeof data.height === 'number');
    const invAspectRatio = (
                            hasPreferredWidth && hasPreferredHeight ?
                            preferredHeight / preferredWidth :
                            height / width
                            );
    const usedWidth = (
                       hasPreferredWidth ?
                       preferredWidth :
                       (hasPreferredHeight ? preferredHeight / invAspectRatio : width)
                       );

    const node = document.createElement(exporting ? 'span' : 'a');
    node.classList.add('gloss-image-link');
    if (!exporting) {
        node.target = '_blank';
        node.rel = 'noreferrer noopener';
    }

    const imageContainer = document.createElement('span');
    imageContainer.classList.add('gloss-image-container');
    node.appendChild(imageContainer);

    const aspectRatioSizer = document.createElement('span');
    aspectRatioSizer.classList.add('gloss-image-sizer');
    imageContainer.appendChild(aspectRatioSizer);

    const imageBackground = document.createElement('span');
    imageBackground.classList.add('gloss-image-background');
    imageContainer.appendChild(imageBackground);

    const overlay = document.createElement('span');
    overlay.classList.add('gloss-image-container-overlay');
    imageContainer.appendChild(overlay);

    node.dataset.path = path;
    node.dataset.dictionary = dictionary;
    node.dataset.hasAspectRatio = 'true';
    node.dataset.imageRendering = typeof imageRendering === 'string' ? imageRendering : (pixelated ? 'pixelated' : 'auto');
    node.dataset.appearance = typeof appearance === 'string' ? appearance : 'auto';
    node.dataset.background = typeof background === 'boolean' ? `${background}` : 'true';
    node.dataset.collapsed = typeof collapsed === 'boolean' ? `${collapsed}` : 'false';
    node.dataset.collapsible = typeof collapsible === 'boolean' ? `${collapsible}` : 'true';
    if (typeof verticalAlign === 'string') {
        node.dataset.verticalAlign = verticalAlign;
    }
    if (typeof sizeUnits === 'string') {
        node.dataset.sizeUnits = sizeUnits;
    }

    aspectRatioSizer.style.paddingTop = `${invAspectRatio * 100}%`;

    if (typeof border === 'string') { imageContainer.style.border = border; }
    if (typeof borderRadius === 'string') { imageContainer.style.borderRadius = borderRadius; }
    imageContainer.style.width = `${usedWidth}em`;
    applyDictionaryImageContainerFixes(imageContainer);
    if (typeof title === 'string') {
        imageContainer.title = title;
    }

    if (!exporting) {
        const imageUrl = getDictionaryMediaUrl(dictionary, path);
        if (shouldRenderDefinitionImageToCanvas(path, appearance, usedWidth, invAspectRatio)) {
            const canvas = createDefinitionImageCanvas(imageUrl, nodeData?.alt || title || '', (canvas, sourceImage) => {
                renderDefinitionImageToCanvas(canvas, sourceImage, usedWidth, invAspectRatio, appearance);
            });
            imageContainer.appendChild(canvas);
            observeDictionaryMedia(imageContainer, () => canvas.loadDictionaryMedia?.());
        } else {
            const img = document.createElement('img');
            img.classList.add('gloss-image');
            img.alt = nodeData?.alt || title || '';
            if (!hasDimensions) {
                img.addEventListener('load', () => {
                    const imageWidth = Math.min(img.naturalWidth, window.innerWidth - 20);
                    imageContainer.style.width = `${imageWidth}px`;
                    aspectRatioSizer.style.paddingTop = `${(img.naturalHeight / img.naturalWidth) * 100}%`;
                    applyDictionaryImageContainerFixes(imageContainer);
                }, {once: true});
            } else if (!hasPreferredWidth && !hasPreferredHeight && sizeUnits === 'em') {
                img.addEventListener('load', () => {
                    const aspectRatio = img.naturalHeight / img.naturalWidth;
                    const widthEm = typeof data.width === 'number' ? data.width : data.height / aspectRatio;
                    imageContainer.style.width = `${widthEm}em`;
                    aspectRatioSizer.style.paddingTop = `${aspectRatio * 100}%`;
                    applyDictionaryImageContainerFixes(imageContainer);
                }, {once: true});
            }
            imageContainer.appendChild(img);
            observeDictionaryMedia(imageContainer, () => {
                img.src = imageUrl;
            });
        }
    } else {
        const alt = nodeData?.alt || title || '';
        const filename = (window.useAnkiConnect || window.embedMedia) ? getMediaFilename(dictionary, path) : null;
        const image = document.createElement(filename ? 'img' : 'span');
        image.classList.add('gloss-image');
        if (filename) {
            image.alt = alt;
            image.src = filename;
            if (sizeUnits === 'em') {
                const emSize = 14;
                const scaleFactor = 2 * window.devicePixelRatio;
                image.width = usedWidth * emSize * scaleFactor;
            } else {
                image.width = usedWidth;
            }
            image.height = image.width * invAspectRatio;
            applyImageStyles(node, imageContainer, aspectRatioSizer, imageBackground, image, filename, appearance, sizeUnits === 'em');
        } else {
            image.textContent = alt;
        }
        imageContainer.appendChild(image);
    }
    return node;
}

// ai slop

function createDefinitionImageCanvas(imageUrl, alt, onLoad) {
    const canvas = document.createElement('canvas');
    canvas.classList.add('gloss-image');
    canvas.setAttribute('role', 'img');
    canvas.setAttribute('aria-label', alt);

    const sourceImage = new Image();
    sourceImage.addEventListener('load', () => {
        onLoad(canvas, sourceImage);
    }, {once: true});
    canvas.loadDictionaryMedia = () => {
        sourceImage.src = imageUrl;
    };

    return canvas;
}

// https://github.com/yomidevs/yomitan/blob/c0abb9e98a15aeb6b6f8f6e2d91fe5e54240b54a/ext/js/data/anki-note-data-creator.js#L177-L221

function mineEntry(expression, reading, frequencies, pitches, rules, matched, entryIndex, popupSelectionText) {
    return webkit.messageHandlers.mineEntry.postMessage(
        miningPayload(expression, reading, frequencies, pitches, rules, matched, entryIndex, popupSelectionText)
    );
}

// Lesson previews and direct adds must format exactly the same dictionary fields.
function miningPayload(expression, reading, frequencies, pitches, rules, matched, entryIndex, popupSelectionText) {
    const idx = entryIndex || 0;
    const furiganaPlain = constructFuriganaPlain(expression, reading);
    currentDictionaryMedia = new Map();
    const glossary = constructGlossaryHtml(idx);
    const freqHarmonicRank = getFrequencyHarmonicRank(frequencies);
    const frequenciesHtml = constructFrequencyHtml(frequencies);
    const singleGlossaries = constructSingleGlossaryHtml(idx);
    const dictionaryMedia = currentDictionaryMedia;
    currentDictionaryMedia = null;
    const glossaryFirst = Object.values(singleGlossaries)[0] || '';
    const pitchPositions = constructPitchPositionHtml(pitches);
    const pitchCategories = constructPitchCategories(pitches, reading, rules);

    // Send the note at once, while this card still owns its sentence. Android looks up a
    // recording that is not known here yet, so closing the card cannot lose the note.
    const audio = audioUrls.get(idx);
    return {
        expression,
        reading,
        matched,
        furiganaPlain,
        frequenciesHtml,
        freqHarmonicRank,
        glossary,
        glossaryFirst,
        singleGlossaries: JSON.stringify(singleGlossaries),
        pitchPositions,
        pitchCategories,
        popupSelectionText,
        audio: typeof audio === 'string' ? audio : '',
        selectedDictionary: selectedDictionaries[idx]?.name || '',
        dictionaryMedia: JSON.stringify([...dictionaryMedia.values()])
    };
}

// Presentation elements in Yomitan's dictionary-term-bank-v3 schema. Images use
// the dictionary media loader below. Unrecognized wrappers preserve their plain content.
const glossaryTags = new Set([
    'a', 'br', 'details', 'div', 'li', 'ol', 'rp', 'rt', 'ruby', 'span', 'summary',
    'table', 'tbody', 'td', 'tfoot', 'th', 'thead', 'tr', 'ul'
]);

function glossaryTagName(node) {
    const tagName = glossaryTags.has(node.tag) ? node.tag : 'span';
    return tagName;
}

function configureGlossaryLink(element, tagName, node, exporting) {
    const href = tagName === 'a' && typeof node.href === 'string' ? node.href : '';
    const isExternal = /^https?:\/\//i.test(href);
    const query = href.startsWith('?') ? new URLSearchParams(href.slice(1)).get('query') : null;
    if (isExternal || query) {
        element.setAttribute('href', href);
        element.onclick = async (e) => {
            e.preventDefault();
            e.stopPropagation();
            if (isExternal) {
                openExternalLink(href);
            } else {
                const generation = renderGeneration;
                const request = ++redirectRequest;
                if (!await retainResultsForRedirect(generation, request) ||
                    request !== redirectRequest || generation !== renderGeneration) return;
                const count = await webkit.messageHandlers.lookupRedirect.postMessage(query);
                if (count > 0 && request === redirectRequest && generation === renderGeneration) {
                    await redirect(count, request);
                }
            }
        };
    }
}

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L350

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L406

// this might be unreliable

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/language/ja/japanese.js#L366

// https://github.com/yomidevs/yomitan/blob/c24d4c9b39ceec1b5fd133df774c41972e9ebbdc/ext/js/display/pronunciation-generator.js#L38

function createTags(entry) {
    const { deinflectionTrace, frequencies, pitches, reading, expression } = entry;
    const hasDeinflection = deinflectionTrace?.length;
    const hasFrequencies = frequencies?.length;
    const hasPitches = pitches?.length;

    if (!hasDeinflection && !hasFrequencies && !hasPitches && !window.showExpressionTags) {
        return null;
    }

    const container = el('div', { className: 'entry-tags' });

    if (window.showExpressionTags) {
        const exprRow = el('div', { className: 'tag-row expr-tag-row' });
        exprRow.appendChild(el('span', { className: 'expr-tag', textContent: expression }));
        if (reading && reading !== expression) {
            exprRow.appendChild(el('span', { className: 'expr-tag', textContent: reading }));
        }
        container.appendChild(exprRow);
    }

    if (hasDeinflection) {
        const deinflectionDiv = el('div', { className: 'tag-row' });
        deinflectionTrace.forEach(tag => deinflectionDiv.appendChild(createDeinflectionTag(tag)));
        container.appendChild(deinflectionDiv);
    }

    if (hasFrequencies) {
        if (window.harmonicFrequency) {
            const normalRow = el('div', { className: 'tag-row', style: 'display:none' });
            frequencies.forEach(freq => normalRow.appendChild(createFrequencyGroup(freq)));

            const harmonicRow = el('div', { className: 'tag-row' });
            harmonicRow.appendChild(createHarmonicFrequencyTag(frequencies));

            const toggle = () => {
                const swap = harmonicRow.style.display !== 'none';
                harmonicRow.style.display = swap ? 'none' : '';
                normalRow.style.display = swap ? '' : 'none';
                scheduleButtonFrameSyncAtVisualState();
            };

            normalRow.addEventListener('click', toggle);
            harmonicRow.addEventListener('click', toggle);
            container.appendChild(harmonicRow);
            container.appendChild(normalRow);
        } else {
            const freqContainer = el('div', { className: 'tag-row' });
            frequencies.forEach(freq => freqContainer.appendChild(createFrequencyGroup(freq)));
            container.appendChild(freqContainer);
        }
    }

    if (hasPitches) {
        const pitchContainer = el('div', { className: 'pitch-list' });
        if (window.deduplicatePitchAccents) {
            const seen = new Set();
            pitches.forEach(pitch => {
                const unique = pitch.pitchPositions.filter(pos => !seen.has(pos));
                if (unique.length > 0) {
                    unique.forEach(pos => seen.add(pos));
                    pitchContainer.appendChild(createPitchGroup({ dictionary: pitch.dictionary, pitchPositions: unique }, reading));
                }
            });
        } else {
            pitches.forEach(pitch => pitchContainer.appendChild(createPitchGroup(pitch, reading)));
        }
        container.appendChild(pitchContainer);
    }

    return container;
}

function clearEntryAudio() {
    audioRequests?.abort();
    audioRequests = null;
    audioUrls = new Map();
}

function entryAudioUrl(index, expression, reading) {
    const urls = audioUrls;
    if (!urls.has(index)) {
        audioRequests ??= new AbortController();
        const request = fetchAudioUrl(expression, reading || expression, audioRequests.signal).then(url => {
            if (url) urls.set(index, url);
            else urls.delete(index); // Allow an explicit retry after an unavailable source.
            return url;
        });
        urls.set(index, request);
    }
    return urls.get(index);
}

async function fetchAudioUrl(expression, reading, signal) {
    const templates = window.audioSources;
    if (!templates?.length) return null;

    for (const template of templates) {
        if (signal.aborted) return null;
        const url = template
        .replace('{term}', encodeURIComponent(expression))
        .replace('{reading}', encodeURIComponent(reading));
        try {
            const audioRequestUrl = window.audioRequestEndpoint
                ? `${window.audioRequestEndpoint}?url=${encodeURIComponent(url)}`
                : `audio://?url=${encodeURIComponent(url)}`;
            const response = await fetch(audioRequestUrl, { signal });
            const data = await response.json();
            if (data.type === 'audioSourceList' && data.audioSources?.[0]?.url) {
                return data.audioSources[0].url;
            }
        } catch {}
    }
    return null;
}

let buttonFrameSyncScheduled = false;
let visualStateButtonFrameSyncScheduled = false;

function getButtonRectScale() {
    const zoom = Number.parseFloat(getComputedStyle(document.documentElement).zoom);
    if (zoom === 1) {
        return 1;
    }

    const probe = el('div', { style: 'position:absolute;width:100px;visibility:hidden;' });
    document.body.appendChild(probe);
    const width = probe.getBoundingClientRect().width;
    probe.remove();
    return 100 * zoom / width;
}

function collectButtonFrames() {
    if (!window.nativePopupButtons) { return []; }
    const scale = getButtonRectScale();
    return [...document.querySelectorAll('.button-slot')].map(slot => {
        const rect = slot.getBoundingClientRect();
        return {
            kind: slot.dataset.kind,
            entryIndex: Number(slot.dataset.entryIndex),
            x: (rect.left + window.scrollX) * scale,
            y: (rect.top + window.scrollY) * scale,
            width: rect.width * scale,
            height: rect.height * scale,
            state: slot.dataset.state || 'default',
            enabled: slot.dataset.enabled !== 'false'
        };
    });
}

function postButtonFrames(frames, visualState = false) {
    const handler = visualState
        ? window.webkit?.messageHandlers?.visualStateButtonFrames
        : window.webkit?.messageHandlers?.buttonFrames;
    if (!handler) { return; }
    handler.postMessage(frames);
}

function syncButtonFrames() {
    if (window.nativePopupButtons) postButtonFrames(collectButtonFrames());
}

function syncButtonFramesAtVisualState() {
    if (window.nativePopupButtons) postButtonFrames(collectButtonFrames(), true);
}

function scheduleButtonFrameSync() {
    if (!window.nativePopupButtons || buttonFrameSyncScheduled) { return; }
    buttonFrameSyncScheduled = true;
    requestAnimationFrame(() => {
        buttonFrameSyncScheduled = false;
        syncButtonFrames();
    });
}

function scheduleButtonFrameSyncAtVisualState() {
    if (!window.nativePopupButtons || visualStateButtonFrameSyncScheduled) { return; }
    visualStateButtonFrameSyncScheduled = true;
    requestAnimationFrame(() => {
        visualStateButtonFrameSyncScheduled = false;
        syncButtonFramesAtVisualState();
    });
}

window.addEventListener('resize', scheduleButtonFrameSync);
document.addEventListener('toggle', scheduleButtonFrameSyncAtVisualState, true);

// Use the Material Rounded paths directly so the actions paint with the word, including offline.
const buttonIconPaths = {
    volume_up: 'M3,9v6c0,0.55 0.45,1 1,1h3l3.29,3.29c0.63,0.63 1.71,0.18 1.71,-0.71V5.41c0,-0.89 -1.08,-1.34 -1.71,-0.71L7,8H4c-0.55,0 -1,0.45 -1,1zM16.5,12c0,-1.77 -1,-3.29 -2.5,-4.03v8.05c1.5,-0.73 2.5,-2.25 2.5,-4.02zM14,3.23v2.06c2.89,0.86 5,3.54 5,6.71s-2.11,5.85 -5,6.71v2.06c4.01,-0.91 7,-4.49 7,-8.77s-2.99,-7.86 -7,-8.77z',
    volume_off: 'M16.5,12c0,-1.77 -1,-3.29 -2.5,-4.03v2.21l2.45,2.45c0.03,-0.2 0.05,-0.41 0.05,-0.63zM19,12c0,0.94 -0.2,1.82 -0.54,2.64l1.51,1.51C20.62,14.91 21,13.5 21,12c0,-4.28 -2.99,-7.86 -7,-8.77v2.06c2.89,0.86 5,3.54 5,6.71zM4.27,3L3,4.27 7.73,9H4c-0.55,0 -1,0.45 -1,1v4c0,0.55 0.45,1 1,1h3l3.29,3.29c0.63,0.63 1.71,0.18 1.71,-0.71v-4.73l4.25,4.25c-0.67,0.52 -1.42,0.93 -2.25,1.18v2.06c1.38,-0.31 2.63,-0.95 3.69,-1.81L19.73,21 21,19.73 4.27,3zM12,5.41c0,-0.89 -1.08,-1.34 -1.71,-0.71l-0.41,0.41L12,7.23V5.41z',
    add_box: 'M19,3H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2V5c0,-1.1 -0.9,-2 -2,-2zM16,13h-3v3c0,0.55 -0.45,1 -1,1s-1,-0.45 -1,-1v-3H8c-0.55,0 -1,-0.45 -1,-1s0.45,-1 1,-1h3V8c0,-0.55 0.45,-1 1,-1s1,0.45 1,1v3h3c0.55,0 1,0.45 1,1s-0.45,1 -1,1z',
    check_box: 'M19,3H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2V5c0,-1.1 -0.9,-2 -2,-2zM10.71,16.29c-0.39,0.39 -1.03,0.39 -1.42,0l-3.58,-3.58c-0.39,-0.39 -0.39,-1.03 0,-1.42s1.03,-0.39 1.42,0L10,14.17l6.88,-6.88c0.39,-0.39 1.03,-0.39 1.42,0s0.39,1.03 0,1.42l-7.59,7.58z',
};

function createButtonSlot(kind, entryIndex, enabled = true) {
    const slot = el(window.nativePopupButtons ? 'span' : 'button', {
        className: 'button-slot',
        'data-kind': kind,
        'data-entry-index': entryIndex,
        'data-enabled': String(enabled)
    });
    if (window.nativePopupButtons) {
        return slot;
    }
    slot.type = 'button';
    const labels = window.hoshiPopupLabels;
    slot.setAttribute('aria-label', kind === 'audio' ? labels?.playAudio ?? 'Play audio' : labels?.addToAnki ?? 'Add to Anki');
    slot.addEventListener('click', (event) => {
        event.preventDefault();
        event.stopPropagation();
        if (slot.dataset.enabled === 'false') { return; }
        if (kind === 'audio') {
            playEntryAudio(entryIndex);
        } else if (kind === 'mine') {
            mineEntryAtIndex(entryIndex);
        }
    });
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 24 24');
    svg.setAttribute('class', 'button-slot-icon');
    svg.setAttribute('aria-hidden', 'true');
    svg.appendChild(document.createElementNS(svg.namespaceURI, 'path'));
    slot.appendChild(svg);
    applyButtonSlotVisualState(slot);
    return slot;
}

function getButtonSlot(kind, entryIndex) {
    return document.querySelector(`.button-slot[data-kind="${kind}"][data-entry-index="${entryIndex}"]`);
}

function updateButtonSlot(slot, changes) {
    if (!slot || !slot.isConnected) { return; }
    if ('state' in changes) { slot.dataset.state = changes.state; }
    if ('enabled' in changes) { slot.dataset.enabled = String(changes.enabled); }
    applyButtonSlotVisualState(slot);
    scheduleButtonFrameSync();
}

function applyButtonSlotVisualState(slot) {
    if (window.nativePopupButtons || !slot) { return; }
    const kind = slot.dataset.kind;
    const state = slot.dataset.state || 'default';
    const enabled = slot.dataset.enabled !== 'false';
    const iconName = kind === 'audio'
        ? (state === 'error' ? 'volume_off' : 'volume_up')
        : (state === 'duplicate' ? 'check_box' : 'add_box');
    slot.disabled = !enabled;
    slot.querySelector('path').setAttribute('d', buttonIconPaths[iconName]);
}

async function playEntryAudio(entryIndex, automatic = false) {
    const entry = window.lookupEntries?.[entryIndex];
    if (!entry) { return; }
    const audioSlot = getButtonSlot('audio', entryIndex);

    const generation = renderGeneration;
    const audio = await entryAudioUrl(entryIndex, entry.expression, entry.reading);
    if (generation !== renderGeneration) return;
    // The shared playback bridge posts synchronously. Only mark this one request.
    window.hoshiAudioAutomatic = automatic;
    const played = audio && playWordAudio(audio);
    window.hoshiAudioAutomatic = false;
    if (!played) {
        updateButtonSlot(audioSlot, { state: 'error' });
        setTimeout(() => updateButtonSlot(audioSlot, { state: 'default' }), 1500);
    }
}

async function mineEntryAtIndex(entryIndex) {
    const entry = window.lookupEntries?.[entryIndex];
    if (!entry) { return; }
    const { expression, reading, frequencies, pitches, rules, matched } = entry;
    const mineSlot = getButtonSlot('mine', entryIndex);
    if (!mineSlot || mineSlot.dataset.enabled === 'false') return;
    // A late duplicate check must not re-enable a pending or completed Add.
    mineSlot.pendingCheck = null;

    const generation = renderGeneration;
    const selection = getPopupSelectionText();
    updateButtonSlot(mineSlot, { enabled: false });

    const added = await mineEntry(expression, reading, frequencies, pitches, rules, matched, entryIndex, selection);
    if (generation !== renderGeneration) return;
    if (added && window.useBookSync) {
        // A queued note is already safe on this device. A fresh lookup can add another
        // copy when allowed, but never accept an accidental second tap on this entry.
        updateButtonSlot(mineSlot, {state: 'duplicate', enabled: false});
    } else if (added) {
        await refreshMineButton(mineSlot, expression, generation);
    } else {
        setTimeout(() => refreshMineButton(mineSlot, expression, generation), 1000);
    }
}

async function refreshMineButton(slot, expression, generation) {
    if (generation !== renderGeneration) return;
    const check = {};
    slot.pendingCheck = check;
    const duplicate = await webkit.messageHandlers.duplicateCheck.postMessage(expression);
    if (generation !== renderGeneration || slot.pendingCheck !== check) return;
    updateButtonSlot(slot, {
        state: duplicate ? 'duplicate' : 'default',
        enabled: !(duplicate && !window.allowDupes)
    });
}

function createHeadwordHeader(entry) {
    const { expression, reading } = entry;
    const header = el('div', { className: 'entry-header' });

    const expressionSpan = el('span', { className: 'expression' });
    let needsScroll = false;
    if (reading && reading !== expression) {
        needsScroll = buildFuriganaEl(expressionSpan, expression, reading);
    } else {
        expressionSpan.textContent = expression;
    }
    if (needsScroll) {
        const expressionScroll = el('div', { className: 'expression-scroll' });
        expressionScroll.appendChild(expressionSpan);
        header.appendChild(expressionScroll);
    } else {
        header.appendChild(expressionSpan);
    }

    return header;
}

function createEntryHeader(entry, idx) {
    const header = createHeadwordHeader(entry);
    const buttonsContainer = el('div', { className: 'header-buttons' });

    if (window.audioSources?.length) {
        buttonsContainer.appendChild(createButtonSlot('audio', idx));
    }

    // Book Sync performs its authoritative duplicate check when delivering the saved note.
    const mineSlot = createButtonSlot('mine', idx, !!window.useBookSync);
    buttonsContainer.appendChild(mineSlot);
    refreshMineButton(mineSlot, entry.expression, renderGeneration);

    header.appendChild(buttonsContainer);
    scheduleButtonFrameSync();

    return header;
}

function createGlossarySection(dictName, contents, isFirst, entryIdx) {
    const details = el('details', { className: 'glossary-group' });
    const collapsed = window.collapseMode === 'Collapse All'
        || (window.collapseMode === 'Custom' && window.collapsedDictionaries.includes(dictName));
    details.open = !collapsed || (window.expandFirstDictionary && isFirst);

    const summary = el('summary', { className: 'dict-label' });
    summary.appendChild(el('span', { className: 'dict-name', textContent: dictName }));
    let timer = null, longPressed = false;
    const toggleSelection = () => {
        if (!summary.isConnected) return;
        longPressed = true;
        const selected = selectedDictionaries[entryIdx];
        selected?.label.classList.remove('selected');
        if (selected?.name === dictName) {
            delete selectedDictionaries[entryIdx];
        } else {
            selectedDictionaries[entryIdx] = { name: dictName, label: summary };
            summary.classList.add('selected');
        }
    };
    summary.addEventListener('pointerdown', () => {
        longPressed = false;
        timer = setTimeout(toggleSelection, 400);
    });
    const cancel = () => { clearTimeout(timer); };
    summary.addEventListener('pointerup', cancel);
    summary.addEventListener('pointercancel', cancel);
    summary.addEventListener('click', (e) => {
        e.preventDefault();
        if (longPressed) {
            return;
        }
        details.open = !details.open;
        syncButtonFramesAtVisualState();
        scheduleButtonFrameSyncAtVisualState();
    });
    details.appendChild(summary);

    const dictWrapper = document.createElement('div');
    dictWrapper.setAttribute('data-dictionary', dictName);

    const dictStyle = window.dictionaryStyles?.[dictName] ?? '';
    dictWrapper.appendChild(el('style', {
        textContent: `
            [data-dictionary="${dictName}"] {
                ${dictStyle}
                color: var(--text-color) !important;
            }
        `.trim()
    }));
    window.hoshiPopupPrewarmFonts?.();

    const termTags = [...new Set(parseTags(contents[0]?.termTags))];
    const renderContent = (parent, content) => {
        try {
            renderStructuredContent(parent, JSON.parse(content), null, dictName);
        } catch {
            renderStructuredContent(parent, content, null, dictName);
        }
    };

    const termTagsRow = createGlossaryTags(termTags);
    if (termTagsRow) {
        dictWrapper.appendChild(termTagsRow);
    }

    if (contents.length > 1) {
        const ol = el('ol');
        let prevTags = null;
        contents.forEach((item) => {
            const li = el('li');
            const parsedTags = parseTags(item.definitionTags).filter(tag => !NUMERIC_TAG.test(tag));
            const posTags = [...new Set(parsedTags.filter(isPartOfSpeech))].sort();
            const currentTags = JSON.stringify(posTags);
            const filteredTags = parsedTags.filter(tag => !isPartOfSpeech(tag) || !(prevTags !== null && prevTags === currentTags));
            const tags = createGlossaryTags(filteredTags);
            if (tags) {
                li.appendChild(tags);
            }
            const content = el('div', { className: 'glossary-content' });
            renderContent(content, item.content);
            li.appendChild(content);
            ol.appendChild(li);
            prevTags = currentTags;
        });
        dictWrapper.appendChild(ol);
    } else {
        contents.forEach((item) => {
            const wrapper = el('div');
            const tags = createGlossaryTags(parseTags(item.definitionTags).filter(tag => !NUMERIC_TAG.test(tag)));
            if (tags) {
                wrapper.appendChild(tags);
            }
            const content = el('div', { className: 'glossary-content' });
            renderContent(content, item.content);
            wrapper.appendChild(content);
            dictWrapper.appendChild(wrapper);
        });
    }

    dictWrapper.querySelectorAll('.glossary-content ruby').forEach(ruby => {
        for (const node of [...ruby.childNodes]) {
            if (node.nodeType === Node.TEXT_NODE && node.textContent.trim()) {
                const span = document.createElement('span');
                span.textContent = node.textContent;
                node.replaceWith(span);
            }
        }
    });
    details.appendChild(dictWrapper);
    return details;
}

const backStack = [];
const forwardStack = [];
let nextEntryIndex = 0;
let cancelTailWait = null;
let finishCurrentEntry = null;

// Only entering history needs the entire result set. The native bridge will point at
// the new word once the redirect runs, so retain the old raw entries before switching.
async function retainResultsForRedirect(generation, request) {
    window.lookupEntries ??= [];
    for (let i = 0; i < window.entryCount; i++) {
        if (i in window.lookupEntries) continue;
        const entry = await webkit.messageHandlers.getEntry.postMessage(i);
        if (generation !== renderGeneration || request !== redirectRequest) return false;
        window.lookupEntries[i] = entry;
    }
    return true;
}

function cancelPendingEntries() {
    cancelTailWait?.();
    finishCurrentEntry = null;
}

// Fill the current viewport in the same paint. Only an offscreen tail needs an
// observer; its marker stays reachable by scrolling even when content fits exactly.
function waitForViewport(container) {
    const nearViewport = 64;
    const previous = container.lastElementChild;
    if (!previous || previous.getBoundingClientRect().bottom <= window.innerHeight + nearViewport ||
        typeof IntersectionObserver !== 'function') return;
    return new Promise(resolve => {
        const marker = document.createElement('div');
        marker.style.height = '1px';
        marker.setAttribute('aria-hidden', 'true');
        container.appendChild(marker);
        const finish = () => {
            observer.disconnect();
            marker.remove();
            if (cancelTailWait === finish) cancelTailWait = null;
            resolve();
        };
        const observer = new IntersectionObserver(entries => {
            if (entries.some(entry => entry.isIntersecting)) finish();
        }, { rootMargin: `0px 0px ${nearViewport}px 0px` });
        cancelTailWait = finish;
        observer.observe(marker);
    });
}

window.resetPopupResults = function() {
    renderGeneration++;
    cancelPendingEntries();
    backStack.length = 0;
    forwardStack.length = 0;
    window.lookupEntries = undefined;
    window.entryCount = 0;
    clearEntryAudio();
    selectedDictionaries = {};
    resetDictionaryMediaObserver();
    document.getElementById('entries-container')?.replaceChildren();
    document.scrollingElement.scrollTop = 0;
};

async function redirect(count, request = ++redirectRequest) {
    // Keep the current card painted until the linked headword and glossary can replace it together.
    const generation = renderGeneration;
    const first = await webkit.messageHandlers.getEntry.postMessage(0);
    if (!first || generation !== renderGeneration || request !== redirectRequest) return;
    resetDictionaryMediaObserver();
    backStack.push(snapshot());
    forwardStack.length = 0;
    window.lookupEntries = [first];
    window.entryCount = count;
    clearEntryAudio();
    selectedDictionaries = {};
    document.getElementById('entries-container').innerHTML = '';
    document.scrollingElement.scrollTop = 0;
    window.renderPopup();
    syncButtonFrames();
}

window.replacePopupResults = function(count, initialEntries) {
    closeOverlay();
    cancelPendingEntries();
    renderGeneration++;
    backStack.length = 0;
    forwardStack.length = 0;
    window.lookupEntries = Array.isArray(initialEntries) && initialEntries.length ? initialEntries : undefined;
    window.entryCount = count;
    clearEntryAudio();
    selectedDictionaries = {};
    resetDictionaryMediaObserver();
    const container = document.getElementById('entries-container');
    if (container) {
        container.innerHTML = '';
    }
    syncButtonFrames();
    document.scrollingElement.scrollTop = 0;
    window.renderPopup();
};

function snapshot() {
    finishCurrentEntry?.();
    cancelPendingEntries();
    const container = document.getElementById('entries-container');
    return {
        nodes: [...container.childNodes],
        nextEntryIndex,
        selectedDictionaries,
        scrollTop: document.scrollingElement.scrollTop,
        lookupEntries: window.lookupEntries,
        entryCount: window.entryCount,
    };
}

function restore(snapshot) {
    const container = document.getElementById('entries-container');
    resetDictionaryMediaObserver();
    container.replaceChildren(...snapshot.nodes);
    observePendingDictionaryMedia(container);
    window.lookupEntries = snapshot.lookupEntries;
    window.entryCount = snapshot.entryCount;
    clearEntryAudio();
    selectedDictionaries = snapshot.selectedDictionaries;
    document.scrollingElement.scrollTop = snapshot.scrollTop;
    scheduleButtonFrameSync();
    window.renderPopup(snapshot.nextEntryIndex);
    // A pending duplicate check or mining reply may have completed while this page was away.
    for (const slot of container.querySelectorAll('[data-kind="mine"][data-enabled="false"]')) {
        const entry = window.lookupEntries?.[Number(slot.dataset.entryIndex)];
        if (entry) refreshMineButton(slot, entry.expression, renderGeneration);
    }
}

function navigate(origin, destination) {
    if (!origin.length) {
        return;
    }
    renderGeneration++;
    destination.push(snapshot());
    restore(origin.pop());
}

window.navigateBack = () => navigate(backStack, forwardStack);
window.navigateForward = () => navigate(forwardStack, backStack);

function applyHoshiPopupThemeOverrides(root = document) {
    const colorScheme = document.documentElement.dataset.hoshiColorScheme;
    const buttonColor = colorScheme === 'dark' ? 'rgba(235, 235, 245, 0.92)' : 'rgba(60, 60, 67, 0.86)';
    const tableHeaderBackgroundColor = colorScheme === 'dark' ? '#333333' : '#eeeeee';
    const tableHeaderTextColor = colorScheme === 'dark' ? '#ffffff' : '#000000';
    root.querySelectorAll('button.button-slot').forEach(button => {
        button.style.setProperty('color', buttonColor, 'important');
    });
    root.querySelectorAll('table[data-sc-content="formsTable"] th, table[data-sc-content="formsTable"] .gloss-sc-th').forEach(header => {
        header.style.setProperty('background-color', tableHeaderBackgroundColor, 'important');
        header.style.setProperty('color', tableHeaderTextColor, 'important');
        header.querySelectorAll('*').forEach(child => {
            child.style.setProperty('color', 'inherit', 'important');
        });
    });
}

function hasPendingFontFaces() {
    const fonts = document.fonts;
    if (!fonts?.size) return false;
    for (const face of fonts) {
        if (face.status === 'unloaded' || face.status === 'loading') return true;
    }
    return false;
}

// Ruby, labels and structured definitions can each use their own family or Unicode subset.
// Only wait for text that takes up space in the first card viewport.
function loadVisibleEntryFonts(entry) {
    const runs = new Map();
    const text = document.createTreeWalker(entry, NodeFilter.SHOW_TEXT);
    const range = document.createRange();
    for (let node; (node = text.nextNode());) {
        const parent = node.parentElement;
        if (!node.data.trim() || parent.closest('style, script, svg, [hidden], details:not([open]) > :not(summary)')) continue;
        range.selectNodeContents(node);
        const rect = range.getBoundingClientRect();
        if (!rect.width || !rect.height || rect.bottom <= 0 || rect.top >= window.innerHeight ||
            rect.right <= 0 || rect.left >= window.innerWidth) continue;
        const style = getComputedStyle(parent);
        const font = [style.fontStyle, style.fontWeight, style.fontSize, style.fontFamily].join(' ');
        runs.set(font, (runs.get(font) || '') + node.data);
    }
    const pending = [];
    for (const [font, glyphs] of runs) {
        if (!document.fonts.check(font, glyphs)) pending.push(document.fonts.load(font, glyphs));
    }
    return pending.length ? Promise.allSettled(pending) : null;
}

function reportFirstEntryReady(entry, generation) {
    const notify = () => {
        if (generation === renderGeneration) {
            webkit.messageHandlers.contentReady?.postMessage(collectButtonFrames());
        }
    };
    const pending = hasPendingFontFaces() && loadVisibleEntryFonts(entry);
    if (pending) pending.then(notify);
    else notify();
}

window.renderPopup = function(startIndex = 0) {
    nextEntryIndex = startIndex;
    const container = document.getElementById('entries-container');
    const generation = ++renderGeneration;
    if (!window.entryCount) {
        webkit.messageHandlers.contentReady?.postMessage([]);
        return;
    }

    (async () => {
        let firstRendered = container.querySelector('.entry') !== null;
        for (let idx = startIndex; idx < window.entryCount; idx++) {
            if (firstRendered) {
                await waitForViewport(container);
                if (generation !== renderGeneration) return;
            }
            const entry = window.lookupEntries && idx in window.lookupEntries
                ? window.lookupEntries[idx] : await webkit.messageHandlers.getEntry.postMessage(idx);
            if (generation !== renderGeneration) return;
            nextEntryIndex = idx + 1;
            if (!entry) continue;

            window.lookupEntries ??= [];
            window.lookupEntries[idx] = entry;

            if (firstRendered) {
                container.appendChild(document.createElement('hr'));
            }

            const entryDiv = el('div', { className: 'entry' });
            entryDiv.appendChild(createEntryHeader(entry, idx));

            if (window.audioEnableAutoplay && window.audioSources?.length && idx === 0) {
                playEntryAudio(idx, true);
            }

            const tags = createTags(entry);
            if (tags) {
                entryDiv.appendChild(tags);
            }

            const grouped = Object.create(null);
            entry.glossaries.forEach(g => {
                (grouped[g.dictionary] ??= []).push({
                    content: g.content,
                    definitionTags: g.definitionTags,
                    termTags: g.termTags
                });
            });

            // Commit the headword, ruby and first definition together. Keep the remaining
            // dictionaries incremental so a long entry cannot hold up the first card.
            const dictNames = Object.keys(grouped);
            if (dictNames.length) {
                entryDiv.appendChild(createGlossarySection(dictNames[0], grouped[dictNames[0]], true, idx));
            }
            container.appendChild(entryDiv);
            applyHoshiPopupThemeOverrides(entryDiv);
            if (!firstRendered) {
                firstRendered = true;
                reportFirstEntryReady(entryDiv, generation);
            }
            if (dictNames.length > 1) {
                let nextDictionary = 1;
                const appendDictionary = () => {
                    const name = dictNames[nextDictionary++];
                    const section = createGlossarySection(name, grouped[name], false, idx);
                    entryDiv.appendChild(section);
                    applyHoshiPopupThemeOverrides(section);
                };
                // A history snapshot retains this entry as a complete DOM node.
                finishCurrentEntry = () => {
                    while (nextDictionary < dictNames.length) appendDictionary();
                };
                while (nextDictionary < dictNames.length) {
                    await waitForViewport(entryDiv);
                    if (generation !== renderGeneration) return;
                    appendDictionary();
                }
                finishCurrentEntry = null;
            }
        }
    })();

    if (window.compactGlossaries && !document.getElementById('popup-compact-glossaries')) {
        const glossaryStyle = document.createElement('style');
        glossaryStyle.id = 'popup-compact-glossaries';
        glossaryStyle.textContent = `
            ul[data-sc-content="glossary"],
            ol[data-sc-content="glossary"],
            .glossary-list {
                list-style: none;
                padding-left: 0;
                margin: 0;
            }
            ul[data-sc-content="glossary"] > li,
            ol[data-sc-content="glossary"] > li,
            .glossary-list > li {
                display: inline;
            }
            ul[data-sc-content="glossary"] > li:not(:last-child)::after,
            ol[data-sc-content="glossary"] > li:not(:last-child)::after,
            .glossary-list > li:not(:last-child)::after {
                content: " | ";
                opacity: 0.6;
            }
        `;
        document.body.appendChild(glossaryStyle);
    }

    if (window.compactPitchAccents && !document.getElementById('popup-compact-pitch-accents')) {
        const pitchStyle = document.createElement('style');
        pitchStyle.id = 'popup-compact-pitch-accents';
        pitchStyle.textContent = `
            .pitch-entries, .pitch-entries > li { display: inline; }
            .pitch-entries > li { white-space: nowrap; }
            .pitch-entries > li:not(:last-child)::after { content: " | "; opacity: 0.6; white-space: normal; }
            .pitch-dict-label { margin-right: 4px; }
        `;
        document.body.appendChild(pitchStyle);
    }

    if (window.customCSS && !document.getElementById('popup-custom-css')) {
        const customStyle = document.createElement('style');
        customStyle.id = 'popup-custom-css';
        customStyle.textContent = window.customCSS;
        document.head.appendChild(customStyle);
        window.hoshiPopupPrewarmFonts?.();
    }

    if (container.clickAttached) {
        return;
    }
    container.clickAttached = true;
    container.addEventListener('click', (e) => {
        const target = e.target?.nodeType === Node.TEXT_NODE ? e.target.parentElement : e.target;
        if (target?.closest('summary')) {
            return;
        }
        if (!target?.closest('.glossary-content') && !target?.closest('.expr-tag')) {
            webkit.messageHandlers.tapOutside.postMessage(null);
            return;
        }
        const scale = getButtonRectScale();
        const rectX = (e.clientX + window.scrollX) / scale - window.scrollX;
        const rectY = (e.clientY + window.scrollY) / scale - window.scrollY;
        const selected = window.hoshiSelection?.selectText(e.clientX, e.clientY, window.scanLength, rectX, rectY);
        if (!selected) {
            webkit.messageHandlers.tapOutside.postMessage(null);
            return;
        }
    });
};

document.addEventListener('scroll', () => {
    webkit.messageHandlers.popupScrolled.postMessage(null);
}, { passive: true });
