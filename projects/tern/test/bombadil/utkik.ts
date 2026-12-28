import { always, eventually } from "@antithesishq/bombadil";
import { actions, extract, weighted } from "@antithesishq/bombadil/terminal";

type View = {
  lines: string[];
  drawn: boolean;
  overviewPinned: boolean;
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
  // Bottom pane (*utkik overview*, fixed ~13 rows) ALWAYS stays visible in the lower region!
  const ovIdx = lines.findIndex((l) => /Super-Agent Desk/.test(l));
  const overviewPinned = ovIdx >= 0 && ovIdx >= Math.floor(n / 2) - 4;
  const chatLines = ovIdx > 0 ? lines.slice(0, ovIdx) : lines;
  const hasStatusBar = lines.some((l) => /\*utkik (overview|chat|write)\*/.test(l));
  const hasSyncSpamInChat = chatLines.some((l) => /Syncing external fleet sensors|Fleet synced:/.test(l));
  const echo = (lines[n - 1] ?? "").trim();
  const hasTernError = /^(error: |hook |timer |no command |utkik: )/.test(echo);
  return {
    lines,
    drawn: /Super-Agent Desk/.test(full),
    overviewPinned,
    hasStatusBar,
    hasSyncSpamInChat,
    hasTernError,
    echo,
  };
});

const v = () => view.current as View;

// Liveness: the 2-pane Super-Agent Desk loads and renders
export const deskLoads = eventually(() => v().drawn).within(15, "seconds");

// Safety: Bottom Overview pane ALWAYS stays pinned — never scrolls away!
export const overviewAlwaysPinned = always(() => !v().drawn || v().overviewPinned);

// Safety: Pure minimal glass — no noisy bottom Vim status bars on any window
export const noBottomStatusBars = always(() => !v().drawn || !v().hasStatusBar);

// Safety: Operational signals (S sync, g m mode) never spam the Conversation pane
export const noOperationalSyncSpamInChat = always(() => !v().drawn || !v().hasSyncSpamInChat);

// Safety: Zero Tern runtime/hook/command errors under random interaction
export const noTernErrors = always(() => !v().hasTernError);

const key = (k: string) => ({ TypeText: { Regexp: k.replace(/[.\[\]]/g, (c) => "\\" + c) } });

export const interact = weighted([
  // Scroll top Conversation/Mission pane from Overview or Chat
  [4, actions(() => [key("\x1bj"), key("\x1bk")])],
  // Switch focus between Bottom Overview and Top Conversation
  [4, actions(() => [key("\x1bo"), key("o"), key("\t")])],
  // Navigate missions & gates, open mission, approve, return
  [4, actions(() => [key("j"), key("k"), key("n"), key("p")])],
  [3, actions(() => [key("\r"), key("A"), key("0"), key("q")])],
  // Silent sync, cycle mode, filter, refresh
  [2, actions(() => [key("S"), key("gm"), key("f"), key("gr")])],
]).when(() => v().drawn);
