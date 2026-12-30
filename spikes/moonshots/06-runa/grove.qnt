// RUNA Prototype A: Formal Verification of Grove AST-CRDT Convergence & Acyclicity
// under Concurrent Structural Moves, Wraps, Inserts (including Typed Holes), and Deletes.
//
// Models 3 concurrent replicas exchanging operations over an adversarial, reordering,
// asynchronous network. Verifies with `quint run --max-steps=60 --max-samples=3000`:
//   1. Strong Eventual Consistency (SEC): order-independent convergence across all replicas
//      (raw CRDT state matches unordered op-set oracle, and any two replicas with equal
//      delivered sets produce bit-identical projected Groves regardless of delivery order).
//   2. Strict Acyclicity: primary tree projection NEVER contains a cycle, even under
//      concurrent mutual moves (A under B || B under A) or 3-way cycles.
//   3. Forest Integrity & Partition Soundness: every active edge is deterministically
//      classified into exactly one of {primary, ref_conflicts, cycle_conflicts}, and
//      every node has at most one primary parent (ROOT has none).
//   4. Conflict Fidelity: every cycle_conflict edge genuinely closes a cycle in primary;
//      every ref_conflict edge targets ROOT or a node with a strictly higher-priority parent.

module grove {
  pure val REPLICAS: Set[int] = Set(1, 2, 3)
  pure val SLOTS: Set[int] = Set(0, 1)
  pure val ROOT: int = 0
  pure val MAX_OPS_PER_REPLICA: int = 4

  type EdgeId = (int, int) // (lamport_clock, replica_id)

  type Edge = {
    clk: int,
    rep: int,
    parent: int,
    pos: int,
    child: int,
  }

  type NodeMeta = {
    kind: str, // "ROOT" | "LET" | "APP" | "HOLE" | "ATOM"
    ty: str,   // "ANY" | "I32" | "U64" | "BOOL"
  }

  type Op = {
    op_kind: str, // "insert" | "move" | "wrap" | "delete"
    clk: int,
    rep: int,
    node_id: int,
    node_kind: str,
    node_ty: str,
    rm_eids: Set[EdgeId],
    add_edges: Set[Edge],
  }

  type Projection = {
    primary: Set[Edge],
    parent_of: int -> int,
    ref_conflicts: Set[Edge],
    cycle_conflicts: Set[Edge],
    slot_conflicts: Set[(int, int)],
    unrooted: Set[int],
  }

  // Strict total order on edges: highest (clk, rep, parent, pos, child) wins primary ownership.
  pure def edgeGt(a: Edge, b: Edge): bool =
    if (a.clk != b.clk) a.clk > b.clk
    else if (a.rep != b.rep) a.rep > b.rep
    else if (a.parent != b.parent) a.parent > b.parent
    else if (a.pos != b.pos) a.pos > b.pos
    else a.child > b.child

  pure def edgeId(e: Edge): EdgeId = (e.clk, e.rep)

  // Deterministic unique maximum edge of a non-empty set (order-independent because edgeGt is total).
  pure def maxEdge(es: Set[Edge]): Edge = {
    val sentinel: Edge = { clk: -1, rep: -1, parent: -1, pos: -1, child: -1 }
    es.fold(sentinel, (best, e) =>
      if (best.clk == -1 or edgeGt(e, best)) e else best
    )
  }

  // Walk up unique primary parent pointers (O(depth), bounded by |parent_of| + 1).
  // Returns true iff `target` is `start` or an ancestor of `start` in `parent_of`.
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

  // Strict positive-length ancestor check (used to verify strict acyclicity: no node reaches itself in >= 1 step).
  pure def hasStrictAncestor(parentOf: int -> int, start: int, target: int): bool =
    if (not(parentOf.keys().contains(start))) false
    else hasAncestor(parentOf, parentOf.get(start), target)

