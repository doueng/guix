-- Rex's config (T234). make refresh links this file to ~/.config/rex/init.lua;
-- rex config reload applies a change, rex config check lists what is in force.
--
-- Program resume (OSC 7577): after the Rex server or the machine restarts, Rex
-- runs again the command a program in a pane reported, when a rule here trusts
-- it, in the pane's directory. Any other pane comes back as a shell there, and
-- ghostty-rex makes it cljsh. docs/ghostty-rex.html#resume has the whole story.

-- Pi, from desktop/pi/agent/extensions/rex-resume.ts: the same conversation,
-- or a new Pi before the conversation has a file.
rex.set("resume.trust.pi", {
  command = { "pi", "--session", rex.match.under("~/.pi/agent/sessions") },
})
rex.set("resume.trust.pi_new", { command = { "pi" } })

-- emacs-bbh, from agent-shell.el: Emacs with the same bbh conversation.
rex.set("resume.trust.bbh_emacs", {
  command = { "emacs", "--bbh-resume", rex.match.under("~/.local/share/bbh/conversations") },
})

-- bbh inbox, the startup bbh tab: Tern on the Inbox (bbh.super.pane reports
-- this for it), or with the emacs frontend a frame on the bbh-super daemon.
-- The Router and the Workers live in the host, so either reattaches.
rex.set("resume.trust.bbh_inbox", { command = { "bbh", "inbox" } })

-- jjui, from desktop/bin/jjui.
rex.set("resume.trust.jjui", { command = { "jjui" } })

-- ssh HOST, from desktop/bin/rex-ssh, to the hosts listed here.
rex.set("resume.trust.rex_ssh", {
  command = { "rex-ssh", { "guix-builder", "engstrand@guix-builder", "guix-builder.tailbf68ad.ts.net" } },
})

-- cljsh (T247), which reports itself at its first prompt and after each line
-- (src/cljsh/resume.clj in ~/projects/cljsh): cljsh again in its folder.
rex.set("resume.trust.cljsh", { command = { "cljsh" } })

-- Neovim, with a session saved by :mksession under its sessions directory
-- (desktop/configs/nvim/lua/rex-resume.lua reports it).
rex.set("resume.trust.nvim", {
  command = { "nvim", "-S", rex.match.under("~/.local/state/nvim/sessions") },
})

-- A Chrome pane, from desktop/bin/rex-chrome (T240): its window again, with
-- the tabs it had, from the state file it keeps.
rex.set("resume.trust.rex_chrome", {
  command = { "rex-chrome", "--resume", rex.match.under("~/.local/state/rex-chrome") },
})

-- Claude Code keeps Rex's built-in rule, claude --resume UUID, which the hook
-- that rex skill setup installs reports.
