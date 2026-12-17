import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type Reach = {
  tabs: number;
  sw: number;
  tab1: number;
  paste: number;
  scroll: number;
  inbox: number;
};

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
    reach: {
      tabs: parseNum(rline, "tabs"),
      sw: parseNum(rline, "switch"),
      tab1: parseNum(rline, "tab1"),
      paste: parseNum(rline, "paste"),
      scroll: parseNum(rline, "scroll"),
      inbox: parseNum(rline, "inbox"),
    },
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

const settles = (kind: string, secs: number) =>
  always(now(() => has(kind)).implies(eventually(() => !has(kind)).within(secs, "seconds")));
export const tabModelAgrees = settles("tab-mismatch", 3);

// Reach / liveness properties (every risky precondition must actually fire)
export const kajStarts = eventually(started).within(20, "seconds");
export const reachesMultiTabs = eventually(() => v().reach.tabs >= 3).within(60, "seconds");
export const reachesTab1Jump = eventually(() => v().reach.tab1 >= 1).within(60, "seconds");
export const reachesPaste = eventually(() => v().reach.paste >= 1).within(60, "seconds");
export const reachesScroll = eventually(() => v().reach.scroll >= 1).within(60, "seconds");
export const reachesVarvInbox = eventually(() => v().reach.inbox >= 1).within(60, "seconds");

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
]).when(started);
