import { always, eventually, next, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const ESC = "\x1b";
const MODES = ["NORMAL", "REC", "INSERT", "REPLACE", "VISUAL", "V-LINE", "V-BLOCK", "COMMAND"];

type View = { drawn: boolean; mode: string | null; hasPos: boolean; varvView: boolean; key: string | null; lines: string[]; line: number; col: number; dirty: boolean;
  bottom: string; jumping: boolean; escEndsVisualJump: boolean; afterMacro: boolean; prompt: boolean; readonly: boolean;
  jumpAsked: boolean; jumpOk: boolean; jumpMoved: boolean; wordTyped: string | null; jkOk: boolean; single: boolean };

const VISUALS = ["VISUAL", "V-LINE", "V-BLOCK"];

function typed(a: any): string | null {
  if (!a || !a.TypeText) return null;
  return typeof a.TypeText === "string" ? a.TypeText : (a.TypeText.text ?? null);
}

let drawn = false;
let prevJumping = false;
let prevMode: string | null = null;
let afterMacro = false;
let macroPlayed = false;
const PENDING = ["@a", "ds", "dS", "cs", "ys"];
let prev: View | null = null;
let settled: View | null = null;
let carried: string[] = [];
let asked: { from: View; keys: string[] } | null = null;
const folded = (s: View) => s.lines.some((l) => /\S \.\.\.\s*$/.test(l));
const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const named = (p: string) => MODES.includes(p.match(/^ ?([A-Z-]+) /)?.[1] ?? "");
  let status = (lines[n - 2] ?? "").split("│")[0];
  for (let r = n - 2; r >= 0; r--) {
    const p = lines[r].split("│").find(named);
    if (p !== undefined) { status = p; break; }
  }
  const m = status.match(/^ ?([A-Z-]+) /);
  const lc = status.match(/(\d+):(\d+)\s*$/);
  if (m) drawn = true;
  const mode = m && MODES.includes(m[1]) ? m[1] : null;
  const bottom = lines[n - 1] ?? "";
  const jumping = /^(char [12]|jump):/.test(bottom);
  const key = typed(s.lastAction);
  const escEndsVisualJump = key === ESC && prevJumping && VISUALS.includes(prevMode ?? "");
  prevJumping = jumping;
  prevMode = mode;
  if (key === "@a") macroPlayed = true;
  if (key !== null && PENDING.includes(key)) afterMacro = true;
  else if (key === ESC && !macroPlayed) afterMacro = false;
  const cur: View = {
    drawn,
    mode,
    key,
    lines,
    hasPos: lc !== null,
    varvView: mode === null && lines.some((l) => /● you\s+◐ working|\bNEEDS YOU\b|Nothing needs you|varv keys/.test(l)),
    line: lc ? parseInt(lc[1], 10) : 0,
    col: lc ? parseInt(lc[2], 10) : 0,
    dirty: / ●/.test(status),
    readonly: / \[RO\]/.test(status),
    bottom,
    jumping,
    escEndsVisualJump,
    afterMacro,
    prompt: lines.some((l) => /^\s*M-x /.test(l) || /^ \S.*_   \d+\/\d+\s*$/.test(l)) ||
      /^ [A-Z][\w -]*: /.test(lines[n - 3] ?? ""),
    jumpAsked: false,
    jumpMoved: false,
    jumpOk: true,
    wordTyped: null,
    jkOk: true,
    single: false,
  };
  const known = prev !== null && prev === settled && prev.single && carried.length === 0;
  cur.jumpMoved = carried.length === 0 && prev !== null && prev.single && prev.jumping && jumping &&
    (prev.line !== cur.line || prev.col !== cur.col);
  cur.jumpAsked = known && key === "s" && prev!.mode === "NORMAL" && !prev!.jumping && prev!.key !== "q" && !prev!.afterMacro && !prev!.prompt;
  cur.wordTyped = known && prev!.mode === "INSERT" && !cur.readonly && key !== null && /^[a-z]{3,6}$/.test(key) ? key : null;
  const changed = prev === null || prev.bottom !== bottom || prev.line !== cur.line || prev.col !== cur.col || prev.mode !== mode || prev.lines.join("\n") !== lines.join("\n");
  const unseen = carried.length;
  if (key !== null && !changed) carried.push(key);
  else if (key !== null) {
    const ks = [...carried, key];
    const a = settled;
    if (a && a.single && a.mode === "NORMAL" && !a.jumping && !a.afterMacro && !a.prompt && !folded(a) && ks.every((k) => k === "j" || k === "k"))
      cur.jkOk = !a.hasPos || !cur.hasPos || Math.abs(cur.line - a.line) <= ks.length;
    carried = [];
  }
  if (cur.jumpAsked) asked = { from: prev!, keys: [] };
  else if (asked && key !== null) asked.keys.push(key);
  if (asked && changed) {
    const ks = asked.keys;
    if (ks.length === 0) cur.jumpOk = bottom.startsWith("char 1:");
    else if (!ks.some((k) => /[\x00-\x1f\x7f]/.test(k)))
      cur.jumpOk = jumping || bottom.startsWith("zero candidates") ||
        (ks.join("").length >= 2 && (cur.line !== asked.from.line || cur.col !== asked.from.col));
    asked = null;
  }
  cur.single = changed && key !== null && unseen === 0;
  if (changed) settled = cur;
  prev = cur;
  return cur;
});
const v = () => view.current;

