// Bombadil drives Tern's varv Inbox (T258) over the churning controller of
// varv.bombadil, as inbox.ts drives the Emacs one: the thread list on top,
// list-rows high (10, its mode line included), the selected thread under it.
import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const CN = "\x0e";
const ESC = "\x1b";

type Row = { id: string; glyph: string; asks: number };
type View = { lines: string[]; rows: Row[]; selected: string | null; asks: string[]; picked: string[];
  listCursor: string | null; inPane: boolean; echo: string; key: string | null; badge: number | null;
  status: string; drawn: boolean; mode: number | null };

// The list's height, its mode line included: tern.mod.varv's default.
const LIST_ROWS = 10;

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  // The list is the top window: its rows end at its mode line, which names it.
  const found = lines.findIndex((l) => /\*varv threads\*/.test(l));
  const mode = found >= 0 ? found : null;
  const split = mode ?? -1;
  const cur = s.cursor.position;
  const rows: Row[] = [];
  let listCursor: string | null = null;
  for (let i = 0; i < split; i++) {
    const m = lines[i].match(/^\s*\d*\s*.(.) (T\d+)\s/);
    if (m) {
      const q = lines[i].match(/(\d+)\?\s+\S+\s*$/);
      rows.push({ glyph: m[1], id: m[2], asks: q ? parseInt(q[1], 10) : 0 });
      if (cur.row === i) listCursor = m[2];
    }
  }
  const right = lines.slice(split + 1, n - 2);
  const head = right.map((l) => l.match(/(T\d+)\s+1-9 pick/)).find((m) => m);
  const asks: string[] = [];
  const picked: string[] = [];
  let ask: string | null = null;
  for (const l of right) {
    const a = l.match(/\*+ a\d+ (q\d{3} [a-z]+\?)/);
    if (a) { ask = a[1]; asks.push(ask); }
    if (ask && /<- picked\s*$/.test(l) && !picked.includes(ask)) picked.push(ask);
  }
  const badge = lines.join("\n").match(/varv inbox · (\d+) need you/);
  return { lines, rows, selected: head ? head[1] : null, asks, picked, listCursor,
    inPane: mode !== null && cur.row > mode, echo: lines[n - 1].trim(), key: typed(s.lastAction),
    badge: badge ? parseInt(badge[1], 10) : null, status: lines[n - 2], drawn: rows.length > 0, mode };
});
const v = () => view.current as View;
const glyphOf = (id: string | null) => v().rows.find((r) => r.id === id)?.glyph ?? null;

// A thread with an open ask is on you in the list.
export const rowWithAsksNeverWorking = always(() => v().rows.every((r) => r.asks === 0 || r.glyph === "●"));

// The list shows a thread, once the controller has any (it starts three).
export const listFills = eventually(() => v().drawn).within(20, "seconds");

// The list keeps its height on top, whatever the keys and the churn do:
// list-rows rows, so its mode line is row LIST_ROWS - 1 (T258, o4829).
export const listHeightFixed = always(() => !v().drawn || v().mode === LIST_ROWS - 1);

// The thread under the list follows the list's cursor, soon after it moves,
// by j and k or by the engine's own motions (gg, G, C-d), which run no hook.
// The cursor is on screen, so its row, the selected thread's, is in view.
const cursorOffSelected = () => !v().inPane && v().listCursor !== null && v().selected !== null && v().listCursor !== v().selected;
export const listCursorOnSelected = always(now(cursorOffSelected).implies(eventually(() => !cursorOffSelected()).within(2, "seconds")));

// The list scrolls to keep the selected thread's row in view, soon after a
// move or a reload reorders it.
const selectedHidden = () => !v().inPane && v().selected !== null && v().drawn && !v().rows.some((r) => r.id === v().selected);
export const selectedInView = always(now(selectedHidden).implies(eventually(() => !selectedHidden()).within(2, "seconds")));

// A picked ask that is sent leaves the thread, or the controller says why not.
// Only varv's refusals count, not any message, so keys that lag (T258: fetches
// on Tern's fibers held them for seconds) fail it.
const refused = () => /^(sent T\d+|varv: (stale|no-such-ask|The ask on T\d+ changed))/.test(v().echo);
export const sentAskCloses = always(() => {
  const picked = v().picked;
  return now(() => picked.length > 0)
    .and(next(() => v().key === CN || v().key === "s"))
    .implies(eventually(() => picked.every((a) => !v().asks.includes(a)) || refused()).within(8, "seconds"));
});

// The Inbox binds s and the digits in both panes, so the avy jump (s, then
// "char 1:") never starts there (T265: in the list, s fell through to it).
export const noJumpInInbox = always(() => !/^char \d:/.test(v().echo));

// An error from Tern itself (not a refusal varv explains) never shows.
export const noTernErrors = always(() => !/^(error: |hook |timer |no command )/.test(v().echo));

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]]/g, (c) => "\\" + c) } });

export const inList = weighted([
  [6, actions(() => [key("j"), key("k")])],
  // Motions the engine runs itself, so the list scrolls and the details follow without a command.
  [2, actions(() => [key("gg"), key("G"), key("\x04"), key("\x15")])],
  [2, actions(() => [key("]t"), key("[t")])],
  [2, actions(() => [key("\t")])],
  [1, actions(() => [key("gr")])],
  // Read marks, resume and do not disturb: harmless on any thread, and a
  // refusal (u on a live Worker) is varv's message, not a Tern error.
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
