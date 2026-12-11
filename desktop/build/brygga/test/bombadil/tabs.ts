// Bombadil over the brygga client (snabb bombadil:tabs, W615): Rex's tabs
// as the person drives them, checked on the rendered tab bar against
// verify/quint/tabs.qnt's fixed module. The session starts with tabs a, b
// and c (labels given by hand, so the bar shows them). Keys are leader.edn's
// under Alt+Space: t n new, t d close, t l / t h next and previous, t N
// select, t H / t L move, t r rename.
//
// The spec keeps tabs.qnt's model of the bar in step with the keys it types
// and checks the bar against it. A tab key is typed only once the bar
// agrees with the model, so no key races the last one's round trip to Rex
// and a slow machine only makes the run slower. There are no time budgets:
// the one bound below is a liveness timeout, generous on purpose.
import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const AS = "\x1b ";
const MAX = 5;
// How long the bar may take to show a key's result. Not a performance
// budget (T436): a client that never catches up fails, a slow one passes.
const SETTLE = 20;
const NAMES = ["p", "q", "r", "s"];

type Tab = { n: number; name: string; active: boolean };
type View = {
  tabs: Tab[];
  prompt: boolean;
  prefix: boolean;
  minibuffer: boolean;
  matches: boolean;
  started: boolean;
  model: (string | null)[];
  active: number;
  history: string[];
  scenario: string[];
};

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

// tabs.qnt's fixed module over the bar: each tab's name given by hand (the
// fixture's a, b, c, or a rename), null for a tab the bar names after what
// runs in it, and the focused index. Taken from the first bar drawn.
let model: (string | null)[] = [];
let active = -1;
let started = false;
let lastPrompt = false;
let pendingName: number | null = null;
// The tab keys typed so far, newest last, for the close-open-move scenario,
// and where in them the scenario's t2 was typed (from three tabs or more).
const history: string[] = [];
let scenarioAt = -1;

function apply(k: string) {
  const n = model.length;
  if (k === "t2") scenarioAt = n >= 3 ? history.length : -1;
  if (k === "tn" && n < MAX) { model.push(null); active = model.length - 1; }
  else if (k === "td" && n > 1) { model.splice(active, 1); if (active >= model.length) active = model.length - 1; }
  else if (k === "tl") active = Math.min(active + 1, n - 1);
  else if (k === "th") active = Math.max(active - 1, 0);
  else if (/^t[1-9]$/.test(k)) { const d = parseInt(k[1], 10); active = d < 9 && d <= n ? d - 1 : n - 1; }
  else if (k === "tH" && active > 0) { [model[active - 1], model[active]] = [model[active], model[active - 1]]; active--; }
  else if (k === "tL" && active < n - 1) { [model[active + 1], model[active]] = [model[active], model[active + 1]]; active++; }
  else if (k === "tr") pendingName = active;
  else return;
  history.push(k);
}

function agrees(tabs: Tab[]): boolean {
  if (tabs.length !== model.length) return false;
  if (tabs.findIndex((t) => t.active) !== active) return false;
  return model.every((m, i) => m === null || tabs[i].name === m);
}

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const bar = (lines[0] ?? "").split("│").slice(1).join("│");
  const tabs = [...bar.matchAll(/(\[)?(\d+)(?: ([^\]\s]+))?\]?/g)]
    .map((m) => ({ n: parseInt(m[2], 10), name: m[3] ?? "", active: m[1] === "[" }));
  const last = (lines[n - 1] ?? "").trimEnd();
  const prompt = /^\S+ label \(string\):( |$)/.test(last);
  const prefix = /^alt\+space( \S+)*-$/.test(last);
  const minibuffer = s.cursor.position.row === n - 1 || prompt;
  const key = typed(s.lastAction);
  if (key !== null) {
    if (lastPrompt && key.endsWith("\r") && pendingName !== null) {
      model[pendingName] = key.slice(0, -1);
      pendingName = null;
    } else if (key.startsWith(AS)) apply(key.slice(AS.length));
  }
  // Start once the client's commands are in: a key before that is dropped.
  const status = lines[n - 2] ?? "";
  if (!started && tabs.length >= 3 && tabs.some((t) => t.active) && / agents \d/.test(status) && !/commands loading/.test(status)) {
    model = tabs.map((t) => (/^[abc]$/.test(t.name) ? t.name : null));
    active = tabs.findIndex((t) => t.active);
    started = true;
  }
  lastPrompt = prompt;
  return { tabs, prompt, prefix, minibuffer, matches: agrees(tabs), started, model: [...model], active, history: history.slice(-12),
    scenario: scenarioAt >= 0 ? history.slice(scenarioAt) : [] };
});

