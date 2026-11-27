// -*- mode: quint; -*-
// One pane, two clients: the laptop's ghostty-rex and the phone's Rex app
// (T248). Rex gives a block at most one owner, and its terminal takes the
// owner's size; a resize of a block with no owner applies at once. Claims are
// session.own_block: take makes the caller the owner, request only when the
// block has none, and both put the caller in line. When the owner leaves, the
// block passes to a connected client in line, else to nobody, and keeps its
// size. A client that connects again is a new client and owns nothing.
//
// The laptop (main.clj sync-sizes!) claims a shown block with take and
// resizes it to its own size; the phone asks with request and resizes. The
// laptop sees owners in its copy of the session view, which can lag.
//
// The rule, a constant so the code before T248 can be checked too:
// - Reclaim: the laptop claims when its size cache is empty, when it
//   connected anew since its last claim, or when its view shows the block
//   with no owner after it was ours (model/size-claims); typing and M-x
//   Client: fit panes empty the cache. Without it the laptop claims only when
//   its cache is empty, which a reconnect does not empty.
module owner {
  const Reclaim: bool

  type Who = Laptop | Phone | Nobody
  type Size = L | P | Start     // the laptop's, the phone's, the size before

  pure val MaxGen = 2

  // Rex
  var owner: Who
  var bsize: Size
  var laptopInLine: bool
  var phoneInLine: bool
  // the clients
  var laptopUp: bool
  var gen: int                  // the laptop's connection: a new client each time
  var phoneUp: bool
  var phoneTook: bool           // the phone took the block outright (take)
  // the laptop's state
  var viewOwner: Who            // the owner in its view
  var sent: bool                // its cache has the block
  var sentGen: int              // the connection of its last claim
  var seen: Who                 // the owner its view showed at the last claim, or ours since

  action init = all {
    owner' = Nobody, bsize' = Start, laptopInLine' = false, phoneInLine' = false,
    laptopUp' = true, gen' = 0, phoneUp' = false, phoneTook' = false,
    viewOwner' = Nobody, sent' = false, sentGen' = 0, seen' = Nobody,
  }

  def claimDue: bool =
    laptopUp and (not(sent) or (Reclaim and (sentGen != gen or (viewOwner == Nobody and seen != Nobody))))

  // A leaving owner hands the block to the other client if it is up and in line.
  action handOver(leaver: Who, other: Who, otherInLine: bool, otherUp: bool, otherSize: Size): bool = all {
    owner' = if (owner != leaver) owner else if (otherInLine and otherUp) other else Nobody,
    bsize' = if (owner == leaver and otherInLine and otherUp) otherSize else bsize,
  }

  // sync-sizes!: take and resize, or note that the view shows the block ours.
  action laptopSync = all {
    laptopUp,
    if (claimDue) all {
      owner' = Laptop, bsize' = L, laptopInLine' = true,
      sent' = true, sentGen' = gen, seen' = viewOwner,
    } else all {
      owner' = owner, bsize' = bsize, laptopInLine' = laptopInLine,
      sent' = sent, sentGen' = sentGen, seen' = if (viewOwner == Laptop) Laptop else seen,
    },
    phoneInLine' = phoneInLine, laptopUp' = laptopUp, gen' = gen, phoneUp' = phoneUp,
    phoneTook' = phoneTook, viewOwner' = viewOwner,
  }

