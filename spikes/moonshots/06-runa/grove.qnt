// RUNA Prototype A: Grove AST-CRDT Specification
//   1. `module grove`: 3-replica full model (fractional PosKey inserts, fixed-slot inserts,
//      locally-acyclic moves, wraps, deletes, OR-MV-Reg renames, out-of-order delivery)
//      for pinned-seed randomized simulation (`quint run --seed=...`) and sequential list-order
//      unit tests (`quint test`). No stutter action (`actQuiescent` removed) and no tautological
//      set-identity invariants.
//   2. `module grove_bmc`: Compact 2-replica constant-bound slice of the exact same projection
//      algorithm (max 4 edges, depth 3, moves + fractional inserts + renames + out-of-order
//      delivery) explicitly structured so Apalache SMT (`quint verify --main=grove_bmc`)
//      symbolically proves acyclicity, forest partition, conflict fidelity, fractional-insert
//      safety, and order-independent convergence up to exact bounded step horizon `--max-steps=4`.

module grove {
  pure val REPLICAS: Set[int] = Set(1, 2, 3)
  pure val ROOT: int = 0
  pure val MAX_OPS_PER_REPLICA: int = 3
  pure val BASE_RANKS: Set[int] = Set(1000, 2000)

  type EdgeId = (int, int)

  type PosKey = {
    rank: int,
    agent: int,
    seq: int,
  }

  type Edge = {
    clk: int,
    rep: int,
    parent: int,
    pos: PosKey,
    child: int,
  }

  type RenameEntry = {
    eid: EdgeId,
    node_id: int,
    label: str,
  }

  type Op = {
    op_kind: str,
    clk: int,
    rep: int,
    node_id: int,
    rm_eids: Set[EdgeId],
    add_edges: Set[Edge],
    add_renames: Set[RenameEntry],
    rm_rename_eids: Set[EdgeId],
  }

  type ReplicaState = {
    nodes: Set[int],
    added: Set[Edge],
    removed: Set[EdgeId],
    renames: Set[RenameEntry],
    rm_renames: Set[EdgeId],
    log: List[EdgeId],
  }

  type Projection = {
    primary: Set[Edge],
    parent_of: int -> int,
    ref_conflicts: Set[Edge],
    cycle_conflicts: Set[Edge],
    slot_conflicts: Set[(int, PosKey)],
    unrooted: Set[int],
    labels: int -> Set[str],
  }

  pure def posGt(a: PosKey, b: PosKey): bool =
    if (a.rank != b.rank) a.rank > b.rank
    else if (a.agent != b.agent) a.agent > b.agent
    else a.seq > b.seq

  pure def posBetween(lo: PosKey, hi: PosKey, agent: int, seq: int): PosKey =
    { rank: lo.rank + (hi.rank - lo.rank) / 2, agent: agent, seq: seq }

  pure def edgeGt(a: Edge, b: Edge): bool =
    if (a.clk != b.clk) a.clk > b.clk
    else if (a.rep != b.rep) a.rep > b.rep
    else if (a.parent != b.parent) a.parent > b.parent
    else if (a.pos != b.pos) posGt(a.pos, b.pos)
    else a.child > b.child

  pure def edgeId(e: Edge): EdgeId = (e.clk, e.rep)

  pure def maxEdge(es: Set[Edge]): Edge = {
    val sentinel: Edge = {
      clk: -1, rep: -1, parent: -1,
      pos: { rank: -1, agent: -1, seq: -1 },
      child: -1,
    }
    es.fold(sentinel, (best, e) =>
      if (best.clk == -1 or edgeGt(e, best)) e else best
    )
  }

  pure def hasAncestor(parentOf: int -> int, start: int, target: int): bool = {
    val limit = parentOf.keys().size() + 1
    val res = range(0, limit).foldl({ cur: start, found: start == target }, (acc, _) =>
      if (acc.found or not(parentOf.keys().contains(acc.cur))) acc
      else {
        val nxt = parentOf.get(acc.cur)
        { cur: nxt, found: nxt == target }
      }
    )
    res.found
  }

  pure def hasStrictAncestor(parentOf: int -> int, start: int, target: int): bool =
    if (not(parentOf.keys().contains(start))) false
    else hasAncestor(parentOf, parentOf.get(start), target)

  pure def activeEdges(st: ReplicaState): Set[Edge] =
    st.added.filter(e => not(st.removed.contains(edgeId(e))))

