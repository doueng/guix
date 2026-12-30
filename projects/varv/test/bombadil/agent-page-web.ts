import { always, eventually } from "@antithesishq/bombadil";
import { actions, extract, registerCustomAction, weighted } from "@antithesishq/bombadil/browser";
import { back, scroll, waitOnce } from "@antithesishq/bombadil/browser/defaults/actions";

type Facts = {
  ready: boolean;
  isPhone: boolean;
  docOverflow: number;
  headerOverlapsChips: boolean;
  crushedCards: string[];
  illegibleButtons: string[];
  smallTouchTargets: string[];
  questionGateBloat: boolean;
  rawLimitKeyword: boolean;
  hasNeedsYouCards: boolean;
  hasGoalsView: boolean;
  hasDetailView: boolean;
  hasOpenPlanPreview: boolean;
  hasHelpModal: boolean;
  duplicateNeedsYou: string[];
  duplicateSendBtns: boolean;
  jsErrors: string[];
};

const facts = extract((s): Facts => {
  const d = s.document;
  const w = s.window as any;
  if (!w.__apErrInstalled) {
    w.__apErrInstalled = true;
    w.__apErrors = [];
    w.addEventListener("error", (e: any) => w.__apErrors.push(String(e.message || e)));
    w.addEventListener("unhandledrejection", (e: any) => w.__apErrors.push(String(e.reason || e)));
  }
  const isPhone = w.innerWidth < 600;
  const list = d.querySelector(".list") as HTMLElement | null;
  const lh = d.querySelector(".lh") as HTMLElement | null;
  const chips = d.querySelector(".chips") as HTMLElement | null;
  const atTop = !list || list.scrollTop <= 1;
  const headerOverlapsChips = !!(atTop && lh && chips && lh.getBoundingClientRect().height > 0 && chips.getBoundingClientRect().height > 0 && lh.getBoundingClientRect().bottom > chips.getBoundingClientRect().top + 1.5);

  const crushedCards: string[] = [];
  for (const el of Array.from(d.querySelectorAll(".q-card .q-title")) as HTMLElement[]) {
    const r = el.getBoundingClientRect();
    if (r.height > 0 && r.width < 200) crushedCards.push(`${el.textContent?.slice(0, 30)} (${Math.round(r.width)}px)`);
  }

  const illegibleButtons: string[] = [];
  const smallTouchTargets: string[] = [];
  for (const el of Array.from(d.querySelectorAll(".q-btn.primary")) as HTMLElement[]) {
    const r = el.getBoundingClientRect();
    if (r.width <= 0 || r.height <= 0) continue;
    const cs = w.getComputedStyle(el);
    if (cs.color === cs.backgroundColor) illegibleButtons.push(el.textContent || "btn");
    if (isPhone && cs.color !== "rgb(255, 255, 255)") illegibleButtons.push(`${el.textContent} color=${cs.color}`);
    if (isPhone && r.height < 43.5) smallTouchTargets.push(`${el.textContent} ${Math.round(r.height)}px`);
  }

  let questionGateBloat = false;
  for (const el of Array.from(d.querySelectorAll(".needs-you .q-ask")) as HTMLElement[]) {
    const g = el.querySelector(".g")?.textContent?.trim();
    const meta = el.querySelector(".q-meta")?.textContent || "";
    if (g === "?" && /gates:|check \?/.test(meta)) questionGateBloat = true;
  }

  const nyHrefs = new Set(
    Array.from(d.querySelectorAll(".needs-you a[href^='#T']"))
      .map((a) => a.getAttribute("href"))
      .filter(Boolean) as string[],
  );
  const lowerHrefs = Array.from(d.querySelectorAll(".list > div:not(.needs-you) a.row[href^='#T']"))
    .map((a) => a.getAttribute("href"))
    .filter(Boolean) as string[];
  const duplicateNeedsYou = lowerHrefs.filter((h) => nyHrefs.has(h));
  const detailSendLabels = Array.from(d.querySelectorAll(".detail button.send")).map((b) => b.textContent?.trim() || "");
  const duplicateSendBtns = detailSendLabels.filter((t) => t === "Send").length > 1;

  const bodyText = d.body?.textContent || "";
  return {
    ready: !!(d.querySelector(".list") || d.querySelector(".detail")),
    isPhone,
    docOverflow: d.documentElement.scrollWidth - w.innerWidth,
    headerOverlapsChips,
    crushedCards,
    illegibleButtons,
    smallTouchTargets,
    questionGateBloat,
    rawLimitKeyword: /:five-hour\b/.test(bodyText),
    hasNeedsYouCards: d.querySelectorAll(".needs-you .q-card, .needs-you .q-ask").length > 0,
    hasGoalsView: d.querySelectorAll(".q-goal-card").length > 0,
    hasDetailView: !!d.querySelector(".detail .ask"),
    hasOpenPlanPreview: !!d.querySelector(".q-plan-items[open]"),
    hasHelpModal: !!d.querySelector(".help-modal"),
    duplicateNeedsYou,
    duplicateSendBtns,
    jsErrors: Array.isArray(w.__apErrors) ? w.__apErrors.slice(0, 5) : [],
  };
});

