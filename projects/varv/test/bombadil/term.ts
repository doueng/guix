// Properties of the phone's Term tab (T571) while Bombadil explores it at an
// iPhone's size (390x844), against a throwaway kaj daemon running bash
// (test/varv/term_bombadil.clj runs it: bb test:term-bombadil).
//
// The oracle for what the screen shows is kaj itself: /__probe/screen?pane=N
// is `kaj ctl read N`, kaj's own text of the pane, and the page's rows must
// come to match it after every command. The rest are layout promises a phone
// needs: nothing runs off sideways, the keys and the command line stay on
// screen, one cursor, the chosen tab is the pane shown, new output is in view.
import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, registerCustomAction, weighted } from "@antithesishq/bombadil/browser";
import { back, clicks, scroll, waitOnce } from "@antithesishq/bombadil/browser/defaults/actions";

type Box = { sw: number; cw: number; sh: number; ch: number; top: number };
type Last = { kind: string; text: string; pane: string | null; matched: boolean; atBottom: boolean;
  dom: string[]; truth: string[]; ms: number };
type Hist = { ok: boolean; n: number; page: string; kaj: string; ms: number };
type Facts = {
  ready: boolean; mode: string | null; screen: Box | null; docOverflow: number;
  controlsOff: string[]; small: string[]; cursors: number; pane: string | null; activeTab: string | null;
  rows: number; wrappedRows: number; fontPx: number | null; fontLabel: number | null;
  status: string; last: Last | null; hist: Hist | null;
  joinedLines: number; historyLines: number;
};

const facts = extract((s): Facts => {
  const d = s.document;
  const w = s.window as any;
  const term = d.querySelector(".kaj-term");
  const scr = d.querySelector(".kaj-screen") as HTMLElement | null;
  const off: string[] = [];
  for (const el of Array.from(d.querySelectorAll(".kaj-keys button, .kaj-cmdbar .send, .kaj-cmd-input"))) {
    const r = (el as HTMLElement).getBoundingClientRect();
    if (r.left < 0 || r.right > w.innerWidth + 1 || r.top < 0 || r.bottom > w.innerHeight + 1) off.push((el as HTMLElement).textContent || el.className);
  }
  const small: string[] = [];
  for (const el of Array.from(d.querySelectorAll(".kaj-term button, .kaj-term input:not(.kaj-kbd-sink), .dock > *"))) {
    const r = (el as HTMLElement).getBoundingClientRect();
    if (r.width > 0 && (r.width < 43.5 || r.height < 43.5)) small.push(((el as HTMLElement).textContent || el.className) + " " + r.width + "x" + r.height);
  }
  const rows = scr ? Array.from(scr.querySelectorAll(".kaj-row")) as HTMLElement[] : [];
  const lineH = scr ? parseFloat(w.getComputedStyle(scr).fontSize) * 1.3 : 0;
  const label = d.querySelector(".kaj-font")?.textContent || "";
  return {
    ready: !!term,
    mode: scr ? (scr.classList.contains("wrap") ? "wrap" : "cols") : null,
    screen: scr ? { sw: scr.scrollWidth, cw: scr.clientWidth, sh: scr.scrollHeight, ch: scr.clientHeight, top: scr.scrollTop } : null,
    docOverflow: d.documentElement.scrollWidth - w.innerWidth,
    controlsOff: term ? off : [],
    small: term ? small : [],
    cursors: d.querySelectorAll(".kaj-cursor").length,
    pane: scr?.getAttribute("data-pane") ?? null,
    activeTab: d.querySelector(".kaj-tabs .chip.on")?.getAttribute("data-pane") ?? null,
    rows: rows.length,
    wrappedRows: rows.filter((r) => r.getBoundingClientRect().height > lineH * 1.5).length,
    fontPx: scr ? parseFloat(w.getComputedStyle(scr).fontSize) : null,
    fontLabel: label ? parseFloat(label) : null,
    status: d.querySelector(".kaj-status")?.textContent || "",
    last: (w.__termProbe?.last ?? null) as Last | null,
    hist: (w.__termHist ?? null) as Hist | null,
    joinedLines: scr ? Array.from(scr.querySelectorAll(".kaj-line")).filter((l) => l.querySelectorAll(".kaj-row").length > 1).length : 0,
    historyLines: scr ? scr.querySelectorAll(".kaj-hline").length : 0,
  };
});
const f = () => facts.current as Facts;