  // session_view_changed: the laptop reads the view again.
  action viewRefresh = all {
    laptopUp, viewOwner != owner,
    viewOwner' = owner,
    owner' = owner, bsize' = bsize, laptopInLine' = laptopInLine, phoneInLine' = phoneInLine,
    laptopUp' = laptopUp, gen' = gen, phoneUp' = phoneUp, phoneTook' = phoneTook,
    sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  // Typing in the laptop's window on a block another client holds, or M-x
  // Client: fit panes: forget the cache, so the next sync claims.
  action laptopActive = all {
    Reclaim, laptopUp, viewOwner == Phone,
    sent' = false,
    owner' = owner, bsize' = bsize, laptopInLine' = laptopInLine, phoneInLine' = phoneInLine,
    laptopUp' = laptopUp, gen' = gen, phoneUp' = phoneUp, phoneTook' = phoneTook,
    viewOwner' = viewOwner, sentGen' = sentGen, seen' = seen,
  }

  // The Rex server restarts under the laptop, or its connection drops.
  action laptopDrops = all {
    laptopUp, gen < MaxGen,
    laptopUp' = false, laptopInLine' = false,
    handOver(Laptop, Phone, phoneInLine, phoneUp, P),
    phoneInLine' = phoneInLine, gen' = gen, phoneUp' = phoneUp, phoneTook' = phoneTook,
    viewOwner' = viewOwner, sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  // It connects again as a new client and reads the view.
  action laptopReconnects = all {
    not(laptopUp),
    laptopUp' = true, gen' = gen + 1, viewOwner' = owner,
    owner' = owner, bsize' = bsize, laptopInLine' = laptopInLine, phoneInLine' = phoneInLine,
    phoneUp' = phoneUp, phoneTook' = phoneTook, sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  // The phone's app attaches, asks for the block in line and resizes it.
  action phoneAttaches = all {
    not(phoneUp),
    phoneUp' = true, phoneInLine' = true,
    owner' = if (owner == Nobody) Phone else owner,
    bsize' = if (owner == Nobody or owner == Phone) P else bsize,
    laptopInLine' = laptopInLine, laptopUp' = laptopUp, gen' = gen, phoneTook' = phoneTook,
    viewOwner' = viewOwner, sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  // The phone takes the block outright, as a person fitting it there might.
  action phoneTakes = all {
    phoneUp, owner != Phone,
    owner' = Phone, bsize' = P, phoneTook' = true,
    laptopInLine' = laptopInLine, phoneInLine' = phoneInLine, laptopUp' = laptopUp, gen' = gen,
    phoneUp' = phoneUp, viewOwner' = viewOwner, sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  // The phone detaches, sleeps or loses its network: Rex disowns its blocks.
  action phoneLeaves = all {
    phoneUp,
    phoneUp' = false, phoneInLine' = false, phoneTook' = false,
    handOver(Phone, Laptop, laptopInLine, laptopUp, L),
    laptopInLine' = laptopInLine, laptopUp' = laptopUp, gen' = gen,
    viewOwner' = viewOwner, sent' = sent, sentGen' = sentGen, seen' = seen,
  }

  action step = any {
    laptopSync, viewRefresh, laptopActive, laptopDrops, laptopReconnects, phoneAttaches, phoneTakes, phoneLeaves,
  }

  // The laptop is caught up: connected, its view current and no claim due.
  def settled: bool = laptopUp and viewOwner == owner and not(claimDue)

  // A block follows its owner: the phone never sizes one the laptop owns.
  val ownerSizes = (owner == Laptop implies bsize == L) and (owner == Phone implies bsize == P)
  // While the phone only asks in line, the caught-up laptop owns the pane at its size.
  val laptopKeepsItsSize = (settled and not(phoneTook)) implies (owner == Laptop and bsize == L)
  // Once the phone has gone, the caught-up laptop has its size back.
  val sizeComesBack = (settled and not(phoneUp)) implies (owner == Laptop and bsize == L)
  val typeOK = gen >= 0 and gen <= MaxGen and sentGen <= gen and (phoneTook implies phoneUp)
}

// The rule, as the code has it: every rule holds.
module fixed {
  import owner(Reclaim = true).*

  // The stuck tab, now: after a reconnect the laptop claims again, the phone
  // waits in line, and leaving changes nothing.
  run reconnectTest =
    init
      .then(laptopSync).then(viewRefresh).then(laptopSync)
      .then(laptopDrops).then(laptopReconnects).then(laptopSync)
      .then(phoneAttaches)
      .expect(owner == Laptop and bsize == L)
      .then(phoneLeaves).then(viewRefresh)
      .expect(sizeComesBack and owner == Laptop and bsize == L)

  // A phone that took the pane: typing on the laptop takes it back.
  run takeBackTest =
    init
      .then(laptopSync).then(viewRefresh).then(laptopSync)
      .then(phoneAttaches).then(phoneTakes).then(viewRefresh)
      .expect(bsize == P)
      .then(laptopActive).then(laptopSync)
      .expect(owner == Laptop and bsize == L)
}

// The client before T248: after a reconnect it owns nothing and never claims.
module before {
  import owner(Reclaim = false).*

  run stuckAtPhoneSizeTest =
    init
      .then(laptopSync).then(viewRefresh).then(laptopSync)
      .then(laptopDrops).then(laptopReconnects).then(laptopSync)
      .then(phoneAttaches).then(phoneLeaves)
      .expect(not(sizeComesBack) and owner == Nobody and bsize == P)
}
