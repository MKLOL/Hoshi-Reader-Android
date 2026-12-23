import assert from 'node:assert/strict';
import fs from 'node:fs';
import test from 'node:test';
import vm from 'node:vm';

const script = [
    ...['popup-common', 'popup-kana', 'popup-readers'].map(name => '../../../../shared/sui-study-core/apple/Resources/' + name + '.js'),
    '../../main/assets/hoshi-popup/popup.js',
].map(path => fs.readFileSync(new URL(path, import.meta.url), 'utf8')).join('\n');

function popup(needsAudio = true) {
    const played = [];
    const mined = [];
    const audio = [];
    const requests = [];
    const webkit = { messageHandlers: {
        playWordAudio: { postMessage: value => played.push(value.url) },
        mineEntry: { postMessage: value => { mined.push(value.expression); audio.push(value.audio); return true; } },
        duplicateCheck: { postMessage: async () => false },
    } };
    const window = {
        webkit, audioSources: ['https://audio.example/{term}'], needsAudio,
        getSelection: () => null, addEventListener() {},
    };
    const document = {
        addEventListener() {}, scrollingElement: { scrollTop: 0 },
        getElementById: () => ({ replaceChildren() {} }), querySelector: () => null,
    };
    const api = vm.runInNewContext(script + '\n;({playEntryAudio, mineEntryAtIndex})', {
        window, document, webkit, AbortController, URLSearchParams, setTimeout,
        fetch: (url, {signal}) => new Promise(resolve => requests.push({
            url, signal, complete: audioUrl => resolve({
                json: async () => ({ type: 'audioSourceList', audioSources: [{url:audioUrl}] }),
            }),
        })),
    });
    function select(expression) {
        window.resetPopupResults();
        window.lookupEntries = [{expression, reading: expression, glossaries: [], frequencies: [], pitches: [], rules: ''}];
        window.entryCount = 1;
    }
    return { ...api, played, mined, audio, requests, select };
}

test('a dismissed word cannot play or cache audio, and its note is already on its way', async () => {
    const popupView = popup();
    popupView.select('来る');
    const audio = popupView.playEntryAudio(0);
    const mine = popupView.mineEntryAtIndex(0);
    assert.deepEqual(popupView.mined, ['来る'], 'the note must not wait for its recording');
    assert.equal(popupView.requests.length, 1);
    popupView.select('今日');
    assert.equal(popupView.requests[0].signal.aborted, true);
    const next = popupView.playEntryAudio(0);
    popupView.requests[0].complete('old.mp3');
    popupView.requests[1].complete('today.mp3');
    await Promise.all([audio, mine, next]);
    assert.deepEqual(popupView.played, ['today.mp3']);
    await popupView.mineEntryAtIndex(0);
    assert.deepEqual(popupView.mined, ['来る', '今日']);
    assert.deepEqual(popupView.audio, ['', 'today.mp3'], 'Android looks up a recording the card did not have');
    assert.equal(popupView.requests.length, 2);
});


test('a note without an audio field can be added while playback is still fetching', async () => {
    const view = popup(false);
    view.select('来る');
    const playback = view.playEntryAudio(0);
    await view.mineEntryAtIndex(0);
    assert.deepEqual(view.mined, ['来る']);
    view.requests[0].complete('kuru.mp3');
    await playback;
});

test('a voicing mark is looked up with the kana it belongs to', () => {
    const source = fs.readFileSync(new URL('../../main/assets/hoshi-popup/selection.js', import.meta.url), 'utf8');
    const window = {};
    vm.runInNewContext(source, { window, Node: {}, NodeFilter: {}, document: { addEventListener() {} } });
    const start = (text, offset) => window.hoshiSelection.voicedKanaOffset(text, offset);
    assert.equal(start('ｶﾞﾗｽ', 1), 0);
    assert.equal(start('か\u3099', 1), 0);
    assert.equal(start('ｶﾞﾗｽ', 2), 2);
    assert.equal(start('赤ﾞ', 1), 1);
    assert.equal(start('ﾞ', 0), 0);
});
