-- Rex's config (T234). make refresh links this file to ~/.config/rex/init.lua;
-- rex config reload applies a change, rex config check lists what is in force.
--
-- Program resume (OSC 7577): after the Rex server or the machine restarts, Rex
-- runs again the command a program in a pane reported, when a rule here trusts
-- it, in the pane's directory. Any other pane comes back as a shell there, and
-- brygga makes it skal. docs/brygga.html#resume has the whole story.

-- Pi, from desktop/pi/agent/extensions/rex-resume.ts: the same conversation,
-- or a new Pi before the conversation has a file.
rex.set("resume.trust.pi", {
  command = { "pi", "--session", rex.match.under("~/.pi/agent/sessions") },
})
rex.set("resume.trust.pi_new", { command = { "pi" } })

-- varv inbox, the startup varv tab: Tern on the Inbox (varv.super.pane reports
-- this for it). The Router and the Workers live in the host, so it reattaches.
rex.set("resume.trust.varv_inbox", { command = { "varv", "inbox" } })

-- Tern on files (tern.resume in ~/projects/tern, T483): the same files at the
-- same places, from the state file that Tern keeps for itself.
rex.set("resume.trust.tern", {
  command = { "tern", "--resume", rex.match.under("~/.local/state/tern/resume") },
})

-- jjui, from desktop/bin/jjui.
rex.set("resume.trust.jjui", { command = { "jjui" } })

-- ssh HOST, from desktop/bin/rex-ssh, to the hosts listed here.
rex.set("resume.trust.rex_ssh", {
  command = { "rex-ssh", { "guix-builder", "engstrand@guix-builder", "guix-builder.tailbf68ad.ts.net" } },
})

-- skal (T247), which reports itself at its first prompt and after each line
-- (src/skal/resume.clj in ~/projects/skal): skal again in its folder.
rex.set("resume.trust.skal", { command = { "skal" } })

-- A Chrome pane, from desktop/bin/rex-chrome (T240): its window again, with
-- the tabs it had, from the state file it keeps.
rex.set("resume.trust.rex_chrome", {
  command = { "rex-chrome", "--resume", rex.match.under("~/.local/state/rex-chrome") },
})

-- Claude Code keeps Rex's built-in rule, claude --resume UUID, which the hook
-- that rex skill setup installs reports.