// ---- the screen is the pane -------------------------------------------------

/** After a command, the rows the page shows come to be the rows kaj reads off
 *  the pane (trailing blanks aside), within the action's 4 s. */
export const screenMatchesPane = always(() => {
  const l = f().last;
  return !l || l.matched;
});

/** New output is in view: after a command the screen is scrolled to its end. */
export const followsOutput = always(() => {
  const l = f().last;
  return !l || l.kind !== "command" || l.atBottom;
});

/** The tab marked as chosen is the pane on screen, soon after any switch or close. */
const tabOff = () => f().activeTab !== null && f().pane !== null && f().activeTab !== f().pane;
export const chosenTabIsShown = always(now(tabOff).implies(eventually(() => !tabOff()).within(3, "seconds")));

/** At most one cursor. */
export const oneCursor = always(() => f().cursors <= 1);

/** The history above the screen is kaj's own scrollback: its text, spaces
 *  aside (the phone re-wraps lines), is one stretch of what `kaj ctl read`
 *  gives with the pane's scrollback. */
export const historyIsKajScrollback = always(() => {
  const h = f().hist;
  return !h || h.ok;
});

// ---- it fits a phone ---------------------------------------------------------

/** The page never scrolls sideways. */
export const pageNeverSideways = always(() => !f().ready || f().docOverflow <= 1);

/** With Wrap on, no row runs past the screen's width. */
export const wrapFitsWidth = always(() => {
  const x = f();
  return !x.screen || x.mode !== "wrap" || x.screen.sw <= x.screen.cw + 1;
});

/** Every key, the command line and Send are fully on screen. */
export const controlsOnScreen = always(() => f().controlsOff.length === 0);

/** Every control is a thumb's size, 44 px each way, in the drawers and the
 *  View sheet too. */
export const controlsThumbSized = always(() => f().small.length === 0);

/** Whatever is open, the terminal keeps some room. */
export const screenKeepsRoom = always(() => !f().screen || f().screen!.ch >= 72);

/** The screen's font is the size the A-/A+ label says. */
export const fontAsLabelled = always(() => {
  const x = f();
  return x.fontPx === null || x.fontLabel === null || x.fontPx === x.fontLabel;
});

// ---- reach: the states the promises are about happen ------------------------

export const reachesMatchedScreen = eventually(() => {
  const l = f().last;
  return !!l && l.matched && l.truth.length > 3;
}).within(60, "seconds");

export const reachesWrappedRow = eventually(() => f().mode === "wrap" && f().wrappedRows > 0).within(60, "seconds");

export const reachesColumnsMode = eventually(() => f().mode === "cols").within(90, "seconds");

export const reachesHistory = eventually(() => {
  const h = f().hist;
  return !!h && h.ok && h.n > 20;
}).within(60, "seconds");

/** A row longer than the pane reads as one line, wrapped at the phone's width. */
export const reachesJoinedLine = eventually(() => f().mode === "wrap" && f().joinedLines > 0).within(60, "seconds");

// ---- actions -------------------------------------------------------------------

const settle = (ms: number) => new Promise((ok) => setTimeout(ok, ms));
const trimRows = (rows: string[]) => {
  const out = rows.map((r) => r.replace(/\s+$/, ""));
  while (out.length && out[out.length - 1] === "") out.pop();
  return out;
};

async function compare(d: Document, w: any, kind: string, text: string) {
  const t0 = Date.now();
  let dom: string[] = [], truth: string[] = [], matched = false, pane: string | null = null;
  while (Date.now() - t0 < 4000) {
    await settle(150);
    const scr = d.querySelector(".kaj-screen");
    if (!scr) { matched = true; break; }
    pane = scr.getAttribute("data-pane");
    dom = trimRows(Array.from(scr.querySelectorAll(".kaj-row")).map((r) => r.textContent || ""));
    const raw = await (await fetch(`/__probe/screen?pane=${pane}`, { cache: "no-store" })).text();
    // A closed pane: kaj has no screen for it to compare with.
    if (raw.startsWith("{")) { matched = true; truth = []; break; }
    truth = trimRows(raw.replace(/\n$/, "").split("\n"));
    if (dom.length === truth.length && dom.every((r, i) => r === truth[i])) { matched = true; break; }
  }
  await settle(100);
  const scr = d.querySelector(".kaj-screen") as HTMLElement | null;
  const atBottom = !scr || scr.scrollHeight - scr.scrollTop - scr.clientHeight < 24;
  w.__termProbe = { last: { kind, text, pane, matched, atBottom, dom, truth, ms: Date.now() - t0 } };
}

