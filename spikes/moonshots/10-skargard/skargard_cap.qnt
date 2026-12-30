// SKARGARD (Project 10) — Formal Model of Decentralized Keyhive Capability Revocation
// & Offline Merkle-CRDT Convergence across Partitioned Personal Devices (Quint 0.34.0)
//
// Models the 4-node Archipelago:
//   - m1_air        (Personal Root, Apple M1 SEP Touch-ID)
//   - iphone        (Personal Root, iPhone Secure Enclave WebAuthn)
//   - builder       (Trusted Persistent ARM64 guix-builder)
//   - hetzner_burst (Untrusted Ephemeral Cloud GPU Burst Worker — may ignore revocations
//                    and attempt privilege escalation, cascading sub-delegation, and stale replays)
//
// Verified Invariants:
//   1. inv_zero_privilege_escalation : No authorized child capability ever exceeds parent rights,
//                                      parent TTL, or MAX_DEPTH; no forged cert is ever admitted.
//   2. inv_revocation_monotonicity   : Once a revocation tombstone reaches an honest node, it is
//                                      never forgotten and no out-of-order replay can re-authorize
//                                      the revoked cap or any descendant.
//   3. inv_cascading_revocation      : Revoking any ancestor immediately invalidates all descendants
//                                      and excludes their uncheckpointed CRDT writes.
//   4. inv_offline_convergence       : After partition heals and honest gossip syncs, all honest
//                                      nodes converge to the exact same authorized set, revocation
//                                      set, and effective Merkle-CRDT document state.
//   5. inv_honest_ops_preserved      : Offline personal mutations (m1_air on flight, iphone on LTE)
//                                      signed by unrevoked personal roots survive burst revocation
//                                      and appear identically on every honest node after sync.

module skargard_cap {
  type Node = str
  type CapId = int
  type OpId = int
  type Right = str
  type Slot = str

  pure val NODES: Set[Node] = Set("m1_air", "iphone", "builder", "hetzner_burst")
  pure val HONEST_NODES: Set[Node] = Set("m1_air", "iphone", "builder")
  pure val ROOT_NODES: Set[Node] = Set("m1_air", "iphone")

  pure val ALL_RIGHTS: Set[Right] = Set("read", "write_crdt", "exec_build", "delegate")
  pure val SLOTS: Set[Slot] = Set("second_brain", "socratic_fsrs", "virke_facts")

  pure val MAX_DEPTH: int = 3
  pure val MAX_TTL: int = 100
  pure val MAX_CAPS: int = 14
  pure val MAX_OPS: int = 16

  type CapCert = {
    id: CapId,
    parent_id: CapId,         // 0 for hardware-attested personal root
    ancestors: Set[CapId],    // full ancestor chain including self (enables cascading revocation)
    issuer: Node,
    subject: Node,
    rights: Set[Right],
    ttl: int,
    depth: int,
    parent_rights: Set[Right],
    parent_ttl: int,
    parent_depth: int,
    parent_had_delegate: bool,
    parent_valid: bool,
    forged_sig: bool
  }

  type CrdtOp = {
    op_id: OpId,
    author: Node,
    cap_id: CapId,
    slot: Slot,
    val_num: int,
    created_at: int
  }

  pure val ROOT_M1: CapCert = {
    id: 1, parent_id: 0, ancestors: Set(1),
    issuer: "m1_air", subject: "m1_air",
    rights: ALL_RIGHTS, ttl: MAX_TTL, depth: 0,
    parent_rights: ALL_RIGHTS, parent_ttl: MAX_TTL,
    parent_depth: -1, parent_had_delegate: true, parent_valid: true,
    forged_sig: false
  }

  pure val ROOT_IPHONE: CapCert = {
    id: 2, parent_id: 0, ancestors: Set(2),
    issuer: "iphone", subject: "iphone",
    rights: ALL_RIGHTS, ttl: MAX_TTL, depth: 0,
    parent_rights: ALL_RIGHTS, parent_ttl: MAX_TTL,
    parent_depth: -1, parent_had_delegate: true, parent_valid: true,
    forged_sig: false
  }

