import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const ESC = "\x1b";

type View = {
  full: string;
  lines: string[];
  echo: string;
  status: string;
  hasMap: boolean;
  hasNeedsYou: boolean;
  hasRunning: boolean;
  hasGoalView: boolean;
  hasPlanView: boolean;
  hasReviewDiff: boolean;
  hasQuestionGateBloat: boolean;
  hasRawKeyword: boolean;
  hasRawTmpPath: boolean;
  cursorRow: number;
  cursorCol: number;
};

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const full = lines.join("\n");
  const echo = (lines[n - 1] ?? "").trim();
  const status = (lines[n - 2] ?? "").trim();
  const hasMap = /\bMAP\b/.test(full) && /Desk /.test(full);
  const hasNeedsYou = /\bNEEDS YOU\b/.test(full);
  const hasRunning = /\bRUNNING\b/.test(full) || /Nothing needs you/.test(full);
  const hasGoalView = /\bDone when\b/.test(full) && /\bNOW\b/.test(full) && /\bLOG\b/.test(full);
  const hasPlanView = /\bPlan P\d+\b/i.test(full) && /accept & start/.test(full);
  const hasReviewDiff = /\+\d+ −\d+/.test(full) && /check ✓/.test(full);
  // Anti-bloat invariant: unrun "check ? verify ? review ?" must never appear next to a question ask.
  const hasQuestionGateBloat = /Which draft wins[\s\S]{0,160}check \?.*verify \?/.test(full);
  const hasRawKeyword = /:five-hour\b/.test(full);
  const hasRawTmpPath = /active Workers share \/tmp\//.test(full);
  return {
    full,
    lines,
    echo,
    status,
    hasMap,
    hasNeedsYou,
    hasRunning,
    hasGoalView,
    hasPlanView,
    hasReviewDiff,
    hasQuestionGateBloat,
    hasRawKeyword,
    hasRawTmpPath,
    cursorRow: s.cursor.position.row,
    cursorCol: s.cursor.position.col,
  };
});

const v = () => view.current as View;

// --- Safety invariants (must hold on EVERY single terminal frame) ---

export const noTernErrors = always(() => !/^(error: |hook |timer |no command )/.test(v().echo));

export const noJumpInInbox = always(() => !/^char \d:/.test(v().echo));

export const noQuestionGateBloat = always(() => !v().hasQuestionGateBloat);

export const noRawLimitKeywords = always(() => !v().hasRawKeyword);

export const noRawTempPathsInStewardship = always(() => !v().hasRawTmpPath);

// --- Liveness / reachability invariants ---

export const threeColumnsRender = eventually(() => v().hasMap && v().hasNeedsYou && v().hasRunning).within(20, "seconds");

export const reachesGoalView = eventually(() => v().hasGoalView).within(45, "seconds");

export const reachesPlanView = eventually(() => v().hasPlanView).within(45, "seconds");

export const reachesReviewWithDiffStat = eventually(() => v().hasReviewDiff).within(45, "seconds");

// --- Actions (drive 3-column Agent Page across MAP, QUEUE, DETAIL, Goal, Plan, Help) ---

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]?]/g, (c) => "\\" + c) } });

export const navigate = weighted([
  [8, actions(() => [key("j"), key("k")])],
  [4, actions(() => [key("h"), key("l")])],
  [3, actions(() => [key("go")])],
  [2, actions(() => [key("1"), key("2"), key(".")])],
  [2, actions(() => [key("]t"), key("[t")])],
  [1, actions(() => [key("gr"), key("\t")])],
  [1, actions(() => [key("u")])],
]).when(() => !/INSERT/.test(v().status));

export const leaveInsert = actions(() => [key(ESC)]).when(() => /INSERT/.test(v().status));
