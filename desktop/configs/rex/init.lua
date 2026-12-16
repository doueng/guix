rex.set("resume.trust.pi", {
  command = { "pi", "--session", rex.match.under("~/.pi/agent/sessions") },
})
rex.set("resume.trust.pi_new", { command = { "pi" } })
rex.set("resume.trust.varv_inbox", { command = { "varv", "inbox" } })
rex.set("resume.trust.tern", {
  command = { "tern", "--resume", rex.match.under("~/.local/state/tern/resume") },
})
rex.set("resume.trust.jjui", { command = { "jjui" } })
rex.set("resume.trust.rex_ssh", {
  command = { "rex-ssh", { "guix-builder", "engstrand@guix-builder", "guix-builder.tailbf68ad.ts.net" } },
})
rex.set("resume.trust.skal", { command = { "skal" } })
rex.set("resume.trust.rex_chrome", {
  command = { "rex-chrome", "--resume", rex.match.under("~/.local/state/rex-chrome") },
})
