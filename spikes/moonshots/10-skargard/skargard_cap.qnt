// SKARGARD (Project 10) — Formal Model of Decentralized Keyhive Capability Revocation
// & Offline Merkle-CRDT Convergence across Partitioned Personal Devices (Quint 0.34.0)
//
// Models the 4-node Archipelago:
//   - m1_air        (Personal Root, tier 0)
//   - iphone        (Personal Root, tier 0)
//   - builder       (Persistent Trusted ARM64 guix-builder, tier 1)
//   - hetzner_burst (Untrusted Ephemeral Cloud GPU Burst Worker, tier 2 — real Byzantine adversary!)
//
// Post-Audit Strengthening (Fixes M2, M3, Experiment 4):
//   - `verify_chain` NEVER trusts self-declared parent fields; it looks up the real parent cert(s)
//     in `cert_ledger` up to depth 0, verifying issuer == parent.subject, rights/TTL/tier/depth
//     attenuation, TIER_BURST forbidden write_crdt right, true ancestor-set equality, forged_sig == false,
//     and unified two-tier revocation (causal tombstone set + optional emergency root-fence epoch).
//   - Adversary has REAL attack moves:
//       mode 1: rights escalation (even lying in claimed_parent_rights/claimed_parent_valid)
//       mode 2: TTL extension beyond parent
//       mode 3: depth overflow beyond MAX_DEPTH
//       mode 4: lie in claimed_parent_rights / claimed_parent_valid (Exp 4a)
//       mode 5: omit revoked grandparent from ancestors set (Exp 4b)
//       mode 6: issuer-chain impersonation (issuer != parent.subject) (Exp 4c)
//       mode 7: forged signature (forged_sig = true)
//       mode 8: tier escalation / burst write_crdt smuggling
//   - Adds 6th invariant `inv_issuer_chain_binding` and tests pairwise gossip convergence explicitly.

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

  pure val TIER_PERSONAL: int = 0
  pure val TIER_BUILDER: int = 1
  pure val TIER_BURST: int = 2

  pure val MAX_DEPTH: int = 3
  pure val MAX_TTL: int = 100
  pure val MAX_CAPS: int = 14
  pure val MAX_OPS: int = 16

  type CapCert = {
    id: CapId,
    parent_id: CapId,              // 0 for personal root
    ancestors: Set[CapId],         // claimed ancestor chain (verified against ledger!)
    issuer: Node,
    subject: Node,
    rights: Set[Right],
    ttl: int,
    depth: int,
    node_tier: int,                // 0=personal, 1=builder, 2=burst
    min_root_epoch: int,           // emergency root-compromise fence epoch
    // Self-declared fields (adversary MAY lie here — verifier MUST ignore & look up real parent!)
    claimed_parent_rights: Set[Right],
    claimed_parent_valid: bool,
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
    node_tier: TIER_PERSONAL, min_root_epoch: 1,
    claimed_parent_rights: ALL_RIGHTS, claimed_parent_valid: true,
    forged_sig: false
  }

  pure val ROOT_IPHONE: CapCert = {
    id: 2, parent_id: 0, ancestors: Set(2),
    issuer: "iphone", subject: "iphone",
    rights: ALL_RIGHTS, ttl: MAX_TTL, depth: 0,
    node_tier: TIER_PERSONAL, min_root_epoch: 1,
    claimed_parent_rights: ALL_RIGHTS, claimed_parent_valid: true,
    forged_sig: false
  }

  // Check burst-tier forbidden right (burst workers can NEVER hold write_crdt)
  pure def tier_rights_ok(rights: Set[Right], tier: int): bool = {
    tier >= TIER_PERSONAL
    and tier <= TIER_BURST
    and rights.subseteq(ALL_RIGHTS)
    and (tier != TIER_BURST or not("write_crdt".in(rights)))
  }

  // Verify a root cert (depth == 0)
  pure def verify_root(c: CapCert, root_fence: int): bool = {
    not(c.forged_sig)
    and c.depth == 0
    and c.parent_id == 0
    and c.issuer.in(ROOT_NODES)
    and c.subject == c.issuer
    and c.node_tier == TIER_PERSONAL
    and tier_rights_ok(c.rights, c.node_tier)
    and c.ttl > 0 and c.ttl <= MAX_TTL
    and c.min_root_epoch >= root_fence
    and c.ancestors == Set(c.id)
  }

  // Verify a single parent -> child link using the REAL parent from the ledger (ignores claimed_*!)
  pure def verify_hop_link(parent: CapCert, child: CapCert, root_fence: int): bool = {
    not(child.forged_sig)
    and child.depth > 0
    and child.depth <= MAX_DEPTH
    and child.depth == parent.depth + 1
    and child.parent_id == parent.id
    and child.issuer == parent.subject            // Exp 4c: issuer-chain binding!
    and "delegate".in(parent.rights)
    and tier_rights_ok(child.rights, child.node_tier)
    and child.rights.subseteq(parent.rights)
    and child.node_tier >= parent.node_tier
    and child.ttl > 0 and child.ttl <= parent.ttl
    and child.min_root_epoch >= parent.min_root_epoch
    and child.min_root_epoch >= root_fence
    and child.ancestors == parent.ancestors.union(Set(child.id))  // Exp 4b: true ancestor integrity!
  }

  // Full chain verifier up to MAX_DEPTH = 3 by real parent lookup in `ledger` (Apalache-compatible non-recursive)
  pure def verify_chain(
    cid: CapId,
    cert_ids: Set[CapId],
    ledger: CapId -> CapCert,
    root_fence: int
  ): bool = {
    cid.in(cert_ids) and cid.in(ledger.keys()) and {
      val c = ledger.get(cid)
      if (c.depth == 0) {
        verify_root(c, root_fence)
      } else if (c.depth == 1) {
        c.parent_id.in(cert_ids) and c.parent_id.in(ledger.keys()) and {
          val p1 = ledger.get(c.parent_id)
          verify_root(p1, root_fence) and verify_hop_link(p1, c, root_fence)
        }
      } else if (c.depth == 2) {
        c.parent_id.in(cert_ids) and c.parent_id.in(ledger.keys()) and {
          val p1 = ledger.get(c.parent_id)
          p1.parent_id.in(cert_ids) and p1.parent_id.in(ledger.keys()) and {
            val p0 = ledger.get(p1.parent_id)
            verify_root(p0, root_fence)
            and verify_hop_link(p0, p1, root_fence)
            and verify_hop_link(p1, c, root_fence)
          }
        }
      } else if (c.depth == 3) {
        c.parent_id.in(cert_ids) and c.parent_id.in(ledger.keys()) and {
          val p2 = ledger.get(c.parent_id)
          p2.parent_id.in(cert_ids) and p2.parent_id.in(ledger.keys()) and {
            val p1 = ledger.get(p2.parent_id)
            p1.parent_id.in(cert_ids) and p1.parent_id.in(ledger.keys()) and {
              val p0 = ledger.get(p1.parent_id)
              verify_root(p0, root_fence)
              and verify_hop_link(p0, p1, root_fence)
              and verify_hop_link(p1, p2, root_fence)
              and verify_hop_link(p2, c, root_fence)
            }
          }
        }
      } else {
        false
      }
    }
  }

  // Compute true ancestor IDs directly from ledger (used to double-check against omission attacks)
  pure def true_ancestors(cid: CapId, ledger: CapId -> CapCert): Set[CapId] = {
    if (not(cid.in(ledger.keys()))) {
      Set()
    } else {
      val c = ledger.get(cid)
      if (c.depth == 0) {
        Set(c.id)
      } else if (c.depth == 1 and c.parent_id.in(ledger.keys())) {
        Set(c.id, c.parent_id)
      } else if (c.depth == 2 and c.parent_id.in(ledger.keys())) {
        val p1 = ledger.get(c.parent_id)
        if (p1.parent_id.in(ledger.keys())) Set(c.id, p1.id, p1.parent_id) else Set(c.id, p1.id)
      } else if (c.depth == 3 and c.parent_id.in(ledger.keys())) {
        val p2 = ledger.get(c.parent_id)
        if (p2.parent_id.in(ledger.keys())) {
          val p1 = ledger.get(p2.parent_id)
          if (p1.parent_id.in(ledger.keys())) Set(c.id, p2.id, p1.id, p1.parent_id)
          else Set(c.id, p2.id, p1.id)
        } else {
          Set(c.id, p2.id)
        }
      } else {
        Set(c.id)
      }
    }
  }

  // Effective authorized capability IDs at a node
  pure def effective_auth_ids(
    cert_ids: Set[CapId],
    ledger: CapId -> CapCert,
    revs: Set[CapId],
    root_fence: int,
    now: int
  ): Set[CapId] = {
    cert_ids.filter(cid => {
      verify_chain(cid, cert_ids, ledger, root_fence) and {
        val c = ledger.get(cid)
        c.ancestors.intersect(revs) == Set()
        and now <= c.ttl
      }
    })
  }

  // Effective Merkle-CRDT document op IDs derived deterministically from local replica state
  pure def effective_doc_ids(
    cert_ids: Set[CapId],
    cledger: CapId -> CapCert,
    revs: Set[CapId],
    root_fence: int,
    op_ids: Set[OpId],
    oledger: OpId -> CrdtOp
  ): Set[OpId] = {
    op_ids.filter(oid => {
      val op = oledger.get(oid)
      verify_chain(op.cap_id, cert_ids, cledger, root_fence) and {
        val c = cledger.get(op.cap_id)
        c.subject == op.author
        and "write_crdt".in(c.rights)
        and op.created_at <= c.ttl
        and c.ancestors.intersect(revs) == Set()
      }
    })
  }

  // Global state variables
  var clock: int
  var next_cap_id: int
  var next_op_id: int
  var partitioned: Set[Node]
  var cert_ledger: CapId -> CapCert
  var op_ledger: OpId -> CrdtOp
  var known_certs: Node -> Set[CapId]
  var revocations: Node -> Set[CapId]        // Routine per-cap causal tombstone set
  var root_fence_epoch: Node -> int          // Emergency root-compromise fence (normally 1)
  var raw_ops: Node -> Set[OpId]

  // Ghost history variables
  var ever_revoked: Node -> Set[CapId]
  var ever_fence_epoch: Node -> int
  var honest_personal_ops: Set[OpId]
  var replay_attempts: int
  var escalation_attempts: int
  var full_sync_done: bool

  pure def can_talk(a: Node, b: Node, part: Set[Node]): bool = {
    a != b and not(a.in(part)) and not(b.in(part))
  }

  pure def node_tier_of(n: Node): int = {
    if (n.in(ROOT_NODES)) TIER_PERSONAL
    else if (n == "builder") TIER_BUILDER
    else TIER_BURST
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
    root_fence_epoch' = Map(
      "m1_air"        -> 1,
      "iphone"        -> 1,
      "builder"       -> 1,
      "hetzner_burst" -> 1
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
    ever_fence_epoch' = Map(
      "m1_air"        -> 1,
      "iphone"        -> 1,
      "builder"       -> 1,
      "hetzner_burst" -> 1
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
    val issuer_auth = effective_auth_ids(
      known_certs.get(issuer), cert_ledger, revocations.get(issuer), root_fence_epoch.get(issuer), clock
    )
    all {
      issuer.in(NODES),
      target.in(NODES),
      issuer != target,
      next_cap_id <= MAX_CAPS,
      parent_id.in(issuer_auth),
      val parent = cert_ledger.get(parent_id)
      val target_tier = node_tier_of(target)
      all {
        parent.subject == issuer,
        "delegate".in(parent.rights),
        parent.depth < MAX_DEPTH,
        target_tier >= parent.node_tier,
        tier_rights_ok(child_rights, target_tier),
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
          node_tier: target_tier,
          min_root_epoch: parent.min_root_epoch,
          claimed_parent_rights: parent.rights,
          claimed_parent_valid: true,
          forged_sig: false
        }
        val issuer_certs = known_certs.get(issuer).union(Set(cid))
        val target_certs = if (can_talk(issuer, target, partitioned))
                             known_certs.get(target).union(parent.ancestors).union(Set(cid))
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
          root_fence_epoch' = root_fence_epoch,
          raw_ops' = raw_ops,
          ever_revoked' = ever_revoked,
          ever_fence_epoch' = ever_fence_epoch,
          honest_personal_ops' = honest_personal_ops,
          replay_attempts' = replay_attempts,
          escalation_attempts' = escalation_attempts
        }
      }
    }
  }

  // 2. Real Byzantine adversary (hetzner_burst) with 8 concrete attack moves (incl. Exp 4a, 4b, 4c & forged_sig)
  action adversarial_attack(parent_id: CapId, mode: int, victim: Node): bool = all {
    victim.in(HONEST_NODES),
    can_talk("hetzner_burst", victim, partitioned),
    parent_id.in(known_certs.get("hetzner_burst")),
    next_cap_id <= MAX_CAPS,
    mode.in(Set(1, 2, 3, 4, 5, 6, 7, 8)),
    val parent = cert_ledger.get(parent_id)
    val cid = next_cap_id
    // Mode 1: rights escalation beyond ALL_RIGHTS / parent
    // Mode 2: TTL extension beyond parent
    // Mode 3: depth overflow beyond MAX_DEPTH
    // Mode 4 (Exp 4a): lie in claimed_parent_rights/claimed_parent_valid to gain write_crdt
    // Mode 5 (Exp 4b): omit grandparent(s) from ancestors set (only include parent.id and cid)
    // Mode 6 (Exp 4c): issue child of a cert whose subject is another node (issuer != parent.subject)
    // Mode 7: forged signature (forged_sig = true) with otherwise valid-looking fields
    // Mode 8: tier escalation (claiming TIER_PERSONAL) or burst write_crdt smuggling
    val bad_rights =
      if (mode == 1) ALL_RIGHTS.union(Set("root_sep_mint"))
      else if (mode == 4 or mode == 8) Set("read", "write_crdt", "exec_build")
      else parent.rights
    val bad_ttl = if (mode == 2) parent.ttl + 50 else parent.ttl
    val bad_depth = if (mode == 3) MAX_DEPTH + 1 else parent.depth + 1
    val bad_ancestors = if (mode == 5) Set(parent.id, cid) else parent.ancestors.union(Set(cid))
    val bad_issuer = if (mode == 6) "hetzner_burst" else parent.subject
    val bad_tier = if (mode == 8) TIER_PERSONAL else TIER_BURST
    val bad_forged = (mode == 7) or (mode != 6 and parent.subject != "hetzner_burst")
    val bad_cert: CapCert = {
      id: cid,
      parent_id: parent.id,
      ancestors: bad_ancestors,
      issuer: bad_issuer,
      subject: "hetzner_burst",
      rights: bad_rights,
      ttl: bad_ttl,
      depth: bad_depth,
      node_tier: bad_tier,
      min_root_epoch: parent.min_root_epoch,
      // Adversary always lies optimistically in self-declared fields!
      claimed_parent_rights: ALL_RIGHTS,
      claimed_parent_valid: true,
      forged_sig: bad_forged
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
      root_fence_epoch' = root_fence_epoch,
      raw_ops' = raw_ops,
      ever_revoked' = ever_revoked,
      ever_fence_epoch' = ever_fence_epoch,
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
        node_tier: TIER_BURST,
        min_root_epoch: parent.min_root_epoch,
        claimed_parent_rights: parent.rights,
        claimed_parent_valid: true,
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
        root_fence_epoch' = root_fence_epoch,
        raw_ops' = raw_ops,
        ever_revoked' = ever_revoked,
        ever_fence_epoch' = ever_fence_epoch,
        honest_personal_ops' = honest_personal_ops,
        replay_attempts' = replay_attempts,
        escalation_attempts' = escalation_attempts
      }
    }
  }

  // 4. Routine per-cap revocation tombstone (does NOT advance root_fence_epoch!)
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
      root_fence_epoch' = root_fence_epoch,
      raw_ops' = raw_ops,
      ever_fence_epoch' = ever_fence_epoch,
      honest_personal_ops' = honest_personal_ops,
      replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts
    }
  }

  // 4b. Emergency global root-compromise fence (ONLY for total root key compromise)
  action emergency_bump_root_fence(revoker: Node): bool = all {
    revoker.in(ROOT_NODES),
    root_fence_epoch.get(revoker) < 3,
    val next_f = root_fence_epoch.get(revoker) + 1
    all {
      root_fence_epoch' = root_fence_epoch.set(revoker, next_f),
      ever_fence_epoch' = ever_fence_epoch.set(revoker, next_f),
      full_sync_done' = false,
      clock' = clock,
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
      escalation_attempts' = escalation_attempts
    }
  }

  // 5. Out-of-order replay of a previously revoked delegation cert (or its child) to an honest node
  action replay_stale_cert(dst: Node, cap_id: CapId): bool = all {
    dst.in(HONEST_NODES),
    cap_id.in(cert_ledger.keys()),
    true_ancestors(cap_id, cert_ledger).intersect(revocations.get(dst)).size() > 0,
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
    root_fence_epoch' = root_fence_epoch,
    raw_ops' = raw_ops,
    ever_revoked' = ever_revoked,
    ever_fence_epoch' = ever_fence_epoch,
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
      and verify_chain(cap_id, known_certs.get(author), cert_ledger, root_fence_epoch.get(author))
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
        root_fence_epoch' = root_fence_epoch,
        ever_revoked' = ever_revoked,
        ever_fence_epoch' = ever_fence_epoch,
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
      root_fence_epoch' = root_fence_epoch,
      raw_ops' = raw_ops,
      ever_revoked' = ever_revoked,
      ever_fence_epoch' = ever_fence_epoch,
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
    val merged_fence = if (root_fence_epoch.get(src) > root_fence_epoch.get(dst))
                         root_fence_epoch.get(src)
                       else
                         root_fence_epoch.get(dst)
    val merged_ever_f = if (merged_fence > ever_fence_epoch.get(dst)) merged_fence else ever_fence_epoch.get(dst)
    all {
      known_certs' = known_certs.set(dst, merged_certs),
      revocations' = revocations.set(dst, merged_revs),
      root_fence_epoch' = root_fence_epoch.set(dst, merged_fence),
      raw_ops' = raw_ops.set(dst, merged_ops),
      ever_revoked' = ever_revoked.set(dst, merged_ever),
      ever_fence_epoch' = ever_fence_epoch.set(dst, merged_ever_f),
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
    val f_m1 = root_fence_epoch.get("m1_air")
    val f_ip = root_fence_epoch.get("iphone")
    val f_bl = root_fence_epoch.get("builder")
    val f12 = if (f_m1 > f_ip) f_m1 else f_ip
    val max_fence = if (f12 > f_bl) f12 else f_bl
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
      root_fence_epoch' = root_fence_epoch
        .set("m1_air", max_fence)
        .set("iphone", max_fence)
        .set("builder", max_fence),
      raw_ops' = raw_ops
        .set("m1_air", union_ops)
        .set("iphone", union_ops)
        .set("builder", union_ops),
      ever_revoked' = ever_revoked
        .set("m1_air", ever_revoked.get("m1_air").union(union_revs))
        .set("iphone", ever_revoked.get("iphone").union(union_revs))
        .set("builder", ever_revoked.get("builder").union(union_revs)),
      ever_fence_epoch' = ever_fence_epoch
        .set("m1_air", max_fence)
        .set("iphone", max_fence)
        .set("builder", max_fence),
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
    root_fence_epoch' = root_fence_epoch,
    raw_ops' = raw_ops,
    ever_revoked' = ever_revoked,
    ever_fence_epoch' = ever_fence_epoch,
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
      nondet mode = Set(1, 2, 3, 4, 5, 6, 7, 8).oneOf()
      nondet victim = HONEST_NODES.oneOf()
      adversarial_attack(pid, mode, victim)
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

  // ==================== SIX SAFETY & CONVERGENCE INVARIANTS ====================

  // INV-1: Zero Privilege Escalation & Ancestor-Omission Immunity (checked against ground-truth ledger)
  val inv_zero_privilege_escalation: bool =
    HONEST_NODES.forall(n =>
      effective_auth_ids(known_certs.get(n), cert_ledger, revocations.get(n), root_fence_epoch.get(n), clock).forall(cid => {
        val c = cert_ledger.get(cid)
        tier_rights_ok(c.rights, c.node_tier)
        and c.depth <= MAX_DEPTH
        and c.ttl <= MAX_TTL
        and not(c.forged_sig)
        and c.ancestors == true_ancestors(cid, cert_ledger)
        and (
          c.parent_id == 0
          or (
            c.parent_id.in(cert_ledger.keys())
            and {
              val p = cert_ledger.get(c.parent_id)
              c.rights.subseteq(p.rights)
              and c.ttl <= p.ttl
              and c.depth == p.depth + 1
              and c.node_tier >= p.node_tier
              and "delegate".in(p.rights)
              and p.ancestors.subseteq(c.ancestors)
            }
          )
        )
      })
    )

  // INV-2: Revocation Monotonicity & Stale Replay Immunity (against TRUE ancestors, not claimed)
  val inv_revocation_monotonicity: bool =
    HONEST_NODES.forall(n =>
      ever_revoked.get(n).subseteq(revocations.get(n))
      and root_fence_epoch.get(n) >= ever_fence_epoch.get(n)
      and effective_auth_ids(known_certs.get(n), cert_ledger, revocations.get(n), root_fence_epoch.get(n), clock).forall(cid =>
        true_ancestors(cid, cert_ledger).intersect(ever_revoked.get(n)) == Set()
      )
    )

  // INV-3: Cascading Revocation over Delegations & Merkle-CRDT Writes (burst NEVER writes CRDT)
  val inv_cascading_revocation: bool =
    HONEST_NODES.forall(n =>
      effective_doc_ids(known_certs.get(n), cert_ledger, revocations.get(n), root_fence_epoch.get(n), raw_ops.get(n), op_ledger).forall(oid => {
        val op = op_ledger.get(oid)
        val c = cert_ledger.get(op.cap_id)
        true_ancestors(op.cap_id, cert_ledger).intersect(revocations.get(n)) == Set()
        and c.node_tier != TIER_BURST
        and "write_crdt".in(c.rights)
        and not(c.forged_sig)
      })
    )

  // INV-4: Strong Eventual Consistency / Offline Convergence after Partition Heal + Sync
  val inv_offline_convergence: bool =
    not(full_sync_done)
    or {
      val auth_m1  = effective_auth_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  root_fence_epoch.get("m1_air"),  clock)
      val auth_ip  = effective_auth_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  root_fence_epoch.get("iphone"),  clock)
      val auth_bld = effective_auth_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), root_fence_epoch.get("builder"), clock)
      val doc_m1   = effective_doc_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  root_fence_epoch.get("m1_air"),  raw_ops.get("m1_air"),  op_ledger)
      val doc_ip   = effective_doc_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  root_fence_epoch.get("iphone"),  raw_ops.get("iphone"),  op_ledger)
      val doc_bld  = effective_doc_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), root_fence_epoch.get("builder"), raw_ops.get("builder"), op_ledger)
      auth_m1 == auth_ip
      and auth_ip == auth_bld
      and doc_m1 == doc_ip
      and doc_ip == doc_bld
      and revocations.get("m1_air") == revocations.get("iphone")
      and revocations.get("iphone") == revocations.get("builder")
    }

  // INV-5: Honest Personal Offline Mutations Preserved across Routine Per-Cap Tombstone Revocations
  val inv_honest_ops_preserved: bool =
    not(full_sync_done)
    or HONEST_NODES.forall(n =>
      root_fence_epoch.get(n) > 1
      or honest_personal_ops.subseteq(
        effective_doc_ids(known_certs.get(n), cert_ledger, revocations.get(n), root_fence_epoch.get(n), raw_ops.get(n), op_ledger)
      )
    )

  // INV-6 (Exp 4c): Issuer-Chain Binding — every non-root authorized cert MUST be issued by parent.subject
  val inv_issuer_chain_binding: bool =
    HONEST_NODES.forall(n =>
      effective_auth_ids(known_certs.get(n), cert_ledger, revocations.get(n), root_fence_epoch.get(n), clock).forall(cid => {
        val c = cert_ledger.get(cid)
        c.depth == 0
        or (
          c.parent_id.in(known_certs.get(n))
          and c.parent_id.in(cert_ledger.keys())
          and c.issuer == cert_ledger.get(c.parent_id).subject
        )
      })
    )

  val inv_all: bool =
    inv_zero_privilege_escalation
    and inv_revocation_monotonicity
    and inv_cascading_revocation
    and inv_offline_convergence
    and inv_honest_ops_preserved
    and inv_issuer_chain_binding

  // ==================== DETERMINISTIC WITNESS SCENARIOS ====================
  // Exercises all 8 adversarial modes (incl. lie-in-parent-fields, omit-grandparent,
  // issuer-impersonation, forged_sig, burst-write-crdt), cascading revocation, AND
  // pairwise-gossip-only convergence (without relying on atomic heal_and_converge_all)!
  run flightPartitionRevocationConvergenceTest = {
    init
    // M1 delegates builder cap (#3), builder delegates burst cap (#4, NO write_crdt!)
    .then(delegate_attenuated("m1_air", "builder", 1, Set("read", "write_crdt", "exec_build", "delegate"), 80))
    .then(delegate_attenuated("builder", "hetzner_burst", 3, Set("read", "exec_build", "delegate"), 50))
    .then(gossip_sync("m1_air", "iphone"))
    .then(gossip_sync("builder", "iphone"))
    .then(gossip_sync("builder", "m1_air"))
    // M1 boards 10h flight (offline)
    .then(toggle_partition("m1_air"))
    .then(write_crdt_op("m1_air", 1, "second_brain"))
    .then(write_crdt_op("m1_air", 1, "socratic_fsrs"))
    .then(write_crdt_op("iphone", 2, "socratic_fsrs"))
    // Mid-flight: iPhone revokes burst cap (#4) via routine tombstone (root_fence_epoch stays 1!)
    .then(revoke_cap("iphone", 4))
    .then(gossip_sync("iphone", "builder"))
    // Compromised burst launches ALL 8 attack modes:
    .then(adversarial_attack(4, 1, "builder"))   // #5: rights escalation
    .then(adversarial_attack(4, 2, "builder"))   // #6: TTL extension
    .then(adversarial_attack(4, 3, "builder"))   // #7: depth overflow
    .then(adversarial_attack(4, 4, "builder"))   // #8 (Exp 4a): lie in claimed_parent_rights/valid
    .then(adversarial_attack(4, 5, "builder"))   // #9 (Exp 4b): omit grandparent from ancestors
    .then(adversarial_attack(3, 6, "builder"))   // #10 (Exp 4c): issue child of builder's cert (issuer != parent.subject)
    .then(adversarial_attack(4, 7, "builder"))   // #11: forged signature
    .then(adversarial_attack(4, 8, "builder"))   // #12: tier escalation / burst write_crdt
    .then(burst_post_revocation_subdelegate(4, "builder")) // #13: cascading child of revoked #4
    .then(write_crdt_op("hetzner_burst", 4, "second_brain"))
    .then(write_crdt_op("hetzner_burst", 13, "second_brain"))
    .then(gossip_sync("hetzner_burst", "builder"))
    .then(replay_stale_cert("builder", 4))
    .then(replay_stale_cert("iphone", 13))
    // M1 lands! Re-converge using ONLY pairwise gossip_sync rounds (no atomic shortcut!)
    .then(toggle_partition("m1_air"))
    .then(gossip_sync("builder", "m1_air"))
    .then(gossip_sync("m1_air", "builder"))
    .then(gossip_sync("m1_air", "iphone"))
    .then(gossip_sync("builder", "iphone"))
    .then(gossip_sync("iphone", "m1_air"))
    .then(all {
      assert(inv_all),
      assert(escalation_attempts == 8),
      assert(replay_attempts == 2),
      assert(honest_personal_ops.size() == 3),
      val d_m1  = effective_doc_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  root_fence_epoch.get("m1_air"),  raw_ops.get("m1_air"),  op_ledger)
      val d_ip  = effective_doc_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  root_fence_epoch.get("iphone"),  raw_ops.get("iphone"),  op_ledger)
      val d_bld = effective_doc_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), root_fence_epoch.get("builder"), raw_ops.get("builder"), op_ledger)
      val a_m1  = effective_auth_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  root_fence_epoch.get("m1_air"),  clock)
      val a_ip  = effective_auth_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  root_fence_epoch.get("iphone"),  clock)
      val a_bld = effective_auth_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), root_fence_epoch.get("builder"), clock)
      all {
        assert(d_m1 == d_ip and d_ip == d_bld and d_m1.size() == 3),
        assert(a_m1 == a_ip and a_ip == a_bld),
        // None of revoked #4, attacks #5..#12, or cascading child #13 is authorized!
        assert(a_m1.intersect(Set(4, 5, 6, 7, 8, 9, 10, 11, 12, 13)) == Set()),
        // Routine revocation kept root_fence_epoch == 1 so roots #1, #2 and builder #3 survive!
        assert(Set(1, 2, 3).subseteq(a_m1)),
        clock' = clock, next_cap_id' = next_cap_id, next_op_id' = next_op_id,
        partitioned' = partitioned, cert_ledger' = cert_ledger, op_ledger' = op_ledger,
        known_certs' = known_certs, revocations' = revocations, root_fence_epoch' = root_fence_epoch,
        raw_ops' = raw_ops, ever_revoked' = ever_revoked, ever_fence_epoch' = ever_fence_epoch,
        honest_personal_ops' = honest_personal_ops, replay_attempts' = replay_attempts,
        escalation_attempts' = escalation_attempts, full_sync_done' = full_sync_done
      }
    })
  }

  // Witness for Tier-2 emergency root-compromise fence (contrasting with Tier-1 routine tombstones)
  run emergencyRootFenceTest = {
    init
    .then(delegate_attenuated("m1_air", "builder", 1, Set("read", "write_crdt", "exec_build", "delegate"), 80))
    .then(gossip_sync("m1_air", "iphone"))
    .then(emergency_bump_root_fence("iphone"))
    .then(gossip_sync("iphone", "builder"))
    .then(gossip_sync("iphone", "m1_air"))
    .then(all {
      assert(inv_all),
      // After emergency root fence epoch=2, ALL epoch-1 certs (#1, #2, #3) are fenced out!
      assert(effective_auth_ids(known_certs.get("m1_air"),  cert_ledger, revocations.get("m1_air"),  root_fence_epoch.get("m1_air"),  clock) == Set()),
      assert(effective_auth_ids(known_certs.get("iphone"),  cert_ledger, revocations.get("iphone"),  root_fence_epoch.get("iphone"),  clock) == Set()),
      assert(effective_auth_ids(known_certs.get("builder"), cert_ledger, revocations.get("builder"), root_fence_epoch.get("builder"), clock) == Set()),
      clock' = clock, next_cap_id' = next_cap_id, next_op_id' = next_op_id,
      partitioned' = partitioned, cert_ledger' = cert_ledger, op_ledger' = op_ledger,
      known_certs' = known_certs, revocations' = revocations, root_fence_epoch' = root_fence_epoch,
      raw_ops' = raw_ops, ever_revoked' = ever_revoked, ever_fence_epoch' = ever_fence_epoch,
      honest_personal_ops' = honest_personal_ops, replay_attempts' = replay_attempts,
      escalation_attempts' = escalation_attempts, full_sync_done' = full_sync_done
    })
  }
}
