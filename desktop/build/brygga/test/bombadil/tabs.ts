import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const AS = "\x1b ";
const MAX = 5;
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

let model: (string | null)[] = [];
let active = -1;
let started = false;
let lastPrompt = false;
let pendingName: number | null = null;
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

export const numbersDense = always(() => v().tabs.every((t, i) => t.n === i + 1));
export const oneFocusedTab = always(() => v().tabs.length === 0 || v().tabs.filter((t) => t.active).length === 1);
export const barFollowsTheModel = always(
  now(() => v().started && !v().matches && !v().minibuffer && !v().prefix).implies(eventually(() => v().matches).within(SETTLE, "seconds")));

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
  [2, actions(() => [key(AS + "t2")]).when(() => v().model.length >= 3)],
]).when(() => settled() && (scenario(v().scenario) === null
  || (scenario(v().scenario) === "tH" && v().active <= 1)
  || (scenario(v().scenario) === "tn" && v().model.length >= MAX)));

export const inRename = weighted([
  [1, actions(() => NAMES.map((nm) => key(nm + "\r")))],
]).when(() => v().prompt);

// Bombadil requires an action; a same-size resize is a no-op while waiting.
export const waiting = weighted([
  [1, actions(() => [{ Resize: { columns: 110, rows: 30 } }])],
]).when(() => !settled() && !v().minibuffer && !v().prefix);

export const stuck = weighted([
  [1, actions(() => [key("\x1b"), key("\x07")])],
]).when(() => (v().minibuffer || v().prefix) && !v().prompt);