// Type a command into the command line and send it, then compare with kaj.
const command = registerCustomAction("command", async (d, window, text: string) => {
  const w = window as any;
  const input = d.querySelector(".kaj-cmd-input") as HTMLInputElement | null;
  if (!input) return;
  const setter = Object.getOwnPropertyDescriptor(w.HTMLInputElement.prototype, "value")!.set!;
  setter.call(input, text);
  input.dispatchEvent(new w.Event("input", { bubbles: true }));
  await settle(30);
  (d.querySelector(".kaj-cmdbar .send") as HTMLElement | null)?.click();
  await compare(d, w, "command", text);
});

// Just look: the screen, as it is now, against kaj.
const check = registerCustomAction("check", async (d, window) => {
  await compare(d, window as any, "check", "");
});

// Scroll the screen to its top, which brings in kaj's scrollback, then check
// the history against kaj's own text of the pane with its scrollback.
const history = registerCustomAction("history", async (d, window) => {
  const w = window as any;
  const scr = d.querySelector(".kaj-screen") as HTMLElement | null;
  if (!scr) return;
  const t0 = Date.now();
  // Start from no history, so a snapshot from before a `clear` is not judged.
  (d.querySelector(".kaj-history-off") as HTMLElement | null)?.click();
  await settle(100);
  scr.scrollTop = 0;
  scr.dispatchEvent(new w.Event("scroll"));
  // A screen too short to scroll loads it from History's On instead.
  await settle(600);
  if (!d.querySelector(".kaj-history")) (d.querySelector(".kaj-history-on") as HTMLElement | null)?.click();
  let lines: string[] = [];
  while (Date.now() - t0 < 4000) {
    await settle(150);
    lines = Array.from(d.querySelectorAll(".kaj-history .kaj-hline")).map((l) => l.textContent || "");
    if (lines.length) break;
  }
  const pane = scr.getAttribute("data-pane");
  const raw = await (await fetch(`/__probe/screen?pane=${pane}&sb=10000`, { cache: "no-store" })).text();
  const squash = (s: string) => s.replace(/\s+/g, "");
  const page = squash(lines.join(""));
  const kaj = squash(raw);
  // A closed pane has no text to compare with.
  const ok = raw.startsWith("{") || kaj.includes(page);
  w.__termHist = { ok, n: lines.length, page: page.slice(-200), kaj: kaj.slice(-400), ms: Date.now() - t0 };
});

// Turn Wrap on or off, so both layouts meet every other action.
const toggleWrap = registerCustomAction("toggleWrap", async (d) => {
  (d.querySelector(".kaj-wrap:not(.on), .kaj-cols:not(.on)") as HTMLElement | null)?.click();
  await settle(200);
});

// The commands: plain, colored, a screenful that scrolls, a row longer than the
// pane, wide glyphs and emoji, tabs, clear, and an empty Enter.
const commands = [
  "echo hello",
  "printf '\\e[1;33mwarn\\e[0m \\e[44m blue bg \\e[0m \\e[4;31mred ul\\e[0m done\\n'",
  "seq 1 70",
  "printf '%0200d\\n' 1",
  "printf '日本語テキスト 😀 wide\\n'",
  "printf 'a\\tb\\tc\\n'",
  "ls --color=always /",
  "clear",
  "",
];

export const explore = weighted([
  [8, actions(() => commands.map((c) => command(c)))],
  [3, actions(() => [check()])],
  [2, actions(() => [history()])],
  [1, actions(() => [toggleWrap()])],
  [6, clicks],
  [1, scroll],
  [1, back],
  [1, waitOnce],
]);
