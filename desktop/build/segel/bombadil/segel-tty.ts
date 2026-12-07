// Bombadil drives a headless segel through segel-tty.bb (T317): each key is one
// action on segel or its clients, and the screen shows what segel says after it,
// with a BAD line for each rule broken at that moment. The first line is
// SEGEL UP, SEGEL HUNG (segel ctl got no answer) or SEGEL DOWN (segel exited).
import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type View = { head: string; bad: string[]; act: string };

const view = extract((s): View => {
  const lines: string[] = [];
  for (let i = 0; i < s.grid.size.rows; i++) lines.push(s.grid.rowText(i));
  const head = lines.find((l) => /^SEGEL /.test(l)) ?? "";
  const bad = lines.filter((l) => /^BAD /.test(l)).map((l) => l.slice(4));
  const act = lines.find((l) => /^ACT /.test(l)) ?? "";
  return { head, bad, act };
});
const v = () => view.current as View;
const has = (kind: string) => v().bad.some((b) => b.startsWith(`"${kind}"`));
const started = () => v().head !== "";

// segel never exits or panics, and always answers segel ctl.
export const segelStaysUp = always(() => !/^SEGEL DOWN/.test(v().head));
export const segelAnswers = always(() => !/^SEGEL HUNG/.test(v().head));
export const segelStarts = eventually(() => /^SEGEL UP/.test(v().head)).within(20, "seconds");

// Frames keep coming: the frame count moves within 1.5 s.
export const framesKeepComing = always(() => !has("frames-stalled"));

// Rules that hold at every moment segel-tty looks.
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
// Only with segel-tty --strict (run.bb --strict): a key release segel kept the press of.
export const noStrayKeyRelease = always(() => !has("stray-release"));

// Rules that may lag an action by a moment, as configures and unmaps do.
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
  [5, keys("abdey")],
  [4, keys("Y")],
  [1, keys("ow\x1b")],
  [2, keys("rG")],
  [1, keys("R")],
  [1, keys(".")],
  // Outputs come and go only where segel has add-headless-output!, and real
  // clients start only when segel-tty has some (--real); else these do nothing.
  [1, keys("+-")],
  [1, keys("sS")],
]).when(started);
