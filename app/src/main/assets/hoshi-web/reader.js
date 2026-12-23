// Run on demand in the current document. Return only plain text, never page markup,
// URLs, attributes or form values. Keep paragraphs and remove interleaved ruby readings.
// WebReader.kt checks the same limits: the page can answer anything.
(() => {
  const exclude = [
    'script,style,noscript,template,nav,footer,aside,dialog,form,button,input,select,textarea',
    'rt,rp,iframe,object,embed,svg,canvas,video,audio,[hidden],[aria-hidden="true"]',
    '[role="navigation"],[role="banner"],[role="search"],[role="contentinfo"],[role="dialog"]',
    '[role="button"],[role="textbox"],[contenteditable]:not([contenteditable="false"])',
    '.advertisement,.ads,.social-share,.sidebar,.related-posts,.comments,.breadcrumb,.toc'
  ].join(',');
  function visible(el) {
    if (el.matches(exclude)) return false;
    const css = getComputedStyle(el);
    return css.display !== 'none' && css.visibility !== 'hidden' && css.opacity !== '0';
  }
  // Multiple articles usually indicate a feed. Prefer the whole main column over the first teaser.
  function unique(selector) {
    const matches = document.querySelectorAll(selector);
    if (matches.length !== 1) return null;
    let ancestors = 0;
    for (let el = matches[0]; el; el = el.parentElement) {
      if (++ancestors > 96 || !visible(el)) return null;
    }
    return matches[0];
  }
  const root = unique('.main_text,#novel_honbun,.p-novel__body,.widget-episodeBody')
    || unique('[itemprop="articleBody"],.entry-content,.article-body')
    || unique('article') || unique('main,[role="main"]') || document.body;
  if (!root) return null;

  let current = '', title = '', chars = 0, nodes = 0;
  const paragraphs = [];
  function flush() {
    const text = current.replace(/\s+/g, ' ').trim();
    if (text) paragraphs.push(text);
    current = '';
  }
  function visit(node, depth) {
    if (++nodes > 150000 || depth > 96) throw new RangeError();
    if (node.nodeType === 3) {
      chars += node.length;
      if (chars > 400000) throw new RangeError();
      current += node.data;
      return;
    }
    if (node.nodeType !== 1 || !visible(node)) return;
    if (node.matches('header') && !node.querySelector('h1')) return;
    const block = node.matches('address,article,blockquote,br,div,dd,dt,figcaption,h1,h2,h3,h4,h5,h6,li,p,pre,section,td,th,tr');
    if (block) flush();
    const headline = node.matches('h1') && !title && !paragraphs.length;
    for (let child = node.firstChild; child; child = child.nextSibling) visit(child, depth + 1);
    if (block) flush();
    if (headline) title = paragraphs.splice(0).join(' ');
  }
  try {
    visit(root, 0);
    flush();
    if (!paragraphs.length) return null;
    if (paragraphs.length > 20000) throw new RangeError();
    return title + '\n' + paragraphs.join('\n');
  } catch (error) {
    // An exceptionally large or deep document should fail rather than save a truncated book.
    return error instanceof RangeError ? 'too-long' : null;
  }
})()