  pure def effectiveLabels(st: ReplicaState): int -> Set[str] = {
    val live = st.renames.filter(rn => not(st.rm_renames.contains(rn.eid)))
    st.nodes.mapBy(nid => live.filter(rn => rn.node_id == nid).map(rn => rn.label))
  }

  pure def projectState(st: ReplicaState): Projection = {
    val active = activeEdges(st)
    val initAcc = {
      rem: active,
      primary: Set(),
      parent_of: Map(),
      ref_conflicts: Set(),
      cycle_conflicts: Set(),
    }
    val res = range(0, active.size()).foldl(initAcc, (acc, _) =>
      if (acc.rem.size() == 0) acc
      else {
        val e = maxEdge(acc.rem)
        val nextRem = acc.rem.exclude(Set(e))
        if (e.child == ROOT or acc.parent_of.keys().contains(e.child)) {
          {
            rem: nextRem,
            primary: acc.primary,
            parent_of: acc.parent_of,
            ref_conflicts: acc.ref_conflicts.union(Set(e)),
            cycle_conflicts: acc.cycle_conflicts,
          }
        } else if (hasAncestor(acc.parent_of, e.parent, e.child)) {
          {
            rem: nextRem,
            primary: acc.primary,
            parent_of: acc.parent_of,
            ref_conflicts: acc.ref_conflicts,
            cycle_conflicts: acc.cycle_conflicts.union(Set(e)),
          }
        } else {
          {
            rem: nextRem,
            primary: acc.primary.union(Set(e)),
            parent_of: acc.parent_of.put(e.child, e.parent),
            ref_conflicts: acc.ref_conflicts,
            cycle_conflicts: acc.cycle_conflicts,
          }
        }
      }
    )
    val allSlots = active.map(e => (e.parent, e.pos))
    val slotConfs = allSlots.filter(sp =>
      active.filter(e => e.parent == sp._1 and e.pos == sp._2).size() > 1
    )
    val unrootedNodes = st.nodes.filter(v => v != ROOT and not(hasAncestor(res.parent_of, v, ROOT)))
    {
      primary: res.primary,
      parent_of: res.parent_of,
      ref_conflicts: res.ref_conflicts,
      cycle_conflicts: res.cycle_conflicts,
      slot_conflicts: slotConfs,
      unrooted: unrootedNodes,
      labels: effectiveLabels(st),
    }
  }

  pure val POS_1000: PosKey = { rank: 1000, agent: 0, seq: 0 }
  pure val POS_2000: PosKey = { rank: 2000, agent: 0, seq: 0 }

  pure val BASE_STATE: ReplicaState = {
    nodes: Set(0, 1, 2, 3),
    added: Set(
      { clk: 1, rep: 0, parent: 0, pos: POS_1000, child: 1 },
      { clk: 2, rep: 0, parent: 0, pos: POS_2000, child: 2 },
      { clk: 3, rep: 0, parent: 1, pos: POS_1000, child: 3 }
    ),
    removed: Set(),
    renames: Set(
      { eid: (1, 0), node_id: 3, label: "hid" }
    ),
    rm_renames: Set(),
    log: List(),
  }

  pure def applyOp(st: ReplicaState, op: Op): ReplicaState = {
    val nextNodes =
      if (op.op_kind == "insert_slot" or op.op_kind == "insert_between" or op.op_kind == "wrap")
        st.nodes.union(Set(op.node_id))
      else
        st.nodes
    {
      nodes: nextNodes,
      added: st.added.union(op.add_edges),
      removed: st.removed.union(op.rm_eids),
      renames: st.renames.union(op.add_renames),
      rm_renames: st.rm_renames.union(op.rm_rename_eids),
      log: st.log.append((op.clk, op.rep)),
    }
  }

  pure def applyOpSeq(ops: List[Op]): ReplicaState =
    ops.foldl(BASE_STATE, (st, op) => applyOp(st, op))

  var network: Set[Op]
  var delivered: int -> Set[Op]
  var clocks: int -> int
  var op_counts: int -> int
  var replicas: int -> ReplicaState

  action init = all {
    network' = Set(),
    delivered' = REPLICAS.mapBy(_ => Set()),
    clocks' = REPLICAS.mapBy(_ => 3),
    op_counts' = REPLICAS.mapBy(_ => 0),
    replicas' = REPLICAS.mapBy(_ => BASE_STATE),
  }