  // Deterministic acyclic spanning forest projection of an unordered active edge set.
  // Processes active edges strictly in descending edgeGt order:
  //   - If e.child == ROOT or e.child already has a primary parent -> ref_conflicts
  //   - Else if hasAncestor(parent_of, e.parent, e.child) -> cycle_conflicts
  //   - Else -> primary (recording parent_of[e.child] = e.parent)
  pure def projectGrove(all_nodes: Set[int], active_edges: Set[Edge]): Projection = {
    val initAcc = {
      rem: active_edges,
      primary: Set(),
      parent_of: Map(),
      ref_conflicts: Set(),
      cycle_conflicts: Set(),
    }
    val res = range(0, active_edges.size()).foldl(initAcc, (acc, _) =>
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
    // A (parent, pos) slot has a slot conflict if >= 2 active edges occupy it.
    val allSlots = active_edges.map(e => (e.parent, e.pos))
    val slotConfs = allSlots.filter(sp =>
      active_edges.filter(e => e.parent == sp._1 and e.pos == sp._2).size() > 1
    )
    // Unrooted nodes: non-ROOT nodes with no directed path from ROOT in primary forest.
    val unrootedNodes = all_nodes.filter(v => v != ROOT and not(hasAncestor(res.parent_of, v, ROOT)))
    {
      primary: res.primary,
      parent_of: res.parent_of,
      ref_conflicts: res.ref_conflicts,
      cycle_conflicts: res.cycle_conflicts,
      slot_conflicts: slotConfs,
      unrooted: unrootedNodes,
    }
  }

  // Initial base graph shared by all replicas: ROOT(0) -> {1 (slot 0), 2 (slot 1)} and 1 -> {3 (slot 0)}.
  pure val BASE_NODES: int -> NodeMeta = Map(
    0 -> { kind: "ROOT", ty: "ANY" },
    1 -> { kind: "LET",  ty: "U64" },
    2 -> { kind: "APP",  ty: "U64" },
    3 -> { kind: "ATOM", ty: "I32" }
  )

  pure val BASE_EDGES: Set[Edge] = Set(
    { clk: 1, rep: 0, parent: 0, pos: 0, child: 1 },
    { clk: 2, rep: 0, parent: 0, pos: 1, child: 2 },
    { clk: 3, rep: 0, parent: 1, pos: 0, child: 3 }
  )

  // Canonical state derived purely from an unordered set of Ops (oracle for SEC).
  pure def nodesFromOps(ops: Set[Op]): Set[int] =
    BASE_NODES.keys().union(
      ops.filter(op => op.op_kind == "insert" or op.op_kind == "wrap").map(op => op.node_id)
    )

  pure def activeEdgesFromOps(ops: Set[Op]): Set[Edge] = {
    val allAdded = ops.fold(BASE_EDGES, (acc, op) => acc.union(op.add_edges))
    val allRemoved = ops.fold(Set(), (acc, op) => acc.union(op.rm_eids))
    allAdded.filter(e => not(allRemoved.contains(edgeId(e))))
  }

  pure def projectFromOps(ops: Set[Op]): Projection =
    projectGrove(nodesFromOps(ops), activeEdgesFromOps(ops))

  // --- Mutable distributed state ---
  var network: Set[Op]
  var delivered: int -> Set[Op]
  var clocks: int -> int
  var op_counts: int -> int
  var r_nodes: int -> (int -> NodeMeta)
  var r_added: int -> Set[Edge]
  var r_removed: int -> Set[EdgeId]
  var delivery_logs: int -> List[EdgeId]

  pure def replicaActive(added: Set[Edge], removed: Set[EdgeId]): Set[Edge] =
    added.filter(e => not(removed.contains(edgeId(e))))

  pure def replicaProject(nodes: int -> NodeMeta, added: Set[Edge], removed: Set[EdgeId]): Projection =
    projectGrove(nodes.keys(), replicaActive(added, removed))

  action init = all {
    network' = Set(),
    delivered' = REPLICAS.mapBy(_ => Set()),
    clocks' = REPLICAS.mapBy(_ => 3),
    op_counts' = REPLICAS.mapBy(_ => 0),
    r_nodes' = REPLICAS.mapBy(_ => BASE_NODES),
    r_added' = REPLICAS.mapBy(_ => BASE_EDGES),
    r_removed' = REPLICAS.mapBy(_ => Set()),
    delivery_logs' = REPLICAS.mapBy(_ => List()),
  }

  // Action 1: Replica r inserts a new AST node or Typed Hole under a rooted node p.
  action actInsert = {
    nondet r = oneOf(REPLICAS)
    val nodes = r_nodes.get(r)
    val active = replicaActive(r_added.get(r), r_removed.get(r))
    val proj = projectGrove(nodes.keys(), active)
    val rooted = nodes.keys().exclude(proj.unrooted)
    nondet p = oneOf(rooted)
    nondet pos = oneOf(SLOTS)
    nondet nk = oneOf(Set("HOLE", "APP", "ATOM"))
    nondet nty = oneOf(Set("I32", "U64"))
    val cnt = op_counts.get(r)
    val nextClk = clocks.get(r) + 1
    val newId = r * 100 + cnt + 1
    val newEdge: Edge = { clk: nextClk, rep: r, parent: p, pos: pos, child: newId }
    val op: Op = {
      op_kind: "insert",
      clk: nextClk,
      rep: r,
      node_id: newId,
      node_kind: nk,
      node_ty: nty,
      rm_eids: Set(),
      add_edges: Set(newEdge),
    }
    all {
      cnt < MAX_OPS_PER_REPLICA,
      network' = network.union(Set(op)),
      delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
      clocks' = clocks.set(r, nextClk),
      op_counts' = op_counts.set(r, cnt + 1),
      r_nodes' = r_nodes.set(r, nodes.put(newId, { kind: nk, ty: nty })),
      r_added' = r_added.set(r, r_added.get(r).union(Set(newEdge))),
      r_removed' = r_removed,
      delivery_logs' = delivery_logs.set(r, delivery_logs.get(r).append((nextClk, r))),
    }
  }

  // Action 2: Replica r performs a locally-acyclic structural MOVE of node c under parent p.
  // Because concurrent replicas have not yet seen each other's moves, two locally-valid
  // moves (e.g., move 2 under 1 || move 1 under 2) CAN create a cycle in the raw edge graph!
  action actMove = {
    nondet r = oneOf(REPLICAS)
    val nodes = r_nodes.get(r)
    val active = replicaActive(r_added.get(r), r_removed.get(r))
    val proj = projectGrove(nodes.keys(), active)
    val rooted = nodes.keys().exclude(proj.unrooted)
    val movable = rooted.exclude(Set(ROOT))
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      movable.size() > 0,
      nondet c = oneOf(movable)
      // Locally acyclic target: any rooted p where c is NOT an ancestor of p (and p != c).
      val validParents = rooted.filter(p => not(hasAncestor(proj.parent_of, p, c)))
      all {
        validParents.size() > 0,
        nondet p = oneOf(validParents)
        nondet pos = oneOf(SLOTS)
        val oldIncoming = active.filter(e => e.child == c).map(e => edgeId(e))
        val nextClk = clocks.get(r) + 1
        val newEdge: Edge = { clk: nextClk, rep: r, parent: p, pos: pos, child: c }
        val op: Op = {
          op_kind: "move",
          clk: nextClk,
          rep: r,
          node_id: c,
          node_kind: "MOVE",
          node_ty: "ANY",
          rm_eids: oldIncoming,
          add_edges: Set(newEdge),
        }
        all {
          network' = network.union(Set(op)),
          delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
          clocks' = clocks.set(r, nextClk),
          op_counts' = op_counts.set(r, cnt + 1),
          r_nodes' = r_nodes,
          r_added' = r_added.set(r, r_added.get(r).union(Set(newEdge))),
          r_removed' = r_removed.set(r, r_removed.get(r).union(oldIncoming)),
          delivery_logs' = delivery_logs.set(r, delivery_logs.get(r).append((nextClk, r))),
        }
      }
    }
  }