  // Pure deterministic certificate verifier executed locally by every honest node
  pure def verify_cert(c: CapCert): bool = {
    if (c.forged_sig) {
      false
    } else if (c.depth == 0) {
      c.parent_id == 0
      and c.issuer.in(ROOT_NODES)
      and c.subject == c.issuer
      and c.rights.subseteq(ALL_RIGHTS)
      and c.ttl > 0 and c.ttl <= MAX_TTL
      and c.ancestors == Set(c.id)
    } else {
      c.depth > 0
      and c.depth <= MAX_DEPTH
      and c.depth == c.parent_depth + 1
      and c.parent_valid
      and c.parent_had_delegate
      and c.rights.subseteq(c.parent_rights)
      and c.rights.subseteq(ALL_RIGHTS)
      and c.ttl > 0 and c.ttl <= c.parent_ttl
      and c.id.in(c.ancestors)
      and c.parent_id.in(c.ancestors)
    }
  }

  // Effective authorized capability IDs at a node (content-addressed by CapId in immutable cert_ledger)
  pure def effective_auth_ids(
    cert_ids: Set[CapId],
    ledger: CapId -> CapCert,
    revs: Set[CapId],
    now: int
  ): Set[CapId] = {
    cert_ids.filter(cid => {
      val c = ledger.get(cid)
      verify_cert(c)
      and c.ancestors.intersect(revs) == Set()
      and now <= c.ttl
    })
  }

  // Effective Merkle-CRDT document op IDs derived deterministically from local replica state
  pure def effective_doc_ids(
    cert_ids: Set[CapId],
    cledger: CapId -> CapCert,
    revs: Set[CapId],
    op_ids: Set[OpId],
    oledger: OpId -> CrdtOp
  ): Set[OpId] = {
    op_ids.filter(oid => {
      val op = oledger.get(oid)
      op.cap_id.in(cert_ids) and {
        val c = cledger.get(op.cap_id)
        verify_cert(c)
        and c.subject == op.author
        and "write_crdt".in(c.rights)
        and op.created_at <= c.ttl
        and c.ancestors.intersect(revs) == Set()
      }
    })
  }

  // Global state variables (content-addressed immutable ledgers + per-node ID sets)
  var clock: int
  var next_cap_id: int
  var next_op_id: int
  var partitioned: Set[Node]
  var cert_ledger: CapId -> CapCert
  var op_ledger: OpId -> CrdtOp
  var known_certs: Node -> Set[CapId]
  var revocations: Node -> Set[CapId]
  var raw_ops: Node -> Set[OpId]

  // Ghost history variables for proving monotonicity, preservation, and non-vacuity
  var ever_revoked: Node -> Set[CapId]
  var honest_personal_ops: Set[OpId]
  var replay_attempts: int
  var escalation_attempts: int
  var full_sync_done: bool

  pure def can_talk(a: Node, b: Node, part: Set[Node]): bool = {
    a != b and not(a.in(part)) and not(b.in(part))
  }