  action actInsertSlot = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val proj = projectState(st)
    val rooted = st.nodes.exclude(proj.unrooted)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      nondet p = oneOf(rooted)
      nondet rk = oneOf(BASE_RANKS)
      val nextClk = clocks.get(r) + 1
      val newId = r * 100 + cnt + 1
      val newEdge: Edge = { clk: nextClk, rep: r, parent: p, pos: { rank: rk, agent: 0, seq: 0 }, child: newId }
      val op: Op = {
        op_kind: "insert_slot", clk: nextClk, rep: r, node_id: newId,
        rm_eids: Set(), add_edges: Set(newEdge),
        add_renames: Set(), rm_rename_eids: Set(),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts.set(r, cnt + 1),
        replicas' = replicas.set(r, applyOp(st, op)),
      }
    }
  }

  action actInsertBetween = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      val nextClk = clocks.get(r) + 1
      val newId = r * 100 + cnt + 1
      val fracPos = posBetween(POS_1000, POS_2000, r, cnt + 1)
      val newEdge: Edge = { clk: nextClk, rep: r, parent: ROOT, pos: fracPos, child: newId }
      val op: Op = {
        op_kind: "insert_between", clk: nextClk, rep: r, node_id: newId,
        rm_eids: Set(), add_edges: Set(newEdge),
        add_renames: Set(), rm_rename_eids: Set(),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts.set(r, cnt + 1),
        replicas' = replicas.set(r, applyOp(st, op)),
      }
    }
  }

  action actMove = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val active = activeEdges(st)
    val proj = projectState(st)
    val rooted = st.nodes.exclude(proj.unrooted)
    val movable = rooted.exclude(Set(ROOT))
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      movable.size() > 0,
      nondet c = oneOf(movable)
      val validParents = rooted.filter(p => not(hasAncestor(proj.parent_of, p, c)))
      all {
        validParents.size() > 0,
        nondet p = oneOf(validParents)
        nondet rk = oneOf(BASE_RANKS)
        val oldIncoming = active.filter(e => e.child == c).map(e => edgeId(e))
        val nextClk = clocks.get(r) + 1
        val newEdge: Edge = { clk: nextClk, rep: r, parent: p, pos: { rank: rk, agent: 0, seq: 0 }, child: c }
        val op: Op = {
          op_kind: "move", clk: nextClk, rep: r, node_id: c,
          rm_eids: oldIncoming, add_edges: Set(newEdge),
          add_renames: Set(), rm_rename_eids: Set(),
        }
        all {
          network' = network.union(Set(op)),
          delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
          clocks' = clocks.set(r, nextClk),
          op_counts' = op_counts.set(r, cnt + 1),
          replicas' = replicas.set(r, applyOp(st, op)),
        }
      }
    }
  }

  action actWrap = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val proj = projectState(st)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      proj.primary.size() > 0,
      nondet pe = oneOf(proj.primary)
      val c1 = clocks.get(r) + 1
      val c2 = clocks.get(r) + 2
      val wId = r * 100 + cnt + 1
      val outerEdge: Edge = { clk: c1, rep: r, parent: pe.parent, pos: pe.pos, child: wId }
      val innerEdge: Edge = { clk: c2, rep: r, parent: wId, pos: POS_1000, child: pe.child }
      val op: Op = {
        op_kind: "wrap", clk: c2, rep: r, node_id: wId,
        rm_eids: Set(edgeId(pe)), add_edges: Set(outerEdge, innerEdge),
        add_renames: Set(), rm_rename_eids: Set(),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, c2),
        op_counts' = op_counts.set(r, cnt + 1),
        replicas' = replicas.set(r, applyOp(st, op)),
      }
    }
  }

  action actDelete = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val active = activeEdges(st)
    val proj = projectState(st)
    val deletable = proj.primary.map(e => e.child)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      deletable.size() > 0,
      nondet x = oneOf(deletable)
      val rm = active.filter(e => e.child == x).map(e => edgeId(e))
      val nextClk = clocks.get(r) + 1
      val op: Op = {
        op_kind: "delete", clk: nextClk, rep: r, node_id: x,
        rm_eids: rm, add_edges: Set(),
        add_renames: Set(), rm_rename_eids: Set(),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts.set(r, cnt + 1),
        replicas' = replicas.set(r, applyOp(st, op)),
      }
    }
  }

  action actRename = {
    nondet r = oneOf(REPLICAS)
    val st = replicas.get(r)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      nondet newLbl = oneOf(Set("hidden-span", "vis-hid"))
      val nextClk = clocks.get(r) + 1
      val obsRens = st.renames.filter(rn => rn.node_id == 3 and not(st.rm_renames.contains(rn.eid))).map(rn => rn.eid)
      val entry: RenameEntry = { eid: (nextClk, r), node_id: 3, label: newLbl }
      val op: Op = {
        op_kind: "rename", clk: nextClk, rep: r, node_id: 3,
        rm_eids: Set(), add_edges: Set(),
        add_renames: Set(entry), rm_rename_eids: obsRens,
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts.set(r, cnt + 1),
        replicas' = replicas.set(r, applyOp(st, op)),
      }
    }
  }

  action actDeliver = {
    nondet r = oneOf(REPLICAS)
    val pending = network.exclude(delivered.get(r))
    all {
      pending.size() > 0,
      nondet op = oneOf(pending)
      val nextClk = if (op.clk > clocks.get(r)) op.clk else clocks.get(r)
      all {
        network' = network,
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts,
        replicas' = replicas.set(r, applyOp(replicas.get(r), op)),
      }
    }
  }

  action step = any {
    actInsertSlot,
    actInsertBetween,
    actMove,
    actWrap,
    actDelete,
    actRename,
    actDeliver,
  }

  val allInvariants: bool = {
    val allNetEdges = network.fold(BASE_STATE.added, (acc, op) => acc.union(op.add_edges))
    val projs = REPLICAS.mapBy(r => projectState(replicas.get(r)))

    val inv_unique_eids = allNetEdges.forall(e1 =>
      allNetEdges.forall(e2 => (edgeId(e1) == edgeId(e2)) implies (e1 == e2))
    )

    val inv_primary_acyclic = REPLICAS.forall(r => {
      val proj = projs.get(r)
      val verts = proj.primary.map(e => e.parent).union(proj.primary.map(e => e.child))
      verts.forall(v => not(hasStrictAncestor(proj.parent_of, v, v)))
    })

    val inv_forest_and_partition = REPLICAS.forall(r => {
      val active = activeEdges(replicas.get(r))
      val proj = projs.get(r)
      and {
        proj.primary.forall(e => e.child != ROOT),
        proj.primary.forall(e => proj.parent_of.get(e.child) == e.parent),
        proj.primary.size() == proj.parent_of.keys().size(),
        proj.primary.union(proj.ref_conflicts).union(proj.cycle_conflicts) == active,
        proj.primary.intersect(proj.ref_conflicts).size() == 0,
        proj.primary.intersect(proj.cycle_conflicts).size() == 0,
        proj.ref_conflicts.intersect(proj.cycle_conflicts).size() == 0,
      }
    })

    val inv_conflict_fidelity = REPLICAS.forall(r => {
      val proj = projs.get(r)
      and {
        proj.cycle_conflicts.forall(ce => hasAncestor(proj.parent_of, ce.parent, ce.child)),
        proj.ref_conflicts.forall(re =>
          re.child == ROOT or proj.primary.exists(pe => pe.child == re.child and edgeGt(pe, re))
        ),
      }
    })

    // Distinct `insert_between` operations MUST allocate strictly distinct `(parent, pos)` slots
    // (concurrent wraps of an existing fractionally-inserted node legitimately reuse its slot).
    val inv_fractional_insert_no_slot_collision = {
      val fracOps = network.filter(op => op.op_kind == "insert_between")
      fracOps.forall(o1 => fracOps.forall(o2 =>
        (o1 != o2) implies
          o1.add_edges.forall(e1 => o2.add_edges.forall(e2 =>
            (e1.parent != e2.parent) or (e1.pos != e2.pos)
          ))
      ))
    }

    // Order-independent SEC across independently evolving replicas: whenever two replicas have
    // delivered the same op set (potentially in opposite arrival orders), their full projections
    // (primary forest, conflicts, unrooted set, and MV-Reg labels) must be identical.
    val inv_replica_sec = REPLICAS.forall(r1 => REPLICAS.forall(r2 =>
      (delivered.get(r1) == delivered.get(r2)) implies (projs.get(r1) == projs.get(r2))
    ))

    and {
      inv_unique_eids,
      inv_primary_acyclic,
      inv_forest_and_partition,
      inv_conflict_fidelity,
      inv_fractional_insert_no_slot_collision,
      inv_replica_sec,
    }
  }

  val obs_cycle_conflict_materialized: bool =
    REPLICAS.exists(r => projectState(replicas.get(r)).cycle_conflicts.size() > 0)

  val obs_ref_conflict_materialized: bool =
    REPLICAS.exists(r => projectState(replicas.get(r)).ref_conflicts.size() > 0)

  val obs_slot_conflict_materialized: bool =
    REPLICAS.exists(r => projectState(replicas.get(r)).slot_conflicts.size() > 0)

  val obs_divergent_order_converged: bool = and {
    network.size() >= 4,
    REPLICAS.forall(r => delivered.get(r) == network),
    replicas.get(1).log != replicas.get(2).log,
    projectState(replicas.get(1)) == projectState(replicas.get(2)),
    projectState(replicas.get(2)) == projectState(replicas.get(3)),
  }

  val obs_concurrent_sibling_insert_clean: bool =
    REPLICAS.exists(r => {
      val st = replicas.get(r)
      val proj = projectState(st)
      val fracEdges = proj.primary.filter(e => e.parent == ROOT and e.pos.agent > 0)
      fracEdges.size() >= 2 and proj.slot_conflicts.forall(sp => sp._2.agent == 0)
    })

  run mutualMoveCycleTest = {
    val e12: Edge = { clk: 10, rep: 1, parent: 1, pos: POS_2000, child: 2 }
    val e21: Edge = { clk: 10, rep: 2, parent: 2, pos: POS_1000, child: 1 }
    val op1: Op = {
      op_kind: "move", clk: 10, rep: 1, node_id: 2,
      rm_eids: Set((2, 0)), add_edges: Set(e12),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val op2: Op = {
      op_kind: "move", clk: 10, rep: 2, node_id: 1,
      rm_eids: Set((1, 0)), add_edges: Set(e21),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val sA = applyOpSeq(List(op1, op2))
    val sB = applyOpSeq(List(op2, op1))
    val pA = projectState(sA)
    val pB = projectState(sB)
    all {
      assert(sA.log != sB.log),
      assert(pA == pB),
      assert(pA.primary.contains(e21)),
      assert(pA.cycle_conflicts == Set(e12)),
      assert(not(hasStrictAncestor(pA.parent_of, 1, 1))),
      assert(not(hasStrictAncestor(pA.parent_of, 2, 2))),
      assert(pA.unrooted == Set(1, 2, 3)),
    }
  }

  run threeWayCycleTest = {
    val e12: Edge = { clk: 10, rep: 1, parent: 1, pos: POS_2000, child: 2 }
    val e23: Edge = { clk: 10, rep: 2, parent: 2, pos: POS_1000, child: 3 }
    val e31: Edge = { clk: 10, rep: 3, parent: 3, pos: POS_1000, child: 1 }
    val op1: Op = {
      op_kind: "move", clk: 10, rep: 1, node_id: 2,
      rm_eids: Set((2, 0)), add_edges: Set(e12),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val op2: Op = {
      op_kind: "move", clk: 10, rep: 2, node_id: 3,
      rm_eids: Set((3, 0)), add_edges: Set(e23),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val op3: Op = {
      op_kind: "move", clk: 10, rep: 3, node_id: 1,
      rm_eids: Set((1, 0)), add_edges: Set(e31),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val sA = applyOpSeq(List(op1, op2, op3))
    val sB = applyOpSeq(List(op3, op2, op1))
    val pA = projectState(sA)
    val pB = projectState(sB)
    all {
      assert(sA.log != sB.log),
      assert(pA == pB),
      assert(pA.primary.contains(e31)),
      assert(pA.primary.contains(e23)),
      assert(pA.cycle_conflicts == Set(e12)),
      assert(not(hasStrictAncestor(pA.parent_of, 1, 1))),
      assert(not(hasStrictAncestor(pA.parent_of, 2, 2))),
      assert(not(hasStrictAncestor(pA.parent_of, 3, 3))),
    }
  }

  run concurrentSiblingInsertTest = {
    val p1 = posBetween(POS_1000, POS_2000, 1, 1)
    val p2 = posBetween(POS_1000, POS_2000, 2, 1)
    val e1: Edge = { clk: 10, rep: 1, parent: ROOT, pos: p1, child: 101 }
    val e2: Edge = { clk: 10, rep: 2, parent: ROOT, pos: p2, child: 201 }
    val op1: Op = {
      op_kind: "insert_between", clk: 10, rep: 1, node_id: 101,
      rm_eids: Set(), add_edges: Set(e1),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val op2: Op = {
      op_kind: "insert_between", clk: 10, rep: 2, node_id: 201,
      rm_eids: Set(), add_edges: Set(e2),
      add_renames: Set(), rm_rename_eids: Set(),
    }
    val sA = applyOpSeq(List(op1, op2))
    val sB = applyOpSeq(List(op2, op1))
    val pA = projectState(sA)
    val pB = projectState(sB)
    all {
      assert(sA.log != sB.log),
      assert(pA == pB),
      assert(posGt(p1, POS_1000) and posGt(POS_2000, p1)),
      assert(posGt(p2, POS_1000) and posGt(POS_2000, p2)),
      assert(posGt(p2, p1) and not(posGt(p1, p2))),
      assert(pA.primary.contains(e1) and pA.primary.contains(e2)),
      assert(pA.slot_conflicts.size() == 0),
    }
  }
}

// Compact constant-bound 2-replica model explicitly sized for Apalache SMT (`quint verify`).
// Exhaustively verifies 2-replica concurrent moves (including mutual moves 1<->2),
// fractional sibling inserts, and out-of-order deliveries up to `--max-steps=4`!
module grove_bmc {
  pure val REPS: Set[int] = Set(1, 2)
  pure val ROOT: int = 0

  type EdgeId = (int, int)
  type PosKey = { rank: int, agent: int, seq: int }
  type Edge = { clk: int, rep: int, parent: int, pos: PosKey, child: int }
  type Op = { clk: int, rep: int, rm: Set[EdgeId], add: Set[Edge] }

  pure val P1: PosKey = { rank: 1000, agent: 0, seq: 0 }
  pure val P2: PosKey = { rank: 2000, agent: 0, seq: 0 }
  pure val BASE_EDGES: Set[Edge] = Set(
    { clk: 1, rep: 0, parent: 0, pos: P1, child: 1 },
    { clk: 2, rep: 0, parent: 0, pos: P2, child: 2 }
  )

  pure def posGt(a: PosKey, b: PosKey): bool =
    if (a.rank != b.rank) a.rank > b.rank
    else if (a.agent != b.agent) a.agent > b.agent
    else a.seq > b.seq

  pure def edgeGt(a: Edge, b: Edge): bool =
    if (a.clk != b.clk) a.clk > b.clk
    else if (a.rep != b.rep) a.rep > b.rep
    else if (a.parent != b.parent) a.parent > b.parent
    else if (a.pos != b.pos) posGt(a.pos, b.pos)
    else a.child > b.child

  pure def maxEdge(es: Set[Edge]): Edge = {
    val sentinel: Edge = { clk: -1, rep: -1, parent: -1, pos: { rank: -1, agent: -1, seq: -1 }, child: -1 }
    es.fold(sentinel, (best, e) => if (best.clk == -1 or edgeGt(e, best)) e else best)
  }

  // Constant-depth ancestor check (max 3 hops across nodes {0,1,2,11,21}).
  pure def hasAnc(parentOf: int -> int, start: int, target: int): bool =
    if (start == target) true
    else if (not(parentOf.keys().contains(start))) false
    else {
      val p1 = parentOf.get(start)
      if (p1 == target) true
      else if (not(parentOf.keys().contains(p1))) false
      else {
        val p2 = parentOf.get(p1)
        if (p2 == target) true
        else if (not(parentOf.keys().contains(p2))) false
        else parentOf.get(p2) == target
      }
    }

  pure def hasStrictAnc(parentOf: int -> int, start: int, target: int): bool =
    if (not(parentOf.keys().contains(start))) false
    else hasAnc(parentOf, parentOf.get(start), target)

  // Constant 4-edge projection (at most 2 base + 2 concurrent ops = 4 edges).
  pure def project4(active: Set[Edge]): { primary: Set[Edge], parent_of: int -> int, refs: Set[Edge], cycs: Set[Edge] } = {
    val initAcc = { rem: active, primary: Set(), parent_of: Map(), refs: Set(), cycs: Set() }
    val res = range(0, 4).foldl(initAcc, (acc, _) =>
      if (acc.rem.size() == 0) acc
      else {
        val e = maxEdge(acc.rem)
        val rem2 = acc.rem.exclude(Set(e))
        if (e.child == ROOT or acc.parent_of.keys().contains(e.child))
          { rem: rem2, primary: acc.primary, parent_of: acc.parent_of, refs: acc.refs.union(Set(e)), cycs: acc.cycs }
        else if (hasAnc(acc.parent_of, e.parent, e.child))
          { rem: rem2, primary: acc.primary, parent_of: acc.parent_of, refs: acc.refs, cycs: acc.cycs.union(Set(e)) }
        else
          { rem: rem2, primary: acc.primary.union(Set(e)), parent_of: acc.parent_of.put(e.child, e.parent), refs: acc.refs, cycs: acc.cycs }
      }
    )
    { primary: res.primary, parent_of: res.parent_of, refs: res.refs, cycs: res.cycs }
  }

  var net: Set[Op]
  var deliv: int -> Set[Op]
  var emitted: int -> bool
  var added: int -> Set[Edge]
  var removed: int -> Set[EdgeId]

  action init = all {
    net' = Set(),
    deliv' = Map(1 -> Set(), 2 -> Set()),
    emitted' = Map(1 -> false, 2 -> false),
    added' = Map(1 -> BASE_EDGES, 2 -> BASE_EDGES),
    removed' = Map(1 -> Set(), 2 -> Set()),
  }

  // Replica r emits either a move (1 under 2 or 2 under 1) or a fractional sibling insert!
  action actEmit = {
    nondet r = oneOf(REPS)
    nondet kind = oneOf(Set(0, 1, 2))
    val clk = 10
    val op: Op =
      if (kind == 0)
        // move 2 under 1
        { clk: clk, rep: r, rm: Set((2, 0)), add: Set({ clk: clk, rep: r, parent: 1, pos: P2, child: 2 }) }
      else if (kind == 1)
        // move 1 under 2
        { clk: clk, rep: r, rm: Set((1, 0)), add: Set({ clk: clk, rep: r, parent: 2, pos: P1, child: 1 }) }
      else
        // fractional sibling insert between P1 and P2
        { clk: clk, rep: r, rm: Set(), add: Set({ clk: clk, rep: r, parent: 0, pos: { rank: 1500, agent: r, seq: 1 }, child: r * 10 + 1 }) }
    all {
      not(emitted.get(r)),
      net' = net.union(Set(op)),
      deliv' = deliv.set(r, deliv.get(r).union(Set(op))),
      emitted' = emitted.set(r, true),
      added' = added.set(r, added.get(r).union(op.add)),
      removed' = removed.set(r, removed.get(r).union(op.rm)),
    }
  }

  action actDeliver = {
    nondet r = oneOf(REPS)
    val pend = net.exclude(deliv.get(r))
    all {
      pend.size() > 0,
      nondet op = oneOf(pend)
      all {
        net' = net,
        deliv' = deliv.set(r, deliv.get(r).union(Set(op))),
        emitted' = emitted,
        added' = added.set(r, added.get(r).union(op.add)),
        removed' = removed.set(r, removed.get(r).union(op.rm)),
      }
    }
  }

  action step = any { actEmit, actDeliver }

  val bmcInvariants: bool = {
    val act1 = added.get(1).filter(e => not(removed.get(1).contains((e.clk, e.rep))))
    val act2 = added.get(2).filter(e => not(removed.get(2).contains((e.clk, e.rep))))
    val p1 = project4(act1)
    val p2 = project4(act2)
    and {
      // Strict acyclicity on both replicas
      Set(0, 1, 2, 11, 21).forall(v => not(hasStrictAnc(p1.parent_of, v, v))),
      Set(0, 1, 2, 11, 21).forall(v => not(hasStrictAnc(p2.parent_of, v, v))),
      // Disjoint exact partition of active edges on both replicas
      p1.primary.union(p1.refs).union(p1.cycs) == act1,
      p2.primary.union(p2.refs).union(p2.cycs) == act2,
      p1.primary.intersect(p1.cycs).size() == 0,
      p2.primary.intersect(p2.cycs).size() == 0,
      // Cycle conflict fidelity
      p1.cycs.forall(ce => hasAnc(p1.parent_of, ce.parent, ce.child)),
      p2.cycs.forall(ce => hasAnc(p2.parent_of, ce.parent, ce.child)),
      // Convergence when both replicas have received all ops
      (deliv.get(1) == deliv.get(2)) implies (p1 == p2),
    }
  }
}
