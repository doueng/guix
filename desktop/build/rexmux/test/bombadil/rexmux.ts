import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const ESC = "\x1b";
const AS = "\x1b ";
const MX = "\x1bx";

type View = {
  tabs: number;
  panes: number;
  markers: number;
  marked: string | null;
  markedBlocked: boolean;
  focus: string | null;
  blocked: number;
  commandsLoading: boolean;
  last: string;
  mx: boolean;
  minibuffer: boolean;
  selected: number;
  candidates: number;
  prefix: boolean;
  whichKey: number;
  key: string | null;
  wasPrefix: boolean;
  wasMinibuffer: boolean;
};

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

let lastPrefix = false;
let lastMinibuffer = false;

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const status = lines[n - 2] ?? "";
  const last = (lines[n - 1] ?? "").trimEnd();
  const titles = lines.slice(1, n - 2).flatMap((l) => [...l.matchAll(/([▶─]) ([^─│┌┐└┘]*[^─│┌┐└┘ ])(?= *(?:─|│|$))/g)]);
  const marked = titles.filter((m) => m[1] === "▶");
  const nameOf = (t: string) => t.replace(/ ↑ history.*$/, "").replace(/ [!●○✓✗?] .*$/, "");
  const mb = s.cursor.position.row === n - 1;
  const cands = lines.slice(1, n - 2).filter((l) => /^[> ] \S/.test(l));
  const fields = status.trim().split(" │ ");
  const fm = status.match(/focus (\S+)/) ??
    [null, fields[fields.findIndex((f) => f.startsWith("agents ")) - 1] ?? "-"];
  const bm = status.match(/blocked (\d+)/);
  const prefix = /^alt\+space( \S+)*-$/.test(last);
  const key = typed(s.lastAction);
  const v: View = {
    tabs: ((lines[0] ?? "").match(/(\[\d+|  \d+)/g) ?? []).length,
    panes: titles.length,
    markers: marked.length,
    marked: marked.length ? nameOf(marked[0][2]) : null,
    markedBlocked: marked.length > 0 && / ! /.test(marked[0][2]),
    focus: fm && fm[1] !== "-" ? fm[1] : null,
    blocked: bm ? parseInt(bm[1], 10) : 0,
    commandsLoading: /commands loading/.test(status),
    last,
    mx: mb && /^M-x( |$)/.test(last),
    minibuffer: mb,
    selected: cands.filter((l) => l.startsWith("> ")).length,
    candidates: cands.length,
    prefix,
    whichKey: prefix ? lines.slice(1, n - 2).filter((l) => /^  \S+( \S+)*  \S/.test(l)).length : 0,
    key,
    wasPrefix: lastPrefix,
    wasMinibuffer: lastMinibuffer,
  };
  lastPrefix = prefix;
  lastMinibuffer = mb;
  return v;
});

const v = () => view.current as View;

export const oneFocusedPane = always(() => v().markers <= 1);
const focusDisagrees = () => v().marked !== null && v().focus !== null && !v().focus!.startsWith(v().marked!);
export const statusNamesTheFocusedPane = always(
  now(focusDisagrees).implies(eventually(() => !focusDisagrees()).within(2, "seconds")));

export const mxSelectsOneCandidate = always(() => !v().mx || v().candidates === 0 || v().selected === 1);

export const escapeLeavesTheMinibuffer = always(
  () => !(v().wasMinibuffer && (v().key === ESC || v().key === "\x07")) || !v().minibuffer);

export const prefixShowsItsKeys = always(
  () => !(v().key === AS && !v().wasPrefix && !v().wasMinibuffer) || (v().prefix && v().whichKey > 0));

export const nextBlockedReachesABlockedAgent = always(
  now(() => v().key === AS + "u" && v().blocked > 0 && !v().wasMinibuffer && !v().wasPrefix)
    .implies(eventually(() => v().markedBlocked).within(3, "seconds")));

export const ctrlBIsNoPrefix = always(
  () => !(v().key === "\x02" && !v().wasPrefix && !v().wasMinibuffer) || !v().prefix);

export const blockedAgentStaysCounted = always(
  now(() => v().blocked > 0).implies(next(() => v().blocked > 0 || v().minibuffer || v().focus === null)));

export const commandsStayLoaded = always(() => !v().commandsLoading);

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]()?*+|^$\\]/g, (c) => "\\" + c) } });
const SAFE_MX = ["panes: next", "tabs: next", "panes: zoom", "agents: focus the next blocked", "panes: focus left"];

export const normal = weighted([
  [4, actions(() => [key(AS + "wh"), key(AS + "wj"), key(AS + "wk"), key(AS + "wl"), key(AS + "ww")])],
  [3, actions(() => [key(AS + "tl"), key(AS + "th"), key(AS + "t1"), key(AS + "t2")])],
  [3, actions(() => [key(AS + "u")])],
  [1, actions(() => [key(AS + "U")])],
  [2, actions(() => [key(AS + "wv"), key(AS + "ws")]).when(() => v().panes < 5)],
  [1, actions(() => [key(AS + "tn")]).when(() => v().tabs < 4)],
  [1, actions(() => [key(AS + "d")]).when(() => v().panes > 2 && !v().markedBlocked)],
  [1, actions(() => [key(AS + "wm")])],
  [2, actions(() => [key(AS)])],
  [3, actions(() => [key(MX)])],
  [1, actions(() => [key(AS + ".")])],
  [1, actions(() => [key("\x02")])],
  [1, actions(() => [key("ls\r")])],
]).when(() => !v().minibuffer && !v().prefix);

export const inPrefix = weighted([
  [3, actions(() => [key("w"), key("t"), key("u"), key("l")])],
  [2, actions(() => [key(ESC), key("\x07")])],
  [1, actions(() => [key("q")])],
]).when(() => v().prefix);

export const inMx = weighted([
  [4, actions(() => [{ TypeText: { Regexp: "[a-z]{1,3}" } }])],
  [2, actions(() => [key("\x7f"), key("\x15")])],
  [3, actions(() => [key("\x1b[B"), key("\x1b[A")])],
  [3, actions(() => [key(ESC), key("\x07")])],
  [3, actions(() => SAFE_MX.map((c) => key("\x15" + c + "\r")))],
]).when(() => v().mx);

export const inPick = weighted([
  [3, actions(() => [key("\x1b[B"), key("\x1b[A")])],
  [2, actions(() => [key("\r")])],
  [2, actions(() => [key(ESC)])],
]).when(() => v().minibuffer && !v().mx);
