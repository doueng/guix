// What a reader of the open thread page sees, measured in the page by
// detail_layout_e2e.clj with every fold open and scrolled to the end. Each
// list names offenders only, so an empty list is a pass.
(() => {
  const pane = document.querySelector('section.detail');
  const vw = innerWidth, vh = innerHeight;
  const probe = document.createElement('div');
  probe.style.cssText = 'position:fixed;inset:0;visibility:hidden;pointer-events:none;padding:env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left)';
  document.body.append(probe);
  const ps = getComputedStyle(probe);
  const ins = {top: parseFloat(ps.paddingTop), right: parseFloat(ps.paddingRight), bottom: parseFloat(ps.paddingBottom), left: parseFloat(ps.paddingLeft)};
  probe.remove();
  // A pane scrolls the page up and down; it bounds text like the screen does.
  const panes = new Set([pane, document.querySelector('.list'), document.body, document.documentElement, document.querySelector('#app')]);
  const name = (e) => {
    const own = e.tagName.toLowerCase() + [...e.classList].map(c => '.' + c).join('');
    const up = e.parentElement && e.parentElement.closest('[class]');
    return (up ? up.className.split(' ')[0] + ' > ' : '') + own;
  };
  const clip = (s) => (s || '').replace(/\s+/g, ' ').trim().slice(0, 60);
  const screen = {left: ins.left, right: vw - ins.right};
  // The box that bounds E's content: its nearest clipping ancestor, or null
  // inside a box that scrolls sideways (a code block may hold wide lines).
  const bound = (e) => {
    for (let a = e.parentElement; a; a = a.parentElement) {
      const s = getComputedStyle(a);
      const r = a.getBoundingClientRect();
      const box = {left: r.left + a.clientLeft, right: r.left + a.clientLeft + a.clientWidth};
      if (panes.has(a)) return {left: Math.max(box.left, screen.left), right: Math.min(box.right, screen.right)};
      if (s.overflowX === 'auto' || s.overflowX === 'scroll') return null;
      if (s.overflowX !== 'visible') return box;
    }
    return screen;
  };
  const outside = (r, b) => r.width > 0 && (r.right > b.right + 1 || r.left < b.left - 1);
  const escapes = [];
  const walker = document.createTreeWalker(pane, NodeFilter.SHOW_TEXT);
  for (let n; (n = walker.nextNode());) {
    if (!n.data.trim()) continue;
    const b = bound(n.parentElement);
    if (!b) continue;
    const range = document.createRange();
    range.selectNodeContents(n);
    const r = [...range.getClientRects()].find(r => outside(r, b));
    if (r) escapes.push({el: name(n.parentElement), text: clip(n.data), left: Math.round(r.left), right: Math.round(r.right), within: [Math.round(b.left), Math.round(b.right)]});
  }
  const all = [...pane.querySelectorAll('*')].filter(e => e.getClientRects().length);
  for (const e of all.filter(e => e.matches('button, input, textarea, select, pre, .table, img'))) {
    const b = bound(e);
    const r = e.getBoundingClientRect();
    if (b && outside(r, b)) escapes.push({el: name(e), text: clip(e.textContent || e.placeholder), left: Math.round(r.left), right: Math.round(r.right), within: [Math.round(b.left), Math.round(b.right)]});
  }
  const clipped = all.filter(e => {
    if (panes.has(e)) return false;
    const s = getComputedStyle(e);
    const hides = (o) => o === 'hidden' || o === 'clip';
    return (hides(s.overflowX) && e.scrollWidth > e.clientWidth + 1) || (hides(s.overflowY) && e.scrollHeight > e.clientHeight + 1);
  }).map(e => ({el: name(e), text: clip(e.textContent)}));
  const prose = 'p, li, td, th, blockquote, .md, .ev, .evidence, .meta';
  const targets = all.filter(e => e.matches('button, input, textarea, select, summary, a') && !(e.matches('a') && e.closest(prose)))
    .map(e => { const r = (e.closest('label') || e).getBoundingClientRect(); return {el: name(e), text: clip(e.textContent || e.placeholder || e.getAttribute('aria-label')), w: Math.round(r.width), h: Math.round(r.height)}; });
  const rgba = (c) => c.match(/[\d.]+/g).map(Number);
  const lum = (c) => rgba(c).slice(0, 3).map(v => v / 255).map(v => v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4).reduce((s, v, i) => s + v * [0.2126, 0.7152, 0.0722][i], 0);
  const bgOf = (e) => { for (let a = e; a; a = a.parentElement) { const c = getComputedStyle(a).backgroundColor; const v = rgba(c); if (v.length < 4 || v[3] > 0.5) return c; } return 'rgb(255, 255, 255)'; };
  const texts = all.filter(e => [...e.childNodes].some(n => n.nodeType === 3 && n.data.trim()));
  const contrast = texts.filter(e => !e.closest(':disabled') && !e.closest('pre')).map(e => {
    const s = getComputedStyle(e);
    const [a, b] = [lum(s.color), lum(bgOf(e))].sort((x, y) => y - x);
    const size = parseFloat(s.fontSize), large = size >= 24 || (size >= 18.66 && Number(s.fontWeight) >= 700);
    return {el: name(e), text: clip(e.textContent), ratio: Math.round((a + 0.05) / (b + 0.05) * 100) / 100, need: large ? 3 : 4.5};
  }).filter(c => c.ratio < c.need);
  // One element per face asked for, tagged so CDP can ask which font drew it.
  const faces = {};
  document.querySelectorAll('[data-face]').forEach(e => e.removeAttribute('data-face'));
  texts.forEach(e => {
    const s = getComputedStyle(e);
    const k = [s.fontFamily.split(',')[0].trim().replace(/"/g, ''), Number(s.fontWeight), s.fontStyle].join('|');
    if (!faces[k]) { faces[k] = name(e); e.setAttribute('data-face', k); }
  });
  const columns = [...pane.querySelectorAll('.ev .w, .id, .age, .fm')].filter(e => e.getClientRects().length)
    .filter(e => { const s = getComputedStyle(e); return !(s.fontVariantNumeric.includes('tabular-nums') || /mono/i.test(s.fontFamily.split(',')[0])); })
    .map(e => ({el: name(e), text: clip(e.textContent)}));
  const seconds = (v) => Math.max(...v.split(',').map(parseFloat));
  const motion = all.map(e => { const s = getComputedStyle(e); return {el: name(e), s: Math.max(seconds(s.transitionDuration), seconds(s.animationDuration))}; }).filter(m => m.s > 0.01);
  // Characters a prose line holds: text length over the lines it takes.
  const measure = [...pane.querySelectorAll('.md p, .md li, .summary, .q, .ask .detail')].filter(e => e.getClientRects().length).map(e => {
    const range = document.createRange(); range.selectNodeContents(e);
    const lines = new Set([...range.getClientRects()].map(r => Math.round(r.bottom))).size;
    return {el: name(e), chars: Math.round(e.textContent.length / Math.max(lines, 1)), lines};
  }).filter(m => m.lines > 1 && m.chars > 90);
  // The header's innermost boxes, its words and buttons, as a padded bar's
  // own edge may run under the notch.
  const top = Math.min(...[...document.querySelectorAll('.dh *')].filter(e => !e.children.length && e.getClientRects().length).map(e => e.getBoundingClientRect().top));
  pane.scrollTop = pane.scrollHeight;
  const bottom = Math.max(...[...pane.querySelectorAll('.body > *')].filter(e => e.getClientRects().length).map(e => e.getBoundingClientRect().bottom));
  pane.scrollTop = 0;
  return {vw, vh, insets: ins, pageOverflow: document.documentElement.scrollWidth - vw, paneOverflow: pane.scrollWidth - pane.clientWidth,
          escapes, clipped, targets, contrast, faces, columns, motion, measure,
          safe: {top: Math.round(top), bottom: Math.round(bottom), vh}};
})()
