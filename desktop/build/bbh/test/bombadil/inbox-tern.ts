// Bombadil drives Tern's bbh Inbox (T258) over the churning controller of
// bbh.bombadil, as inbox.ts drives the Emacs one: the thread list on the
// left half, the selected thread on the right.
import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const CN = "\x0e";
const ESC = "\x1b";

type Row = { id: string; glyph: string; asks: number };
type View = { lines: string[]; rows: Row[]; selected: string | null; asks: string[]; picked: string[];
  listCursor: string | null; inPane: boolean; echo: string; key: string | null; badge: number | null;
  status: string; drawn: boolean; split: number };

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const cols = s.grid.size.columns;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  // Tern splits evenly: the list is the left half, then a separator.
  const split = Math.floor(cols / 2);
  const cur = s.cursor.position;
  const rows: Row[] = [];
  let listCursor: string | null = null;
  for (let i = 1; i < n - 2; i++) {
    const left = lines[i].slice(0, split);
    const m = left.match(/^\s*\d*\s*.(.) (T\d+)\s/);
    if (m) {
      const q = left.match(/(\d+)\?\s+\S+\s*$/);
      rows.push({ glyph: m[1], id: m[2], asks: q ? parseInt(q[1], 10) : 0 });
      if (cur.row === i && cur.column < split) listCursor = m[2];
    }
  }
  const right = lines.slice(0, n - 2).map((l) => l.slice(split + 1));
  const head = right.map((l) => l.match(/(T\d+)\s+1-9 pick/)).find((m) => m);
  const asks: string[] = [];
  const picked: string[] = [];
  let ask: string | null = null;
  for (const l of right) {
    const a = l.match(/\*+ a\d+ (q\d{3} [a-z]+\?)/);
    if (a) { ask = a[1]; asks.push(ask); }
    if (ask && /<- picked\s*$/.test(l) && !picked.includes(ask)) picked.push(ask);
  }
  const badge = lines.join("\n").match(/bbh inbox · (\d+) need you/);
  return { lines, rows, selected: head ? head[1] : null, asks, picked, listCursor,
    inPane: cur.column > split, echo: lines[n - 1].trim(), key: typed(s.lastAction),
    badge: badge ? parseInt(badge[1], 10) : null, status: lines[n - 2], drawn: rows.length > 0, split };
});
const v = () => view.current as View;
const glyphOf = (id: string | null) => v().rows.find((r) => r.id === id)?.glyph ?? null;

// A thread with an open ask is on you in the list.
export const rowWithAsksNeverWorking = always(() => v().rows.every((r) => r.asks === 0 || r.glyph === "●"));

// The list shows a thread, once the controller has any (it starts three).
export const listFills = eventually(() => v().drawn).within(20, "seconds");

// The list's cursor is on the selected thread, soon after it moves.
const cursorOffSelected = () => !v().inPane && v().listCursor !== null && v().selected !== null && v().listCursor !== v().selected;
export const listCursorOnSelected = always(now(cursorOffSelected).implies(eventually(() => !cursorOffSelected()).within(2, "seconds")));

// A picked ask that is sent leaves the thread, or the controller says why not.
// Only bbh's refusals count, not any message, so keys that lag (T258: fetches
// on Tern's fibers held them for seconds) fail it.
const refused = () => /^(sent T\d+|bbh: (stale|no-such-ask|The ask on T\d+ changed))/.test(v().echo);
export const sentAskCloses = always(() => {
  const picked = v().picked;
  return now(() => picked.length > 0)
    .and(next(() => v().key === CN || v().key === "s"))
    .implies(eventually(() => picked.every((a) => !v().asks.includes(a)) || refused()).within(8, "seconds"));
});

// The Inbox binds s and the digits in both panes, so the avy jump (s, then
// "char 1:") never starts there (T265: in the list, s fell through to it).
export const noJumpInInbox = always(() => !/^char \d:/.test(v().echo));

// An error from Tern itself (not a refusal bbh explains) never shows.
export const noTernErrors = always(() => !/^(error: |hook |timer |no command )/.test(v().echo));

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]]/g, (c) => "\\" + c) } });

export const inList = weighted([
  [6, actions(() => [key("j"), key("k")])],
  [2, actions(() => [key("]t"), key("[t")])],
  [2, actions(() => [key("\t")])],
  [1, actions(() => [key("gr")])],
  // Read marks, resume and do not disturb: harmless on any thread, and a
  // refusal (u on a live Worker) is bbh's message, not a Tern error.
  [1, actions(() => [key("m"), key("U"), key("M"), key("u"), key("gn")])],
  // The header's keys, on the selected thread's newest ask (T265).
  [2, actions(() => [key("1"), key("."), key("s")])],
]).when(() => !v().inPane);

export const inPane = weighted([
  [3, actions(() => [key("j"), key("k")])],
  [4, actions(() => [key("1"), key("2"), key(".")])],
  [2, actions(() => [key(CN), key("s")])],
  [2, actions(() => [key("o"), key("]t")])],
  [1, actions(() => [key("\t")])],
  [1, actions(() => [key("m"), key("U"), key("A"), key("u")])],
]).when(() => v().inPane);

export const leaveInsert = actions(() => [key(ESC)]).when(() => /INSERT/.test(v().status));
