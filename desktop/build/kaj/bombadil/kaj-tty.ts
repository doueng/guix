import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type Reach = Record<string, number>;

type View = {
  head: string;
  bad: string[];
  reach: Reach;
  act: string;
};

function parseNum(line: string, key: string): number {
  const m = line.match(new RegExp(`\\b${key}=(\\d+)`));
  return m ? parseInt(m[1], 10) : 0;
}

const view = extract((s): View => {
  const lines: string[] = [];
  for (let i = 0; i < s.grid.size.rows; i++) lines.push(s.grid.rowText(i));
  const head = lines.find((l) => /^(KAJ|SEGEL) /.test(l)) ?? "";
  const bad = lines.filter((l) => /^BAD /.test(l)).map((l) => l.slice(4));
  const rline = lines.find((l) => /^REACH /.test(l)) ?? "";
  const act = lines.find((l) => /^ACT /.test(l)) ?? "";
  return {
    head,
    bad,
    act,
    reach: Object.fromEntries(
      ["tabs", "switch", "tab1", "paste", "scroll", "inbox", "reload", "restart", "pair", "nav", "select", "hints"].map(
        (k) => [k, parseNum(rline, k)],
      ),
    ),
  };
});

const v = () => view.current as View;
const has = (kind: string) => v().bad.some((b) => b.startsWith(`"${kind}"`));
const started = () => /^KAJ UP/.test(v().head);

// Safety properties (always)
export const kajStaysUp = always(() => !/^KAJ DOWN/.test(v().head));
export const segelStaysUp = always(() => !/^SEGEL DOWN/.test(v().head));
export const kajAnswers = always(() => !/^KAJ HUNG/.test(v().head));
export const segelAnswers = always(() => !/^SEGEL HUNG/.test(v().head));

export const noTabBlueLeak = always(() => !has("tab-blue-leak"));
export const noTabReversal = always(() => !has("tab-reversal"));
export const noUiDesync = always(() => !has("ui-desync"));
export const noPartialDamageMismatch = always(() => !has("damage-mismatch"));
export const noBlankPane = always(() => !has("blank-pane"));
export const pasteIsAtomicBracketed = always(() => !has("paste-failed") && !has("paste-not-bracketed") && !has("paste-corrupted"));
export const scrollNotOversensitive = always(() => !has("scroll-oversensitive"));
export const scrollActuallyMoves = always(
  () => !has("scrollback-empty") && !has("scroll-did-not-move") && !has("scroll-did-not-return"),
);
export const varvInboxNeverStalls = always(() => !has("varv-inbox-stalled"));
export const varvInboxHasGlassPair = always(
  () => !has("varv-inbox-no-glass-pair") && !has("varv-inbox-pair-leak"),
);

// Bug classes that reached the desk: a reload or a segel restart loses no
// PTY, kaj reconnects to the restarted segel, a raised Tern pair tab keeps
// the list focused and j/k move in it, a pointer drag copies the row, and
// Cmd+Y's hints keep long URLs and thread ids whole.
export const noLostPtys = always(() => !has("pty-lost") && !has("reload-failed"));
// A pane kept its shell, but kaj showed no echo from it within 8 s.
export const panesShowOutput = always(() => !has("pane-output-held"));
export const kajReconnectsToSegel = always(() => !has("kaj-no-reconnect"));
export const pairFocusSurvivesRaise = always(() => !has("pair-focus-lost") && !has("pair-keys-elsewhere"));
export const dragSelectCopies = always(() => !has("select-clipboard"));
export const hintsKeepWholeTokens = always(() => !has("hint-truncated"));

const settles = (kind: string, secs: number) =>
  always(now(() => has(kind)).implies(eventually(() => !has(kind)).within(secs, "seconds")));
export const tabModelAgrees = settles("tab-mismatch", 3);

// Reach / liveness properties (every risky precondition must actually fire)
export const kajStarts = eventually(started).within(20, "seconds");
// One window for every class: reload, restart, pair and inbox actions take
// seconds, so a minute holds too few random actions to reach each class.
const judged = (k: string, n = 1) => eventually(() => (v().reach[k] ?? 0) >= n).within(120, "seconds");
export const reachesMultiTabs = judged("tabs", 3);
export const reachesTab1Jump = judged("tab1");
export const reachesPaste = judged("paste");
export const reachesScroll = judged("scroll");
export const reachesVarvInbox = judged("inbox");
export const reachesReload = judged("reload");
export const reachesSegelRestart = judged("restart");
export const reachesPairFocus = judged("pair");
export const reachesPairNav = judged("nav");
export const reachesDragSelect = judged("select");
export const reachesLongHints = judged("hints");

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]$^*+?(){}|\\]/g, (c) => "\\" + c) } });
const keys = (ks: string) => actions(() => [...ks].map(key));

export const drive = weighted([
  [4, keys("n")],
  [2, keys("d")],
  [6, keys("1234")],
  [3, keys("hl")],
  [3, keys("p")],
  [3, keys("s")],
  [2, keys("i")],
  [1, keys(".")],
  [2, keys("r")],
  [2, keys("R")],
  [2, keys("f")],
  [2, keys("m")],
  [2, keys("y")],
]).when(started);
