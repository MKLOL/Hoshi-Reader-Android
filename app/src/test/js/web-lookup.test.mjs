import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const script = fs.readFileSync(new URL('../../main/assets/hoshi-web/lookup.js', import.meta.url), 'utf8')
    .replace(/^\/\/.*\n/gm, '');

const SKIP = 1, ACCEPT = 2, REJECT = 3;

/** A page as nested arrays: ['p', {whiteSpace}, ...children]. Every character is a 10 by 10 box in a row. */
function page(tree) {
    const texts = [];
    function build(source, parentElement) {
        if (typeof source === 'string') {
            const text = { nodeType: 3, data: source, length: source.length, parentElement, line: texts.length };
            texts.push(text);
            return text;
        }
        const [tag, style, ...children] = source;
        const element = { nodeType: 1, tag, style, parentElement, isContentEditable: false };
        element.matches = selector => selector.split(',').some(part => part.replace(/\[.*$/, '') === tag);
        element.closest = selector => {
            for (let e = element; e; e = e.parentElement) if (e.matches(selector)) return e;
            return null;
        };
        element.children = children.map(child => build(child, element));
        return element;
    }
    const body = build(['body', {}, tree], null);
    const at = (x, y) => ({ node: texts[Math.floor(y / 10)], offset: Math.floor(x / 10) });
    const document = {
        body,
        elementFromPoint: (x, y) => at(x, y).node.parentElement,
        caretPositionFromPoint: (x, y) => ({ offsetNode: at(x, y).node, offset: at(x, y).offset }),
        createRange: () => ({
            setStart(node, offset) { this.node = node; this.start = offset; },
            setEnd(node, offset) { this.end = offset; },
            getBoundingClientRect() {
                const left = this.start * 10, top = this.node.line * 10, width = (this.end - this.start) * 10;
                return { left, top, right: left + width, bottom: top + 10, width, height: 10 };
            },
        }),
        createTreeWalker(root, _, { acceptNode }) {
            const order = [];
            (function walk(element) {
                for (const child of element.children) {
                    const verdict = acceptNode(child);
                    if (verdict === REJECT) continue;
                    if (verdict === ACCEPT) order.push(child);
                    if (child.children) walk(child);
                }
            })(root);
            return {
                currentNode: null,
                step(by) {
                    const next = order[order.indexOf(this.currentNode) + by] || null;
                    if (next) this.currentNode = next;
                    return next;
                },
                nextNode() { return this.step(1); },
                previousNode() { return this.step(-1); },
            };
        },
    };
    const lookup = vm.runInNewContext('(' + script + ')', {
        document, window: { innerWidth: 1000, getSelection: () => ({ isCollapsed: true }) },
        Node: { TEXT_NODE: 3 },
        NodeFilter: { SHOW_TEXT: 4, SHOW_ELEMENT: 1, FILTER_SKIP: SKIP, FILTER_ACCEPT: ACCEPT, FILTER_REJECT: REJECT },
        getComputedStyle: element => ({
            display: 'block', writingMode: 'horizontal-tb', whiteSpace: element.style.whiteSpace || 'normal',
        }),
    });
    return (character, lookupLinks = false) => {
        const text = texts.find(node => node.data.includes(character));
        const x = text.data.indexOf(character) * 10 + 5, y = text.line * 10 + 5;
        const hit = lookup(x, y, 1000, 16, lookupLinks);
        // Read the boxes back through the page: they must cover exactly the characters of the word.
        const boxed = hit && hit.boxes.map(([left, top]) => texts[top / 10].data[left / 10]).join('');
        return hit && { sentence: hit.sentence, word: hit.sentence.slice(hit.offset), boxed };
    };
}

test('a line break in the source does not end the sentence or the word', () => {
    const tap = page(['p', {}, '\n  私は昨日の夜、友達と一緒に\n  東\n京へ行った。次の文。\n']);
    assert.deepEqual(tap('友'), {
        sentence: '私は昨日の夜、友達と一緒に東京へ行った。', word: '友達と一緒に東京へ行った。', boxed: '友達と一緒に東京へ行った。',
    });
    assert.deepEqual(tap('東'), {
        sentence: '私は昨日の夜、友達と一緒に東京へ行った。', word: '東京へ行った。', boxed: '東京へ行った。',
    });
    assert.equal(tap('次').sentence, '次の文。');
});

test('a line break beside other scripts or tags reads as the space it shows as', () => {
    const tap = page(['p', {}, '新しい\nWeb page\r\nを見た', ['b', {}, '本'], '\nを読む。']);
    assert.equal(tap('新').sentence, '新しい Web page を見た本 を読む。');
    assert.equal(tap('新').boxed, '新しい');
    assert.equal(tap('本').boxed, '本');
});

test('line breaks that the page shows still end a sentence', () => {
    for (const whiteSpace of ['pre', 'pre-wrap', 'pre-line', 'break-spaces', 'preserve nowrap']) {
        const tap = page(['p', { whiteSpace }, '春の海\nひねもす\nのたり']);
        assert.equal(tap('ひ').sentence, 'ひねもす', whiteSpace);
    }
    const breaks = page(['p', {}, '春の海', ['br', {}], '\nひねもす', ['br', {}], '\nのたり']);
    assert.equal(breaks('ひ').sentence, 'ひねもす');
    const menu = page(['p', {}, ['span', {}, '天気'], '\n  ', ['span', {}, '地図']]);
    assert.equal(menu('地').sentence, '地図');
});

test('characters outside the basic plane keep their place after a line break', () => {
    const tap = page(['p', {}, '昔、\n𠮷野\nに住む。']);
    const hit = tap('野');
    assert.equal(hit.sentence, '昔、𠮷野に住む。');
    assert.equal(hit.boxed, '野に住む。');
});

test('linked lookup holds back only links whose tapped text is Japanese', () => {
    const tap = page(['p', {}, ['a', {}, '第3話を読む'], ' ', ['a', {}, 'Login 42'], ' ', ['a', {}, 'ﾆｭｰｽ'], ' ', ['a', {}, '𠮷野家'], ' plain words']);
    assert.equal(tap('話', true).boxed, '話を読む');
    assert.equal(tap('ﾆ', true).boxed, 'ﾆｭｰｽ');
    assert.equal(tap('野', true).sentence, '第3話を読む Login 42 ﾆｭｰｽ 𠮷野家 plain words');
    for (const character of ['L', '4', '3']) assert.equal(tap(character, true), null, character);
    // Outside links the user's own setting for other scripts still decides.
    assert.equal(tap('w', true).boxed, 'words');
    assert.equal(tap('話', false), null);
});