const f = () => facts.current as Facts;

// --- Safety invariants (must hold on EVERY DOM state) ---

export const noHorizontalOverflow = always(() => !f().ready || f().docOverflow <= 1);

export const headerNeverClipsChips = always(() => !f().headerOverlapsChips);

export const cardsNeverCrushed = always(() => f().crushedCards.length === 0);

export const primaryButtonsLegible = always(() => f().illegibleButtons.length === 0);

export const phoneButtonsThumbSized = always(() => f().smallTouchTargets.length === 0);

export const noQuestionGateBloat = always(() => !f().questionGateBloat);

export const noRawLimitKeywords = always(() => !f().rawLimitKeyword);

export const noDuplicateNeedsYouThreads = always(() => f().duplicateNeedsYou.length === 0);

export const noAmbiguousSendButtons = always(() => !f().duplicateSendBtns);

export const noUncaughtJsErrors = always(() => f().jsErrors.length === 0);

// --- Liveness / reachability invariants ---

export const reachesInboxQueue = eventually(() => f().hasNeedsYouCards).within(20, "seconds");

export const reachesGoalsTab = eventually(() => f().hasGoalsView).within(40, "seconds");

export const reachesDetailView = eventually(() => f().hasDetailView).within(40, "seconds");

export const reachesPlanPreview = eventually(() => f().hasOpenPlanPreview).within(45, "seconds");

export const reachesHelpPopup = eventually(() => f().hasHelpModal).within(12, "seconds");

// --- Actions (click chips, expand plan preview, open rows, go back, scroll) ---

const clickChip = registerCustomAction("clickChip", async (d, _w, label: string) => {
  const el = Array.from(d.querySelectorAll(".chip")).find((b) => b.textContent?.trim() === label) as HTMLElement | undefined;
  el?.click();
});

const togglePlanPreview = registerCustomAction("togglePlanPreview", async (d) => {
  (d.querySelector(".q-plan-items summary") as HTMLElement | null)?.click();
});

const openAskRow = registerCustomAction("openAskRow", async (d, _w, idx: number) => {
  const rows = Array.from(d.querySelectorAll(".needs-you .q-ask, .q-wave-item[href], .row[href]")) as HTMLElement[];
  if (rows.length > 0) rows[idx % rows.length].click();
});

const goBackInbox = registerCustomAction("goBackInbox", async (d) => {
  (d.querySelector(".detail .back") as HTMLElement | null)?.click();
});

const pressHelpKey = registerCustomAction("pressHelpKey", async (d, w, key: string) => {
  (d.activeElement as HTMLElement | null)?.blur?.();
  const Ev = (w as any).KeyboardEvent;
  d.dispatchEvent(new Ev("keydown", { key, bubbles: true, cancelable: true }));
});

const clickHelpBackdrop = registerCustomAction("clickHelpBackdrop", async (d) => {
  (d.querySelector(".help-scrim") as HTMLElement | null)?.click();
});

const clickHelpBtn = registerCustomAction("clickHelpBtn", async (d) => {
  (d.querySelector(".help-btn") as HTMLElement | null)?.click();
});

export const explore = weighted([
  [4, actions(() => ["All", "Needs you", "Goals", "Backlog", "Archived"].map((c) => clickChip(c)))],
  [3, actions(() => [togglePlanPreview()])],
  [4, actions(() => [0, 1, 2].map((i) => openAskRow(i)))],
  [3, actions(() => [goBackInbox()])],
  [3, actions(() => (f().hasHelpModal ? [pressHelpKey("Escape"), pressHelpKey("q"), clickHelpBackdrop()] : [pressHelpKey("?"), clickHelpBtn()]))],
  [2, scroll],
  [1, back],
  [1, waitOnce],
]);
