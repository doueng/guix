import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const CN = "\x0e";
const ESC = "\x1b";

type Row = { id: string; glyph: string; asks: number };
type View = { lines: string[]; rows: Row[]; selected: string | null; asks: string[]; picked: string[];
  listCursor: string | null; inPane: boolean; echo: string; key: string | null; badge: number | null;
  status: string; drawn: boolean; mode: number | null };

const LIST_ROWS = 10;

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  // Narrow split glass Inbox (T426): top pane is *varv thread* (0 .. split-1),
  // bottom LIST_ROWS pane is *varv threads* (split .. n-2), echo is row n-1.
  const split = Math.max(0, n - 1 - LIST_ROWS);
  const cur = s.cursor.position;
  const rows: Row[] = [];
  let listCursor: string | null = null;
  for (let i = split; i < n; i++) {
    const m = lines[i].match(/^\s*.?([●◐✖✓·])\s+(T\d+)\s/);
    if (m) {
      const q = lines[i].match(/(\d+)\?\s+\S+\s*$/);
      rows.push({ glyph: m[1], id: m[2], asks: q ? parseInt(q[1], 10) : 0 });
      if (cur.row === i) listCursor = m[2];
    }
  }
  const detail = lines.slice(0, split);
  const asks: string[] = [];
  const picked: string[] = [];
  let ask: string | null = null;
  for (const l of detail) {
    const a = l.match(/\ba\d+\s+(q\d{3} [a-z]+\?)/);
    if (a) { ask = a[1]; asks.push(ask); }
    if (ask && /<- picked\s*$/.test(l) && !picked.includes(ask)) picked.push(ask);
  }
  return {
    lines, rows, selected: listCursor, asks, picked, listCursor,
    inPane: cur.row < split, echo: lines[n - 1].trim(), key: typed(s.lastAction),
    badge: null, status: lines[n - 2], drawn: rows.length > 0, mode: split,
  };
});
const v = () => view.current as View;

export const rowWithAsksNeverWorking = always(() => v().rows.every((r) => r.asks === 0 || r.glyph === "●"));

export const listFills = eventually(() => v().drawn).within(20, "seconds");

const refused = () => /^(sent T\d+|varv: (stale|no-such-ask|The ask on T\d+ changed))/.test(v().echo);
export const sentAskCloses = always(() => {
  const picked = v().picked;
  return now(() => picked.length > 0)
    .and(next(() => v().key === CN || v().key === "s"))
    .implies(eventually(() => picked.every((a) => !v().asks.includes(a)) || refused()).within(8, "seconds"));
});

export const noJumpInInbox = always(() => !/^char \d:/.test(v().echo));

export const noTernErrors = always(() => !/^(error: |hook |timer |no command )/.test(v().echo));

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]]/g, (c) => "\\" + c) } });

export const inList = weighted([
  [6, actions(() => [key("j"), key("k")])],
  [2, actions(() => [key("gg"), key("G"), key("\x04"), key("\x15")])],
  [2, actions(() => [key("]t"), key("[t")])],
  [2, actions(() => [key("\t")])],
  [1, actions(() => [key("gr")])],
  [1, actions(() => [key("m"), key("U"), key("M"), key("u"), key("gn")])],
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