const v = () => view.current as View;

// numbersDense: the bar's numbers are 1..n in order.
export const numbersDense = always(() => v().tabs.every((t, i) => t.n === i + 1));
// focusValid: exactly one tab is focused while any are shown.
export const oneFocusedTab = always(() => v().tabs.length === 0 || v().tabs.filter((t) => t.active).length === 1);
// Every step of tabs.qnt (new, close and its neighbour, next, previous,
// select N with 9 the last, move, rename) shows on the bar as the model
// says: the same tabs in the same order, the same one focused.
export const barFollowsTheModel = always(
  now(() => v().started && !v().matches && !v().minibuffer && !v().prefix).implies(eventually(() => v().matches).within(SETTLE, "seconds")));

// o7509: close tab 2, open a new tab, move it left: once it is the second
// tab it shows as 2, focused, with the numbers 1..n.
const scenario = (h: string[]) => {
  if (h[0] !== "t2") return null;
  const rest = h.slice(1);
  if (rest.length === 0) return "td";
  if (rest[0] !== "td") return null;
  if (rest.length === 1) return "tn";
  if (rest[1] !== "tn" || !rest.slice(2).every((k) => k === "tH")) return null;
  return "tH";
};
export const theFreedSlotTakesNumberTwo = always(
  now(() => scenario(v().scenario) === "tH" && v().active === 1)
    .implies(eventually(() => v().tabs.length > 1 && v().tabs[1].active && v().tabs[1].n === 2
                         && v().tabs.every((t, i) => t.n === i + 1)).within(SETTLE, "seconds")));

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]()?*+|^$\\]/g, (c) => "\\" + c) } });
const settled = () => v().started && v().matches && !v().minibuffer && !v().prefix;

export const inScenario = weighted([
  [1, actions(() => [key(AS + scenario(v().scenario)!)])],
]).when(() => settled() && scenario(v().scenario) !== null
  && !(scenario(v().scenario) === "tH" && v().active <= 1)
  && !(scenario(v().scenario) === "tn" && v().model.length >= MAX));

export const normal = weighted([
  [2, actions(() => [key(AS + "tn")]).when(() => v().model.length < MAX)],
  [2, actions(() => [key(AS + "td")]).when(() => v().model.length > 1)],
  [2, actions(() => [key(AS + "tl"), key(AS + "th")])],
  [3, actions(() => ["1", "2", "3", "4", "5", "9"].map((d) => key(AS + "t" + d)))],
  [3, actions(() => [key(AS + "tH"), key(AS + "tL")])],
  [1, actions(() => [key(AS + "tr")])],
  // The scenario's start: tab 2 of three or more.
  [2, actions(() => [key(AS + "t2")]).when(() => v().model.length >= 3)],
]).when(() => settled() && (scenario(v().scenario) === null
  || (scenario(v().scenario) === "tH" && v().active <= 1)
  || (scenario(v().scenario) === "tn" && v().model.length >= MAX)));

export const inRename = weighted([
  [1, actions(() => NAMES.map((nm) => key(nm + "\r")))],
]).when(() => v().prompt);

// While the bar catches up (or before it is drawn), a resize to the same
// size: Bombadil needs an action, and this one touches nothing.
export const waiting = weighted([
  [1, actions(() => [{ Resize: { columns: 110, rows: 30 } }])],
]).when(() => !settled() && !v().minibuffer && !v().prefix);

export const stuck = weighted([
  [1, actions(() => [key("\x1b"), key("\x07")])],
]).when(() => (v().minibuffer || v().prefix) && !v().prompt);