export const modeShown = always(() => !v().drawn || v().mode !== null || v().varvView);

export const escapeReachesNormal = always(
  now(() => v().key === ESC && v().single && !v().escEndsVisualJump).implies(eventually(() => v().mode === "NORMAL" || v().mode === "REC" || v().varvView).within(1, "seconds")));

export const escapeInVisualJumpKeepsVisual = always(
  now(() => v().escEndsVisualJump).implies(eventually(() => VISUALS.includes(v().mode ?? "") && !v().jumping).within(1, "seconds")));

export const jumpOnlyInNormalOrVisual = always(() => !v().jumping || ["NORMAL", "REC", ...VISUALS].includes(v().mode ?? ""));

export const jumpHoldsCursor = always(() => !v().jumpMoved);

export const jumpPrompts = always(() => v().jumpOk);

export const jkMoveOneLine = always(() => v().jkOk);

export const positionSane = always(() => !v().hasPos || (v().line >= 1 && v().col >= 1));

export const noCrash = always(() => !v().lines.some((l) => /panic|reached unreachable|Exception|integer overflow/.test(l)));

export const typedWordShows = always(() => {
  const w = v().wordTyped ?? "";
  return now(() => w !== "").implies(eventually(() => v().lines.some((l) => l.includes(w.slice(-2)))).within(1, "seconds"));
});

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]$^\\*+?(){}|]/g, (c) => "\\" + c) } });

export const inNormal = weighted([
  [8, actions(() => [key("h"), key("j"), key("k"), key("l"), key("w"), key("b"), key("e"), key("0"), key("$"), key("gg"), key("G")])],
  [3, actions(() => [key("x"), key("dd"), key("dw"), key("yyp"), key("J"), key("~"), key(">>"), key("3x"), key("2dd")])],
  [3, actions(() => [key("u"), key("\x12")])],
  [3, actions(() => [key("i"), key("a"), key("o"), key("O"), key("A"), key("cw"), key("R")])],
  [2, actions(() => [key("v"), key("V"), key("\x16")])],
  [1, actions(() => [key("qa"), key("q"), key("@a")])],
  [1, actions(() => [key(":")])],
  [1, actions(() => [key(ESC)])],
  [2, actions(() => [key("s"), key("S"), key("ds"), key("dS"), key("cs"), key("ys")])],
  [1, actions(() => [key(" tw"), key("gj"), key("gk"), key("5j")])],
]).when(() => (v().mode === "NORMAL" || v().mode === "REC") && !v().jumping);

export const inJumpChars = weighted([
  [6, actions(() => [key("(d"), key("de"), key("t/"), key("an"), key("e "), key("  "), key("re")])],
  [3, actions(() => [key("a"), key("e"), key("n"), key(" "), key("("), key("\r"), key("Z")])],
  [1, actions(() => [key(ESC)])],
]).when(() => /^char [12]:/.test(v().bottom));

export const inJumpLabels = weighted([
  [8, actions(() => [key("a"), key("s"), key("d"), key("f"), key("g"), key("h"), key("j"), key("k"), key("l")])],
  [1, actions(() => [key("x"), key("Z")])],
  [1, actions(() => [key(ESC)])],
]).when(() => v().bottom.startsWith("jump:"));

export const inInsert = weighted([
  [6, actions(() => [{ TypeText: { Regexp: "[a-z]{3,6}" } }])],
  [1, actions(() => [key(" "), key("\r"), key("\x7f"), key("(")])],
  [3, actions(() => [key(ESC)])],
]).when(() => v().mode === "INSERT" || v().mode === "REPLACE");

export const inVisual = weighted([
  [4, actions(() => [key("j"), key("k"), key("w"), key("l"), key("o")])],
  [2, actions(() => [key("d"), key("y"), key(">"), key("c"), key("~")])],
  [1, actions(() => [key("v"), key("V"), key("\x16")])],
  [2, actions(() => [key("s"), key("S")])],
  [2, actions(() => [key(ESC)])],
]).when(() => VISUALS.includes(v().mode ?? "") && !v().jumping);

export const inVarv = weighted([
  [3, actions(() => [key("q")])],
  [1, actions(() => [key(ESC)])],
]).when(() => v().varvView);

export const inCommand = weighted([
  [2, actions(() => [key("s/a/X/g\r"), key("sort\r"), key("noh\r")])],
  [1, actions(() => [key(ESC)])],
]).when(() => v().mode === "COMMAND");
