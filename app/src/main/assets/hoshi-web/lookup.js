// Called once by Android on a native tap. Do not install listeners, expose a bridge,
// write page globals, or let the page see dictionary results or highlight lengths.
function (tapX, tapY, width, maxCharacters, lookupLinks) {
    try {
        const viewport = window.visualViewport;
        const scale = (viewport ? viewport.width : window.innerWidth) / width;
        const left = viewport ? viewport.offsetLeft : 0;
        const top = viewport ? viewport.offsetTop : 0;
        const x = left + tapX * scale, y = top + tapY * scale;
        const target = document.elementFromPoint(x, y);
        const links = 'a[href],[role="link"]';
        const controls = 'button,input,textarea,select,option,label,summary,audio,video,iframe,object,canvas,img,svg,' +
            '[role="button"],[role="textbox"],[role="menuitem"],[role="option"],[role="tab"]' +
            (lookupLinks && target && target.closest(links) ? '' : ',' + links + ',[onclick]');
        const skip = 'rt,rp,script,style,noscript,template,[hidden],[inert],[aria-hidden="true"]';
        if (!target || target.isContentEditable || target.closest(controls + ',' + skip) ||
            !window.getSelection().isCollapsed) return null;

        // A caret is BETWEEN characters. Verify the hit against both adjacent
        // glyphs to avoid looking up the nearest word when tapping whitespace.
        const caret = document.caretPositionFromPoint ? document.caretPositionFromPoint(x, y) :
            document.caretRangeFromPoint(x, y);
        if (!caret) return null;
        const node = caret.offsetNode || caret.startContainer;
        const at = caret.offsetNode ? caret.offset : caret.startOffset;
        if (!node || node.nodeType !== Node.TEXT_NODE || !node.parentElement ||
            node.parentElement.isContentEditable || node.parentElement.closest(controls + ',' + skip)) return null;
        const range = document.createRange();
        function rect(text, start, length) {
            range.setStart(text, start);
            range.setEnd(text, start + length);
            return range.getBoundingClientRect();
        }
        let start = -1;
        for (let i of [at, at - 1]) {
            if (i < 0 || i >= node.length) continue;
            if (i && /[\uDC00-\uDFFF]/.test(node.data[i])) i--;
            const ch = String.fromCodePoint(node.data.codePointAt(i));
            const r = rect(node, i, ch.length);
            if (x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) {
                start = i;
                break;
            }
        }
        if (start < 0 || /\s/.test(node.data[start])) return null;
        // Only Japanese words are held back from opening their link. The same characters as in WebLookupHit.kt.
        if (lookupLinks && target.closest(links) && !/^[\u3000-\u30ff\uff01-\uff9f\uffe0-\uffee\p{Script=Han}]/u.test(node.data.slice(start, start + 2)))
            return null;

        // Collect a bounded window on either side. Walking from the hit node
        // avoids scanning an entire long page. Ruby readings never shift offsets.
        const block = 'p,li,td,th,h1,h2,h3,h4,h5,h6,div,article,section,blockquote,pre,dd,dt,figcaption';
        const root = node.parentElement.closest(block) || document.body;
        let budget = 256;
        const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT, {
            acceptNode(n) {
                // On heavily annotated pages, shorten context instead of
                // discarding the tapped word when a walk hits its limit.
                if (--budget < 0) return NodeFilter.FILTER_ACCEPT;
                if (n.nodeType === Node.TEXT_NODE) return NodeFilter.FILTER_ACCEPT;
                if (n.matches(skip) || getComputedStyle(n).display === 'none') return NodeFilter.FILTER_REJECT;
                if (n.matches('br,hr,' + block) || n.isContentEditable || n.matches('input,textarea,select'))
                    return NodeFilter.FILTER_ACCEPT;
                return NodeFilter.FILTER_SKIP;
            }
        });
        function adjacent(forward) {
            const n = forward ? walker.nextNode() : walker.previousNode();
            if (budget < 0 || !n || n.nodeType !== Node.TEXT_NODE || (n.parentElement.closest(block) || document.body) !== root)
                return null;
            return n;
        }
        // Many pages wrap their source by hand. Unless white-space keeps them, those line breaks are
        // layout: nothing between two Japanese characters, a space elsewhere. A character that goes
        // becomes NUL first, so that every index still names the same character of the node.
        const japanese = /[\u3000-\u30ff\u3400-\u9fff\uf900-\ufaff\uff00-\uffef\ud840-\udfff]/;
        function flat(n, from, to) {
            const data = n.data.slice(from, to);
            // A node of nothing but white space separates menu entries and the like.
            if (!/[\n\r]/.test(data) || !/\S/.test(data) ||
                /pre|break/.test(getComputedStyle(n.parentElement).whiteSpace)) return data;
            return data.replace(/[ \t\f\n\r]*[\n\r][ \t\f\n\r]*/g, (gap, i) => {
                const join = japanese.test(data[i - 1] || '') && japanese.test(data[i + gap.length] || '');
                return (join ? '\0' : ' ') + '\0'.repeat(gap.length - 1);
            });
        }
        const from = Math.max(0, start - 512);
        const own = flat(node, from, start + 512);
        let prior = own.slice(0, start - from);
        walker.currentNode = node;
        while (prior.length < 512) {
            const n = adjacent(false);
            if (!n) break;
            prior = flat(n, Math.max(0, n.length - 512 + prior.length), n.length) + prior;
        }
        if (/^[\uDC00-\uDFFF]/.test(prior)) prior = prior.slice(1);
        budget = 256;
        walker.currentNode = node;
        const runs = [];
        let following = '';
        for (let n = node; n && following.length < 512; n = adjacent(true)) {
            const first = n === node ? start : 0;
            const part = n === node ? own.slice(start - from) : flat(n, 0, 512 - following.length);
            if (part.length) {
                runs.push({ node: n, first, text: part });
                following += part;
            }
        }
        if (/[\uD800-\uDBFF]$/.test(following)) following = following.slice(0, -1);

        const text = prior + following;
        function boundary(i) {
            const c = text[i];
            if ((c === '.' || c === '．') && /[0-9０-９]/.test(text[i-1]) && /[0-9０-９]/.test(text[i+1]))
                return false;
            return '。！？.!?．\n\r\u2028\u2029'.includes(c);
        }
        let first = prior.length, last = first;
        while (first && !boundary(first - 1)) first--;
        while (last < text.length && !boundary(last)) last++;
        while (last < text.length && '。！？.!?．…」』】）)'.includes(text[last])) last++;
        const before = text.slice(first, prior.length).replace(/\0/g, '').trimStart();
        const after = text.slice(prior.length, last).replace(/\0/g, '').trimEnd();
        if (!after) return null;

        // Each box represents one Unicode scalar. The sentence offset is UTF-16,
        // matching DOM and Kotlin string offsets, even after supplementary kanji.
        const boxes = [];
        const limit = Math.min(after.length, 2 * maxCharacters);
        let consumed = 0;
        outer: for (const run of runs) {
            for (const character of run.text) {
                if (character === '\0') {
                    run.first++;
                    continue;
                }
                if (consumed >= limit || boxes.length >= maxCharacters || /\s/.test(character)) break outer;
                const r = rect(run.node, run.first, character.length);
                boxes.push([(r.left - left) / scale, (r.top - top) / scale, r.width / scale, r.height / scale]);
                run.first += character.length;
                consumed += character.length;
            }
        }
        return {
            sentence: before + after,
            offset: before.length,
            vertical: getComputedStyle(node.parentElement).writingMode.startsWith('vertical'),
            boxes: boxes
        };
    } catch (_) {
        return null;
    }
}
