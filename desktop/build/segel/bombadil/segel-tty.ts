import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type View = { head: string; bad: string[]; act: string; reach: Record<string, number> };

const view = extract((s): View => {
  const lines: string[] = [];
  for (let i = 0; i < s.grid.size.rows; i++) lines.push(s.grid.rowText(i));
  const head = lines.find((l) => /^SEGEL /.test(l)) ?? "";
  const bad = lines.filter((l) => /^BAD /.test(l)).map((l) => l.slice(4));
  const act = lines.find((l) => /^ACT /.test(l)) ?? "";
  const reach: Record<string, number> = {};
  for (const m of (lines.find((l) => /^REACH /.test(l)) ?? "").matchAll(/([\w-]+)=(\d+)/g)) reach[m[1]] = Number(m[2]);
  return { head, bad, act, reach };
});
const v = () => view.current as View;
const has = (kind: string) => v().bad.some((b) => b.startsWith(`"${kind}"`));
const started = () => v().head !== "";

export const segelStaysUp = always(() => !/^SEGEL DOWN/.test(v().head));
export const segelAnswers = always(() => !/^SEGEL HUNG/.test(v().head));
export const segelStarts = eventually(() => /^SEGEL UP/.test(v().head)).within(20, "seconds");

export const framesKeepComing = always(() => !has("frames-stalled"));

export const focusExists = always(() => !has("focus-missing"));
export const noZeroSize = always(() => !has("zero-size"));
export const eachWindowInOneWorkspace = always(() => !has("ws-lost") && !has("ws-order") && !has("ws-ghost"));
export const onlyActiveWorkspaceShows = always(() => !has("visible-other-ws"));
export const layoutOnlyHasWindows = always(() => !has("layout-ghost"));
export const eachWindowLaidOutOnce = always(() => !has("layout-duplicate"));
export const moveLandsOnWorkspace = always(() => !has("move-failed"));
export const inputReachesFocused = always(() => !has("input-misrouted"));
export const noProtocolErrors = always(() => !has("protocol-error"));
export const noSegelErrors = always(() => !has("segel-error"));
export const noWallpaperCpuLeak = always(() => !has("wp-cpu-leak"));
export const noBufferFdLeak = always(() => !has("fd-leak"));
export const noStrayKeyRelease = always(() => !has("stray-release"));
export const buttonsComeUp = always(() => !has("button-stuck"));

// Layer-shell clients (slurp's picker, HUDs, bars): bug classes that reached
// the desk once already.
export const noClientCrashes = always(() => !has("client-crash"));
export const pointerEnterBeforeMotion = always(() => !has("motion-before-enter") && !has("layer-pointer-lost"));
export const overlayBlocksBackground = always(() => !has("overlay-leak") && !has("overlay-key-lost"));
export const layersGetConfigured = always(() => !has("layer-unconfigured"));
export const idleIsQuiet = always(() => !has("idle-repaint"));

// Reach: each new action was judged, not just sent.
const judged = (k: string) => eventually(() => (v().reach[k] ?? 0) >= 1).within(100, "seconds");
export const reachesOverlayLayer = judged("layer");
export const reachesTopHud = judged("hud");
export const reachesSlotReuse = judged("slot-reuse");
export const reachesOverlayKey = judged("overlay-key");
export const reachesOverlayPointer = judged("overlay-ptr");
export const reachesIdle = judged("idle");

const settles = (kind: string, secs: number) =>
  always(now(() => has(kind)).implies(eventually(() => !has(kind)).within(secs, "seconds")));
export const focusOnActiveWorkspace = settles("focus-other-ws", 2);
export const focusWhenWindowsShow = settles("focus-none", 2);
export const noWindowOffscreen = settles("offscreen", 2);
export const clientsGetWindows = settles("client-unmapped", 3);
export const deadClientsLeave = settles("window-leak", 3);
export const zigAndClojureAgree = settles("zig-clj-split", 2);
export const clientsGetLayoutSize = settles("size-mismatch", 3);
export const fullscreenAgrees = settles("fullscreen-mismatch", 3);
export const keyboardOnFocused = settles("keyboard-elsewhere", 2);
export const tilesAvoidExclusiveZones = settles("exclusive-overlap", 2);

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]$^*+?(){}|\\]/g, (c) => "\\" + c) } });
const keys = (ks: string) => actions(() => [...ks].map(key));

export const drive = weighted([
  [5, keys("n")],
  [2, keys("qXA")],
  [2, keys("x")],
  [4, keys("1234")],
  [3, keys("!@#$")],
  [4, keys("hjkl")],
  [2, keys("HJKL")],
  [3, keys("fFUm")],
  [2, keys("t")],
  [2, keys("pP")],
  [1, keys("gzT")],
  [3, keys("c")],
  [3, keys("i")],
  [5, keys("abdey")],
  [4, keys("Y")],
  [1, keys("ow\x1b")],
  [2, keys("rG")],
  [1, keys("R")],
  [1, keys(".")],
  [1, keys("+-")],
  [1, keys("sS")],
  [3, keys("vV")],
  [2, keys("Z")],
  [2, keys("O")],
  [1, keys("I")],
]).when(started);
