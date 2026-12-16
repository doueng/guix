// Formal model of kaj's OSC 7577 verified resume & kaj-save reboot persistence.
module kaj_resume {
  pure val ALLOWLIST = Set("skal", "tern", "pi", "jjui", "varv")
  pure val PROGS = Set("skal", "tern", "rm", "curl")

  var live_record: str          // "" = none, else verified prog name
  var checkpoint_record: str    // persisted on disk by kaj-save
  var respawned_prog: str       // last respawned on boot

  action init = all {
    live_record' = "",
    checkpoint_record' = "",
    respawned_prog' = "",
  }

  action receiveOsc7577(prog: str, mac_ok: bool): bool = {
    val accepted = mac_ok and ALLOWLIST.contains(prog)
    all {
      live_record' = if (accepted) prog else live_record,
      checkpoint_record' = checkpoint_record,
      respawned_prog' = respawned_prog,
    }
  }

  action kajSaveShutdown = all {
    checkpoint_record' = live_record,
    live_record' = live_record,
    respawned_prog' = respawned_prog,
  }

  action bootRestore = all {
    respawned_prog' = checkpoint_record,
    live_record' = checkpoint_record,
    checkpoint_record' = checkpoint_record,
  }

  action step = any {
    nondet prog = PROGS.oneOf()
    nondet mac_ok = Set(true, false).oneOf()
    receiveOsc7577(prog, mac_ok),
    kajSaveShutdown,
    bootRestore,
  }

  val onlyTrustedRespawned = (respawned_prog == "") or ALLOWLIST.contains(respawned_prog)
  val onlyTrustedLive = (live_record == "") or ALLOWLIST.contains(live_record)
  val allInvariants = and { onlyTrustedRespawned, onlyTrustedLive }
}
