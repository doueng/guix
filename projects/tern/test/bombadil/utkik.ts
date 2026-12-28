import { always, eventually, now } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

const CN = "\x0e";
const ESC = "\x1b";

type View = {
  lines: string[];
  drawn: boolean;
  overviewPinned: boolean;
  hasConversationHeader: boolean;
  hasStatusBar: boolean;
  hasSyncSpamInChat: boolean;
  hasTernError: boolean;
  echo: string;
};

const view = extract((s): View => {
  const n = s.grid.size.rows;
  const lines: string[] = [];
  for (let i = 0; i < n; i++) lines.push(s.grid.rowText(i));
  const full = lines.join("\n");
  const overviewPinned = /Super-Agent Desk/.test(lines[0] ?? "") || /Super-Agent Desk/.test(lines[1] ?? "");
  const convIdx = lines.findIndex((l) => /^\s*Conversation\b/.test(l) || /^\s*(replay|agy|claude|varv)\s+M\d+\s+·/.test(l) || /Super-Agent Desk Keys/.test(l));
  const chatLines = convIdx >= 0 ? lines.slice(convIdx) : [];
  const hasStatusBar = lines.some((l) => /\*utkik (overview|chat|write)\*/.test(l));
  const hasSyncSpamInChat = chatLines.some((l) => /Syncing external fleet sensors|Fleet synced:/.test(l));
  const echo = (lines[n - 1] ?? "").trim();
  const hasTernError = /^(error: |hook |timer |no command |utkik: )/.test(echo);
  return {
    lines,
    drawn: /Super-Agent Desk/.test(full),
    overviewPinned,
    hasConversationHeader: convIdx >= 0,
    hasStatusBar,
    hasSyncSpamInChat,
    hasTernError,
    echo,
  };
});

const v = () => view.current as View;

// Liveness: the 3-window Super-Agent Desk loads and renders
export const deskLoads = eventually(() => v().drawn).within(15, "seconds");

// Safety: Window 1 (*utkik overview*) ALWAYS stays pinned at top — never scrolls away!
export const overviewAlwaysPinned = always(() => !v().drawn || v().overviewPinned);

// Safety: Pure minimal glass — no noisy bottom Vim status bars on any window
export const noBottomStatusBars = always(() => !v().drawn || !v().hasStatusBar);

// Safety: Operational signals (S sync, g m mode) never spam the Conversation pane
export const noOperationalSyncSpamInChat = always(() => !v().drawn || !v().hasSyncSpamInChat);

// Safety: Zero Tern runtime/hook/command errors under random interaction
export const noTernErrors = always(() => !v().hasTernError);

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]]/g, (c) => "\\" + c) } });

export const interact = weighted([
  // Type conversational questions or tasks in Vim input and send with C-n
  [3, actions(() => [key("iwhat is running?" + CN)])],
  [2, actions(() => [key("idesign then build shortcuts" + CN)])],
  [2, actions(() => [key("iexplain this mode observe log?" + CN)])],
  [2, actions(() => [key(ESC)])],
  // Scroll chat pane from any window without disturbing Overview
  [4, actions(() => [key("\x1bj"), key("\x1bk")])],
  // Cycle focus across Input -> Overview -> Chat
  [3, actions(() => [key("\x1bo"), key("o"), key("\t")])],
  // Navigate, open mission, approve gate, silent sync, cycle mode, return
  [3, actions(() => [key("j"), key("k"), key("n"), key("p")])],
  [2, actions(() => [key("\r"), key("A"), key("q")])],
  [2, actions(() => [key("S"), key("gm"), key("f"), key("gr")])],
]).when(() => v().drawn);