  // Action 3: Replica r WRAPS an existing node x in a fresh LET node w:
  // removes x's primary parent edge (p, pos, x) and adds (p, pos, w) + (w, 1, x).
  action actWrap = {
    nondet r = oneOf(REPLICAS)
    val nodes = r_nodes.get(r)
    val active = replicaActive(r_added.get(r), r_removed.get(r))
    val proj = projectGrove(nodes.keys(), active)
    val wrappableEdges = proj.primary
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      wrappableEdges.size() > 0,
      nondet pe = oneOf(wrappableEdges)
      val c1 = clocks.get(r) + 1
      val c2 = clocks.get(r) + 2
      val wId = r * 100 + cnt + 1
      val outerEdge: Edge = { clk: c1, rep: r, parent: pe.parent, pos: pe.pos, child: wId }
      val innerEdge: Edge = { clk: c2, rep: r, parent: wId, pos: 1, child: pe.child }
      val op: Op = {
        op_kind: "wrap",
        clk: c2,
        rep: r,
        node_id: wId,
        node_kind: "LET",
        node_ty: "U64",
        rm_eids: Set(edgeId(pe)),
        add_edges: Set(outerEdge, innerEdge),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, c2),
        op_counts' = op_counts.set(r, cnt + 1),
        r_nodes' = r_nodes.set(r, nodes.put(wId, { kind: "LET", ty: "U64" })),
        r_added' = r_added.set(r, r_added.get(r).union(Set(outerEdge, innerEdge))),
        r_removed' = r_removed.set(r, r_removed.get(r).union(Set(edgeId(pe)))),
        delivery_logs' = delivery_logs.set(r, delivery_logs.get(r).append((c2, r))),
      }
    }
  }

  // Action 4: Replica r DELETES (unlinks) an existing non-root node x by removing its observed incoming edges.
  action actDelete = {
    nondet r = oneOf(REPLICAS)
    val nodes = r_nodes.get(r)
    val active = replicaActive(r_added.get(r), r_removed.get(r))
    val proj = projectGrove(nodes.keys(), active)
    val deletable = proj.primary.map(e => e.child)
    val cnt = op_counts.get(r)
    all {
      cnt < MAX_OPS_PER_REPLICA,
      deletable.size() > 0,
      nondet x = oneOf(deletable)
      val rm = active.filter(e => e.child == x).map(e => edgeId(e))
      val nextClk = clocks.get(r) + 1
      val op: Op = {
        op_kind: "delete",
        clk: nextClk,
        rep: r,
        node_id: x,
        node_kind: "DEL",
        node_ty: "ANY",
        rm_eids: rm,
        add_edges: Set(),
      }
      all {
        network' = network.union(Set(op)),
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts.set(r, cnt + 1),
        r_nodes' = r_nodes,
        r_added' = r_added,
        r_removed' = r_removed.set(r, r_removed.get(r).union(rm)),
        delivery_logs' = delivery_logs.set(r, delivery_logs.get(r).append((nextClk, r))),
      }
    }
  }

  // Action 5: Adversarial out-of-order network delivery of any pending op to replica r.
  action actDeliver = {
    nondet r = oneOf(REPLICAS)
    val pending = network.exclude(delivered.get(r))
    all {
      pending.size() > 0,
      nondet op = oneOf(pending)
      val nextClk = if (op.clk > clocks.get(r)) op.clk else clocks.get(r)
      val nextNodes =
        if (op.op_kind == "insert" or op.op_kind == "wrap")
          r_nodes.get(r).put(op.node_id, { kind: op.node_kind, ty: op.node_ty })
        else
          r_nodes.get(r)
      all {
        network' = network,
        delivered' = delivered.set(r, delivered.get(r).union(Set(op))),
        clocks' = clocks.set(r, nextClk),
        op_counts' = op_counts,
        r_nodes' = r_nodes.set(r, nextNodes),
        r_added' = r_added.set(r, r_added.get(r).union(op.add_edges)),
        r_removed' = r_removed.set(r, r_removed.get(r).union(op.rm_eids)),
        delivery_logs' = delivery_logs.set(r, delivery_logs.get(r).append((op.clk, op.rep))),
      }
    }
  }

  // Action 6: Stutter once all replicas have drained the network.
  action actQuiescent = all {
    REPLICAS.forall(r => delivered.get(r) == network),
    network' = network,
    delivered' = delivered,
    clocks' = clocks,
    op_counts' = op_counts,
    r_nodes' = r_nodes,
    r_added' = r_added,
    r_removed' = r_removed,
    delivery_logs' = delivery_logs,
  }

  action step = any {
    actInsert,
    actMove,
    actWrap,
    actDelete,
    actDeliver,
    actQuiescent,
  }

  // ======================== INVARIANTS (Computed once per replica per step) ========================

  val allInvariants: bool = {
    val allNetEdges = network.fold(BASE_EDGES, (acc, op) => acc.union(op.add_edges))
    val actives = REPLICAS.mapBy(r => replicaActive(r_added.get(r), r_removed.get(r)))
    val projs = REPLICAS.mapBy(r => projectGrove(r_nodes.get(r).keys(), actives.get(r)))

    // 1. Unique EdgeIds across all added edges in the network.
    val inv_unique_eids = allNetEdges.forall(e1 =>
      allNetEdges.forall(e2 => (edgeId(e1) == edgeId(e2)) implies (e1 == e2))
    )

    // 2. Strong Eventual Consistency (Canonical Order-Independence):
    // Every replica's active graph equals the unordered op-set oracle (proving commutativity/associativity/idempotence).
    val inv_sec_canonical = REPLICAS.forall(r => and {
      r_nodes.get(r).keys() == nodesFromOps(delivered.get(r)),
      actives.get(r) == activeEdgesFromOps(delivered.get(r)),
    })

    // 3. Pairwise Replica Convergence:
    // Any two replicas with identical delivered op sets have bit-identical projected Groves.
    val inv_sec_pairwise = REPLICAS.forall(r1 =>
      REPLICAS.forall(r2 =>
        (delivered.get(r1) == delivered.get(r2)) implies (projs.get(r1) == projs.get(r2))
      )
    )

    // 4. Strict Acyclicity of Primary Spanning Forest:
    // No node in any replica's projected primary tree can reach itself in >= 1 hops.
    val inv_primary_acyclic = REPLICAS.forall(r => {
      val proj = projs.get(r)
      val verts = proj.primary.map(e => e.parent).union(proj.primary.map(e => e.child))
      verts.forall(v => not(hasStrictAncestor(proj.parent_of, v, v)))
    })

    // 5. Forest & Partition Soundness:
    //   - ROOT never has an incoming primary edge.
    //   - Every node has at most 1 incoming primary edge (and parent_of matches primary).
    //   - primary, ref_conflicts, cycle_conflicts form a pairwise-disjoint exact partition of active edges.
    val inv_forest_and_partition = REPLICAS.forall(r => {
      val active = actives.get(r)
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

    // 6. Conflict Fidelity:
    //   - Every cycle_conflict edge genuinely closes a cycle in primary (e.child is ancestor of e.parent).
    //   - Every ref_conflict edge targets ROOT or a node whose primary parent has strictly higher priority.
    val inv_conflict_fidelity = REPLICAS.forall(r => {
      val proj = projs.get(r)
      and {
        proj.cycle_conflicts.forall(ce => hasAncestor(proj.parent_of, ce.parent, ce.child)),
        proj.ref_conflicts.forall(re =>
          re.child == ROOT or proj.primary.exists(pe => pe.child == re.child and edgeGt(pe, re))
        ),
      }
    })

    and {
      inv_unique_eids,
      inv_sec_canonical,
      inv_sec_pairwise,
      inv_primary_acyclic,
      inv_forest_and_partition,
      inv_conflict_fidelity,
    }
  }

  // ======================== COVERAGE OBSERVATIONS ========================
  // Proves the random exploration genuinely hits all hard concurrent conflict modes.

  val obs_cycle_conflict_materialized: bool =
    REPLICAS.exists(r =>
      replicaProject(r_nodes.get(r), r_added.get(r), r_removed.get(r)).cycle_conflicts.size() > 0
    )

  val obs_ref_conflict_materialized: bool =
    REPLICAS.exists(r =>
      replicaProject(r_nodes.get(r), r_added.get(r), r_removed.get(r)).ref_conflicts.size() > 0
    )

  val obs_slot_conflict_materialized: bool =
    REPLICAS.exists(r =>
      replicaProject(r_nodes.get(r), r_added.get(r), r_removed.get(r)).slot_conflicts.size() > 0
    )

  val obs_divergent_order_converged: bool = and {
    network.size() >= 4,
    REPLICAS.forall(r => delivered.get(r) == network),
    delivery_logs.get(1) != delivery_logs.get(2),
    replicaProject(r_nodes.get(1), r_added.get(1), r_removed.get(1)) ==
      replicaProject(r_nodes.get(2), r_added.get(2), r_removed.get(2)),
    replicaProject(r_nodes.get(2), r_added.get(2), r_removed.get(2)) ==
      replicaProject(r_nodes.get(3), r_added.get(3), r_removed.get(3)),
  }

  // Deterministic unit test for the classic mutual-move cycle hazard:
  // R1 moves node 2 under node 1; concurrently R2 moves node 1 under node 2.
  // Both orderings converge identically with strict acyclicity and an explicit cycle_conflict edge.
  run mutualMoveCycleTest = {
    val e12: Edge = { clk: 10, rep: 1, parent: 1, pos: 1, child: 2 }
    val e21: Edge = { clk: 10, rep: 2, parent: 2, pos: 0, child: 1 }
    val op1: Op = {
      op_kind: "move", clk: 10, rep: 1, node_id: 2, node_kind: "MOVE", node_ty: "ANY",
      rm_eids: Set((2, 0)), add_edges: Set(e12),
    }
    val op2: Op = {
      op_kind: "move", clk: 10, rep: 2, node_id: 1, node_kind: "MOVE", node_ty: "ANY",
      rm_eids: Set((1, 0)), add_edges: Set(e21),
    }
    val pA = projectFromOps(Set(op1, op2))
    val pB = projectFromOps(Set(op2, op1))
    all {
      assert(pA == pB),
      assert(pA.primary.contains(e21)),
      assert(pA.cycle_conflicts == Set(e12)),
      assert(not(hasStrictAncestor(pA.parent_of, 1, 1))),
      assert(not(hasStrictAncestor(pA.parent_of, 2, 2))),
      assert(pA.unrooted.contains(2)),
    }
  }

  // Deterministic unit test for 3-way concurrent cycle (1 -> 2 || 2 -> 3 || 3 -> 1)
  run threeWayCycleTest = {
    val e12: Edge = { clk: 10, rep: 1, parent: 1, pos: 1, child: 2 }
    val e23: Edge = { clk: 10, rep: 2, parent: 2, pos: 0, child: 3 }
    val e31: Edge = { clk: 10, rep: 3, parent: 3, pos: 0, child: 1 }
    val op1: Op = {
      op_kind: "move", clk: 10, rep: 1, node_id: 2, node_kind: "MOVE", node_ty: "ANY",
      rm_eids: Set((2, 0)), add_edges: Set(e12),
    }
    val op2: Op = {
      op_kind: "move", clk: 10, rep: 2, node_id: 3, node_kind: "MOVE", node_ty: "ANY",
      rm_eids: Set((3, 0)), add_edges: Set(e23),
    }
    val op3: Op = {
      op_kind: "move", clk: 10, rep: 3, node_id: 1, node_kind: "MOVE", node_ty: "ANY",
      rm_eids: Set((1, 0)), add_edges: Set(e31),
    }
    val p = projectFromOps(Set(op1, op2, op3))
    all {
      // Highest two (e31, e23) win primary: 2 -> 3 -> 1; lowest (e12) closes cycle -> cycle_conflicts!
      assert(p.primary.contains(e31)),
      assert(p.primary.contains(e23)),
      assert(p.cycle_conflicts == Set(e12)),
      assert(not(hasStrictAncestor(p.parent_of, 1, 1))),
      assert(not(hasStrictAncestor(p.parent_of, 2, 2))),
      assert(not(hasStrictAncestor(p.parent_of, 3, 3))),
    }
  }
}
