// Mouse and touchpad promises on segel-native with real Chrome (T615),
// driven by pointer-tty.bb: raw touchpad evdev -> segel -> Chrome's DOM.
import { always, eventually } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type View = { head: string; bad: string[]; reach: Record<string, number> };

const view = extract((s): View => {
  const lines: string[] = [];
  for (let i = 0; i < s.grid.size.rows; i++) lines.push(s.grid.rowText(i));
  const head = lines.find((l) => /^PTR /.test(l)) ?? "";
  const bad = lines.filter((l) => /^BAD /.test(l)).map((l) => l.slice(4));
  const reach: Record<string, number> = {};
  for (const m of (lines.find((l) => /^REACH /.test(l)) ?? "").matchAll(/([\w-]+)=(\d+)/g)) reach[m[1]] = Number(m[2]);
  return { head, bad, reach };
});
const v = () => view.current as View;
const has = (kind: string) => v().bad.some((b) => b.startsWith(kind + " ") || b === kind);
const started = () => /^PTR UP chrome=true/.test(v().head);

export const segelStaysUp = always(() => !/^PTR (DOWN|HUNG)/.test(v().head));
export const chromeStarts = eventually(started).within(60, "seconds");

// A click lands on the pixel drawn under the pointer, windowed or fullscreen.
export const clickLandsOnTarget = always(() => !has("click-off"));
export const clicksArrive = always(() => !has("click-lost") && !has("target-missing") && !has("target-unstable"));
// Natural scrolling: the page follows the fingers.
export const naturalScroll = always(() => !has("scroll-direction"));
export const scrollArrives = always(() => !has("scroll-lost"));
// Two fingers, tapped or pressed, are a secondary click (macOS).
export const twoFingerTapIsSecondary = always(() => !has("right-tap-lost") && !has("right-tap-button"));
export const twoFingerClickIsSecondary = always(() => !has("right-click-lost") && !has("right-click-button"));
// Pinching out zooms in, pinching in zooms back out.
export const pinchZooms = always(() => !has("pinch-out-no-zoom") && !has("pinch-in-no-zoom"));
// A quick flick goes farther than a slow drag of the same finger path.
export const pointerAccelerates = always(() => !has("no-acceleration") && !has("glide-no-motion"));

// Reach: each promise above is judged, not skipped (a click in both modes,
// both scroll directions, tap and click, both pinch directions, a glide pair).
const judged = (k: string) => eventually(() => (v().reach[k] ?? 0) >= 1).within(170, "seconds");
export const reachesWindowedClick = judged("click-win");
export const reachesFullscreenClick = judged("click-fs");
export const reachesScrollUp = judged("scroll-up");
export const reachesScrollDown = judged("scroll-down");
export const reachesTwoFingerTap = judged("tap");
export const reachesTwoFingerClick = judged("rclick");
export const reachesPinchOut = judged("pinch-out");
export const reachesPinchIn = judged("pinch-in");
export const reachesGlides = judged("accel");
export const fullscreenResizes = always(() => !has("fullscreen-no-resize"));

const key = (k: string) => ({ TypeText: { Regexp: k } });
const keys = (ks: string) => actions(() => [...ks].map(key));

export const drive = weighted([
  [6, keys("c")],
  [2, keys("f")],
  [3, keys("sS")],
  [2, keys("rR")],
  [2, keys("pP")],
  [1, keys("a")],
  [2, keys("m")],
]).when(started);

// Chrome takes a while to map its window: wait for it.
export const boot = actions(() => [key("\\.")]).when(() => !started()); // "." is unbound: wait a step