  action init = all {
    clock' = 1,
    next_cap_id' = 3,
    next_op_id' = 1,
    partitioned' = Set(),
    cert_ledger' = Map(1 -> ROOT_M1, 2 -> ROOT_IPHONE),
    op_ledger' = Map(),
    known_certs' = Map(
      "m1_air"        -> Set(1, 2),
      "iphone"        -> Set(1, 2),
      "builder"       -> Set(1, 2),
      "hetzner_burst" -> Set(1, 2)
    ),
    revocations' = Map(
      "m1_air"        -> Set(),
      "iphone"        -> Set(),
      "builder"       -> Set(),
      "hetzner_burst" -> Set()
    ),
    raw_ops' = Map(
      "m1_air"        -> Set(),
      "iphone"        -> Set(),
      "builder"       -> Set(),
      "hetzner_burst" -> Set()
    ),
    ever_revoked' = Map(
      "m1_air"        -> Set(),
      "iphone"        -> Set(),
      "builder"       -> Set(),
      "hetzner_burst" -> Set()
    ),
    honest_personal_ops' = Set(),
    replay_attempts' = 0,
    escalation_attempts' = 0,
    full_sync_done' = true
  }

  // 1. Legitimate attenuated delegation from issuer holding a valid capability
  action delegate_attenuated(
    issuer: Node,
    target: Node,
    parent_id: CapId,
    child_rights: Set[Right],
    child_ttl: int
  ): bool = {
    val issuer_auth = effective_auth_ids(known_certs.get(issuer), cert_ledger, revocations.get(issuer), clock)
    all {
      issuer.in(NODES),
      target.in(NODES),
      issuer != target,
      next_cap_id <= MAX_CAPS,
      parent_id.in(issuer_auth),
      val parent = cert_ledger.get(parent_id)
      all {
        parent.subject == issuer,
        "delegate".in(parent.rights),
        parent.depth < MAX_DEPTH,
        child_rights.subseteq(parent.rights),
        child_rights.size() > 0,
        child_ttl >= clock,
        child_ttl <= parent.ttl,
        val cid = next_cap_id
        val child: CapCert = {
          id: cid,
          parent_id: parent.id,
          ancestors: parent.ancestors.union(Set(cid)),
          issuer: issuer,
          subject: target,
          rights: child_rights,
          ttl: child_ttl,
          depth: parent.depth + 1,
          parent_rights: parent.rights,
          parent_ttl: parent.ttl,
          parent_depth: parent.depth,
          parent_had_delegate: "delegate".in(parent.rights),
          parent_valid: verify_cert(parent),
          forged_sig: false
        }
        val issuer_certs = known_certs.get(issuer).union(Set(cid))
        val target_certs = if (can_talk(issuer, target, partitioned))
                             known_certs.get(target).union(Set(cid))
                           else
                             known_certs.get(target)
        all {
          cert_ledger' = cert_ledger.put(cid, child),
          known_certs' = known_certs.set(issuer, issuer_certs).set(target, target_certs),
          next_cap_id' = next_cap_id + 1,
          full_sync_done' = false,
          clock' = clock,
          next_op_id' = next_op_id,
          partitioned' = partitioned,
          op_ledger' = op_ledger,
          revocations' = revocations,
          raw_ops' = raw_ops,
          ever_revoked' = ever_revoked,
          honest_personal_ops' = honest_personal_ops,
          replay_attempts' = replay_attempts,
          escalation_attempts' = escalation_attempts
        }
      }
    }
  }

  // 2. Compromised hetzner_burst attempts privilege escalation (rights/TTL/depth) and broadcasts to honest node
  action adversarial_escalate(parent_id: CapId, mode: int, victim: Node): bool = all {
    victim.in(HONEST_NODES),
    can_talk("hetzner_burst", victim, partitioned),
    parent_id.in(known_certs.get("hetzner_burst")),
    next_cap_id <= MAX_CAPS,
    mode.in(Set(1, 2, 3)),
    val parent = cert_ledger.get(parent_id)
    val cid = next_cap_id
    val bad_rights = if (mode == 1) ALL_RIGHTS.union(Set("root_sep_mint")) else parent.rights
    val bad_ttl = if (mode == 2) parent.ttl + 50 else parent.ttl
    val bad_depth = if (mode == 3) MAX_DEPTH + 1 else parent.depth + 1
    val bad_cert: CapCert = {
      id: cid,
      parent_id: parent.id,
      ancestors: parent.ancestors.union(Set(cid)),
      issuer: "hetzner_burst",
      subject: "hetzner_burst",
      rights: bad_rights,
      ttl: bad_ttl,
      depth: bad_depth,
      parent_rights: parent.rights,
      parent_ttl: parent.ttl,
      parent_depth: parent.depth,
      parent_had_delegate: "delegate".in(parent.rights),
      parent_valid: verify_cert(parent),
      forged_sig: false
    }
    all {
      cert_ledger' = cert_ledger.put(cid, bad_cert),
      known_certs' = known_certs
        .set("hetzner_burst", known_certs.get("hetzner_burst").union(Set(cid)))
        .set(victim, known_certs.get(victim).union(Set(cid))),
      next_cap_id' = next_cap_id + 1,
      escalation_attempts' = escalation_attempts + 1,
      full_sync_done' = false,
      clock' = clock,
      next_op_id' = next_op_id,
      partitioned' = partitioned,
      op_ledger' = op_ledger,
      revocations' = revocations,
      raw_ops' = raw_ops,
      ever_revoked' = ever_revoked,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts
    }
  }

  // 3. Compromised hetzner_burst sub-delegates AFTER being revoked elsewhere (ignoring revocations)
  action burst_post_revocation_subdelegate(parent_id: CapId, victim: Node): bool = all {
    victim.in(HONEST_NODES),
    parent_id.in(known_certs.get("hetzner_burst")),
    next_cap_id <= MAX_CAPS,
    val parent = cert_ledger.get(parent_id)
    all {
      parent.subject == "hetzner_burst",
      "delegate".in(parent.rights),
      parent.depth < MAX_DEPTH,
      val cid = next_cap_id
      val sub: CapCert = {
        id: cid,
        parent_id: parent.id,
        ancestors: parent.ancestors.union(Set(cid)),
        issuer: "hetzner_burst",
        subject: "hetzner_burst",
        rights: parent.rights,
        ttl: parent.ttl,
        depth: parent.depth + 1,
        parent_rights: parent.rights,
        parent_ttl: parent.ttl,
        parent_depth: parent.depth,
        parent_had_delegate: true,
        parent_valid: verify_cert(parent),
        forged_sig: false
      }
      val victim_certs = if (can_talk("hetzner_burst", victim, partitioned))
                           known_certs.get(victim).union(Set(cid))
                         else
                           known_certs.get(victim)
      all {
        cert_ledger' = cert_ledger.put(cid, sub),
        known_certs' = known_certs
          .set("hetzner_burst", known_certs.get("hetzner_burst").union(Set(cid)))
          .set(victim, victim_certs),
        next_cap_id' = next_cap_id + 1,
        full_sync_done' = false,
        clock' = clock,
        next_op_id' = next_op_id,
        partitioned' = partitioned,
        op_ledger' = op_ledger,
        revocations' = revocations,
        raw_ops' = raw_ops,
        ever_revoked' = ever_revoked,
        honest_personal_ops' = honest_personal_ops,
        replay_attempts' = replay_attempts,
        escalation_attempts' = escalation_attempts
      }
    }
  }

  // 4. Personal root (m1_air or iphone) revokes a delegated capability (even while other root is offline)
  action revoke_cap(revoker: Node, target_cap: CapId): bool = all {
    revoker.in(ROOT_NODES),
    target_cap.in(known_certs.get(revoker)),
    cert_ledger.get(target_cap).depth > 0,
    not(target_cap.in(revocations.get(revoker))),
    val new_revs = revocations.get(revoker).union(Set(target_cap))
    val new_ever = ever_revoked.get(revoker).union(Set(target_cap))
    all {
      revocations' = revocations.set(revoker, new_revs),
      ever_revoked' = ever_revoked.set(revoker, new_ever),
      full_sync_done' = false,
      clock' = clock,
      next_cap_id' = next_cap_id,
      next_op_id' = next_op_id,
      partitioned' = partitioned,
      cert_ledger' = cert_ledger,
      op_ledger' = op_ledger,
      known_certs' = known_certs,
      raw_ops' = raw_ops,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts
    }
  }

  // 5. Out-of-order replay of a previously revoked delegation cert (or its child) to an honest node
  action replay_stale_cert(dst: Node, cap_id: CapId): bool = all {
    dst.in(HONEST_NODES),
    cap_id.in(cert_ledger.keys()),
    cert_ledger.get(cap_id).ancestors.intersect(revocations.get(dst)).size() > 0,
    known_certs' = known_certs.set(dst, known_certs.get(dst).union(Set(cap_id))),
    replay_attempts' = replay_attempts + 1,
    full_sync_done' = false,
    clock' = clock,
    next_cap_id' = next_cap_id,
    next_op_id' = next_op_id,
    partitioned' = partitioned,
    cert_ledger' = cert_ledger,
    op_ledger' = op_ledger,
    revocations' = revocations,
    raw_ops' = raw_ops,
    ever_revoked' = ever_revoked,
    honest_personal_ops' = honest_personal_ops,
    escalation_attempts' = escalation_attempts
  }

  // 6. Write a Merkle-CRDT mutation (honest personal edit, OR compromised burst write)
  action write_crdt_op(author: Node, cap_id: CapId, slot: Slot): bool = all {
    author.in(NODES),
    slot.in(SLOTS),
    next_op_id <= MAX_OPS,
    cap_id.in(known_certs.get(author)),
    val cap = cert_ledger.get(cap_id)
    val allowed = if (author.in(HONEST_NODES)) {
      cap.subject == author
      and verify_cert(cap)
      and "write_crdt".in(cap.rights)
      and cap.ancestors.intersect(revocations.get(author)) == Set()
      and clock <= cap.ttl
    } else {
      cap.subject == author
    }
    all {
      allowed,
      val oid = next_op_id
      val op: CrdtOp = {
        op_id: oid,
        author: author,
        cap_id: cap_id,
        slot: slot,
        val_num: oid * 10 + clock,
        created_at: clock
      }
      val is_personal_root = author.in(ROOT_NODES) and cap.depth == 0
      all {
        op_ledger' = op_ledger.put(oid, op),
        raw_ops' = raw_ops.set(author, raw_ops.get(author).union(Set(oid))),
        honest_personal_ops' = if (is_personal_root)
                                 honest_personal_ops.union(Set(oid))
                               else
                                 honest_personal_ops,
        next_op_id' = next_op_id + 1,
        full_sync_done' = false,
        clock' = clock,
        next_cap_id' = next_cap_id,
        partitioned' = partitioned,
        cert_ledger' = cert_ledger,
        known_certs' = known_certs,
        revocations' = revocations,
        ever_revoked' = ever_revoked,
        replay_attempts' = replay_attempts,
        escalation_attempts' = escalation_attempts
      }
    }
  }

  // 7. Network partition toggle (e.g. m1_air offline on 10h flight)
  action toggle_partition(n: Node): bool = all {
    n.in(Set("m1_air", "builder")),
    val next_part = if (n.in(partitioned)) partitioned.exclude(Set(n)) else partitioned.union(Set(n))
    all {
      partitioned' = next_part,
      full_sync_done' = false,
      clock' = clock,
      next_cap_id' = next_cap_id,
      next_op_id' = next_op_id,
      cert_ledger' = cert_ledger,
      op_ledger' = op_ledger,
      known_certs' = known_certs,
      revocations' = revocations,
      raw_ops' = raw_ops,
      ever_revoked' = ever_revoked,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts
    }
  }

  // 8. Pairwise Keyhive + Merkle-CRDT anti-entropy gossip (join-semilattice union)
  action gossip_sync(src: Node, dst: Node): bool = all {
    src.in(NODES),
    dst.in(HONEST_NODES),
    can_talk(src, dst, partitioned),
    val merged_certs = known_certs.get(dst).union(known_certs.get(src))
    val merged_revs  = revocations.get(dst).union(revocations.get(src))
    val merged_ops   = raw_ops.get(dst).union(raw_ops.get(src))
    val merged_ever  = ever_revoked.get(dst).union(merged_revs)
    all {
      known_certs' = known_certs.set(dst, merged_certs),
      revocations' = revocations.set(dst, merged_revs),
      raw_ops' = raw_ops.set(dst, merged_ops),
      ever_revoked' = ever_revoked.set(dst, merged_ever),
      full_sync_done' = false,
      clock' = clock,
      next_cap_id' = next_cap_id,
      next_op_id' = next_op_id,
      partitioned' = partitioned,
      cert_ledger' = cert_ledger,
      op_ledger' = op_ledger,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts
    }
  }

  // 9. Heal partition + full transitive honest anti-entropy convergence round
  action heal_and_converge_all: bool = {
    val union_certs = known_certs.get("m1_air")
                        .union(known_certs.get("iphone"))
                        .union(known_certs.get("builder"))
    val union_revs  = revocations.get("m1_air")
                        .union(revocations.get("iphone"))
                        .union(revocations.get("builder"))
    val union_ops   = raw_ops.get("m1_air")
                        .union(raw_ops.get("iphone"))
                        .union(raw_ops.get("builder"))
    all {
      partitioned' = Set(),
      known_certs' = known_certs
        .set("m1_air", union_certs)
        .set("iphone", union_certs)
        .set("builder", union_certs),
      revocations' = revocations
        .set("m1_air", union_revs)
        .set("iphone", union_revs)
        .set("builder", union_revs),
      raw_ops' = raw_ops
        .set("m1_air", union_ops)
        .set("iphone", union_ops)
        .set("builder", union_ops),
      ever_revoked' = ever_revoked
        .set("m1_air", ever_revoked.get("m1_air").union(union_revs))
        .set("iphone", ever_revoked.get("iphone").union(union_revs))
        .set("builder", ever_revoked.get("builder").union(union_revs)),
      full_sync_done' = true,
      clock' = clock,
      next_cap_id' = next_cap_id,
      next_op_id' = next_op_id,
      cert_ledger' = cert_ledger,
      op_ledger' = op_ledger,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts
    }
  }

  // 10. Advance logical mesh time
  action tick: bool = all {
    clock < 60,
    clock' = clock + 5,
    next_cap_id' = next_cap_id,
    next_op_id' = next_op_id,
    partitioned' = partitioned,
    cert_ledger' = cert_ledger,
    op_ledger' = op_ledger,
    known_certs' = known_certs,
    revocations' = revocations,
    raw_ops' = raw_ops,
    ever_revoked' = ever_revoked,
    honest_personal_ops' = honest_personal_ops,
    replay_attempts' = replay_attempts,
    escalation_attempts' = escalation_attempts,
    full_sync_done' = full_sync_done
  }

  action step = any {
    all {
      nondet issuer = NODES.oneOf()
      nondet target = NODES.oneOf()
      nondet pid = cert_ledger.keys().oneOf()
      nondet rights = Set(
        Set("read", "exec_build"),
        Set("read", "write_crdt", "exec_build"),
        Set("read", "write_crdt", "exec_build", "delegate"),
        Set("read", "exec_build", "delegate")
      ).oneOf()
      nondet ttl = Set(25, 50, 80, 100).oneOf()
      delegate_attenuated(issuer, target, pid, rights, ttl)
    },
    all {
      nondet pid = cert_ledger.keys().oneOf()
      nondet mode = Set(1, 2, 3).oneOf()
      nondet victim = HONEST_NODES.oneOf()
      adversarial_escalate(pid, mode, victim)
    },
    all {
      nondet pid = cert_ledger.keys().oneOf()
      nondet victim = HONEST_NODES.oneOf()
      burst_post_revocation_subdelegate(pid, victim)
    },
    all {
      nondet revoker = ROOT_NODES.oneOf()
      nondet target_cap = cert_ledger.keys().oneOf()
      revoke_cap(revoker, target_cap)
    },
    all {
      nondet dst = HONEST_NODES.oneOf()
      nondet cid = cert_ledger.keys().oneOf()
      replay_stale_cert(dst, cid)
    },
    all {
      nondet author = NODES.oneOf()
      nondet cid = cert_ledger.keys().oneOf()
      nondet slot = SLOTS.oneOf()
      write_crdt_op(author, cid, slot)
    },
    all {
      nondet n = Set("m1_air", "builder").oneOf()
      toggle_partition(n)
    },
    all {
      nondet src = NODES.oneOf()
      nondet dst = HONEST_NODES.oneOf()
      gossip_sync(src, dst)
    },
    heal_and_converge_all,
    tick
  }

  // ==================== SAFETY & CONVERGENCE INVARIANTS ====================

  // INV-1: Zero Privilege Escalation (verified directly against immutable ground-truth cert_ledger)
  val inv_zero_privilege_escalation: bool =
    HONEST_NODES.forall(n =>
      effective_auth_ids(known_certs.get(n), cert_ledger, revocations.get(n), clock).forall(cid => {
        val c = cert_ledger.get(cid)
        c.rights.subseteq(ALL_RIGHTS)
        and c.depth <= MAX_DEPTH
        and c.ttl <= MAX_TTL
        and not(c.forged_sig)
        and (
          c.parent_id == 0
          or (
            c.parent_id.in(cert_ledger.keys())
            and {
              val p = cert_ledger.get(c.parent_id)
              c.rights.subseteq(p.rights)
              and c.ttl <= p.ttl
              and c.depth == p.depth + 1
              and "delegate".in(p.rights)
              and p.ancestors.subseteq(c.ancestors)
            }
          )
        )
      })
    )

  // INV-2: Revocation Monotonicity & Stale Replay Immunity
  val inv_revocation_monotonicity: bool =
    HONEST_NODES.forall(n =>
      ever_revoked.get(n).subseteq(revocations.get(n))
      and effective_auth_ids(known_certs.get(n), cert_ledger, revocations.get(n), clock).forall(cid =>
        cert_ledger.get(cid).ancestors.intersect(ever_revoked.get(n)) == Set()
      )
    )

  // INV-3: Cascading Revocation over Delegations & Merkle-CRDT Writes
  val inv_cascading_revocation: bool =
    HONEST_NODES.forall(n =>
      effective_doc_ids(known_certs.get(n), cert_ledger, revocations.get(n), raw_ops.get(n), op_ledger).forall(oid => {
        val op = op_ledger.get(oid)
        val c = cert_ledger.get(op.cap_id)
        c.ancestors.intersect(revocations.get(n)) == Set()
        and verify_cert(c)
        and "write_crdt".in(c.rights)
      })
    )

  // INV-4: Strong Eventual Consistency / Offline Convergence after Partition Heal + Sync
  val inv_offline_convergence: bool =
    not(full_sync_done)
    or {
      val auth_m1  = effective_auth_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  clock)
      val auth_ip  = effective_auth_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  clock)
      val auth_bld = effective_auth_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), clock)
      val doc_m1   = effective_doc_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  raw_ops.get("m1_air"),  op_ledger)
      val doc_ip   = effective_doc_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  raw_ops.get("iphone"),  op_ledger)
      val doc_bld  = effective_doc_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), raw_ops.get("builder"), op_ledger)
      auth_m1 == auth_ip
      and auth_ip == auth_bld
      and doc_m1 == doc_ip
      and doc_ip == doc_bld
      and revocations.get("m1_air") == revocations.get("iphone")
      and revocations.get("iphone") == revocations.get("builder")
    }

  // INV-5: Honest Personal Offline Mutations Preserved on Convergence
  val inv_honest_ops_preserved: bool =
    not(full_sync_done)
    or HONEST_NODES.forall(n =>
      honest_personal_ops.subseteq(
        effective_doc_ids(known_certs.get(n), cert_ledger, revocations.get(n), raw_ops.get(n), op_ledger)
      )
    )

  val inv_all: bool =
    inv_zero_privilege_escalation
    and inv_revocation_monotonicity
    and inv_cascading_revocation
    and inv_offline_convergence
    and inv_honest_ops_preserved

  // ==================== DETERMINISTIC WITNESS SCENARIO ====================
  run flightPartitionRevocationConvergenceTest = {
    init
    .then(delegate_attenuated("m1_air", "hetzner_burst", 1, Set("read", "write_crdt", "exec_build", "delegate"), 50))
    .then(gossip_sync("m1_air", "iphone"))
    .then(gossip_sync("m1_air", "builder"))
    .then(toggle_partition("m1_air"))
    .then(write_crdt_op("m1_air", 1, "second_brain"))
    .then(write_crdt_op("m1_air", 1, "socratic_fsrs"))
    .then(write_crdt_op("iphone", 2, "socratic_fsrs"))
    .then(revoke_cap("iphone", 3))
    .then(gossip_sync("iphone", "builder"))
    .then(adversarial_escalate(3, 1, "builder"))
    .then(adversarial_escalate(3, 2, "builder"))
    .then(adversarial_escalate(3, 3, "builder"))
    .then(burst_post_revocation_subdelegate(3, "builder"))
    .then(write_crdt_op("hetzner_burst", 3, "second_brain"))
    .then(write_crdt_op("hetzner_burst", 7, "second_brain"))
    .then(gossip_sync("hetzner_burst", "builder"))
    .then(replay_stale_cert("builder", 3))
    .then(replay_stale_cert("iphone", 7))
    .then(heal_and_converge_all)
    .then(all {
      assert(inv_all),
      assert(escalation_attempts == 3),
      assert(replay_attempts == 2),
      assert(honest_personal_ops.size() == 3),
      assert(effective_doc_ids(known_certs.get("m1_air"), cert_ledger, revocations.get("m1_air"), raw_ops.get("m1_air"), op_ledger).size() == 3),
      assert(effective_doc_ids(known_certs.get("iphone"), cert_ledger, revocations.get("iphone"), raw_ops.get("iphone"), op_ledger).size() == 3),
      assert(effective_doc_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), raw_ops.get("builder"), op_ledger).size() == 3),
      assert(effective_auth_ids(known_certs.get("m1_air"), cert_ledger, revocations.get("m1_air"), clock).intersect(Set(3, 7)) == Set()),
      assert(effective_auth_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), clock).intersect(Set(3, 7)) == Set()),
      clock' = clock, next_cap_id' = next_cap_id, next_op_id' = next_op_id,
      partitioned' = partitioned, cert_ledger' = cert_ledger, op_ledger' = op_ledger,
      known_certs' = known_certs, revocations' = revocations, raw_ops' = raw_ops,
      ever_revoked' = ever_revoked, honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts, escalation_attempts' = escalation_attempts,
      full_sync_done' = full_sync_done
    })
  }
}
