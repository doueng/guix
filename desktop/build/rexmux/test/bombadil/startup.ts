import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const ESC = "\x1b";
const AS = "\x1b ";
const STARTUP = ["shell", "varv", "jjui"];
const PROGRAM: Record<string, string> = { varv: "varv inbox", jjui: "jjui" };
const ALPHABET = "asdfqwerzxcvjklmiuopghtybn";

type View = {
  labels: string[];
  active: string | null;
  text: string;
  last: string;
  hints: number;
  wasHints: number;
  key: string | null;
  allSeen: boolean;
  commandsLoading: boolean;
};

function appeared(labels: string[]): boolean {
  return labels.length === STARTUP.length && (labels[0] === "shell" || labels[0] === "~") &&
    labels.slice(1).join(",") === STARTUP.slice(1).join(",");
}

function stays(labels: string[]): boolean {
  return labels.length === STARTUP.length && labels.every((l, i) => l === STARTUP[i] || l === "~");
}

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

let lastHints = 0;
let allSeen = false;

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const bar = (lines[0] ?? "").split("│").slice(1).join("│");
  const tabs = [...bar.matchAll(/(\[)?(\d+) ([^\]\s]+)\]?/g)];
  const labels = tabs.map((m) => m[3]);
  const active = tabs.find((m) => m[1] === "[")?.[3] ?? null;
  const last = (lines[n - 1] ?? "").trimEnd();
  const hm = last.match(/^(\d+) hints: type one/);
  const hints = hm ? Number(hm[1]) : 0;
  if (appeared(labels)) allSeen = true;
  const v: View = {
    labels,
    active,
    text: lines.slice(1, n - 2).join("\n"),
    last,
    hints,
    wasHints: lastHints,
    key: typed(s.lastAction),
    allSeen,
    commandsLoading: /commands loading/.test(lines[n - 2] ?? ""),
  };
  lastHints = hints;
  return v;
});

const v = () => view.current as View;

export const startupTabsAppear = eventually(() => appeared(v().labels)).within(30, "seconds");

export const startupTabsStay = always(() => !v().allSeen || stays(v().labels));

const runs = (tab: string) => () => v().active !== tab || v().hints > 0 || v().text.includes("STUB " + PROGRAM[tab]);
export const varvRunsTheInbox = always(now(() => v().active === "varv").implies(eventually(runs("varv")).within(20, "seconds")));
export const jjuiRunsJjui = always(now(() => v().active === "jjui").implies(eventually(runs("jjui")).within(20, "seconds")));

export const tinyFingersLabelsTargets = always(
  now(() => v().key === AS + "sl" && v().wasHints === 0 && /https:\/\/example\.com\/\S+/.test(v().text))
    .implies(eventually(() => v().hints > 0).within(3, "seconds")));

const picked = (k: string | null) => k !== null && k.length === 1 && ALPHABET.indexOf(k.toLowerCase()) >= 0 &&
  ALPHABET.indexOf(k.toLowerCase()) < v().wasHints && v().wasHints <= ALPHABET.length;
export const aLabelCopies = always(
  now(() => v().wasHints > 0 && picked(v().key) && v().key === v().key!.toLowerCase())
    .implies(() => v().hints === 0 && v().last.startsWith("Copied: ")));
export const shiftLabelPastes = always(
  now(() => v().wasHints > 0 && picked(v().key) && v().key !== v().key!.toLowerCase())
    .implies(() => v().hints === 0 && v().last.startsWith("Pasted: ")));

export const escapeLeavesTinyFingers = always(() => !(v().wasHints > 0 && v().key === ESC) || v().hints === 0);

export const commandsStayLoaded = always(() => !v().commandsLoading);

export const noTypedExecLine = always(() => !/exec \S*(bash|skal) -l/.test(v().text));

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]()?*+|^$\\]/g, (c) => "\\" + c) } });

export const normal = weighted([
  [4, actions(() => [key(AS + "t1"), key(AS + "t2"), key(AS + "t3")])],
  [2, actions(() => [key(AS + "tl"), key(AS + "th")])],
  [4, actions(() => [key(AS + "sl")])],
]).when(() => v().hints === 0);

export const inHints = weighted([
  [4, actions(() => [...ALPHABET.slice(0, Math.min(v().hints, ALPHABET.length))].map((c) => key(c)))],
  [2, actions(() => [...ALPHABET.slice(0, Math.min(v().hints, ALPHABET.length))].map((c) => key(c.toUpperCase())))],
  [2, actions(() => [key(ESC), key("\x7f")])],
]).when(() => v().hints > 0);
