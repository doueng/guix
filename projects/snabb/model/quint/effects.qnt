// -*- mode: quint; -*-
module effects {
  const Handles: int
  const Procs: int
  pure val Paths = Set("a", "d/b")
  pure val Data = Set(1, 2)

  type Node = File(int) | Dir
  type Proc = Running(int) | Exited(int)
  type Err = NoErr | FileNotFound | NotEmpty | TooManyOpen | TooManyProcs | NonZeroExit | WriteClosed

  var fs: str -> Node
  var open: Set[int]
  var everOpened: int
  var written: int -> List[int]
  var procs: int -> Proc
  var outBuf: List[int]
  var outSeen: List[int]
  var err: Err
  var exited: bool

  pure def parent(p: str): str = if (p == "d/b") "d" else ""
  pure def isDir(f: str -> Node, p: str): bool = f.keys().contains(p) and f.get(p) == Dir

  action init = all {
    fs' = Map(), open' = Set(), everOpened' = 0, written' = Map(), procs' = Map(),
    outBuf' = [], outSeen' = [], err' = NoErr, exited' = false,
  }
  action same = all { fs' = fs, open' = open, everOpened' = everOpened, written' = written, procs' = procs,
                      outBuf' = outBuf, outSeen' = outSeen, exited' = exited }

  action spit(p: str, x: int): bool = all { not(exited),
    if (parent(p) == "" or isDir(fs, parent(p)))
      all { fs' = fs.put(p, File(x)), err' = NoErr, open' = open, everOpened' = everOpened, written' = written,
            procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited }
    else all { err' = FileNotFound, same },
  }
  action slurp(p: str): bool = all { not(exited),
    err' = if (fs.keys().contains(p) and fs.get(p) != Dir) NoErr else FileNotFound, same }
  action createDirs = all { not(exited),
    fs' = fs.put("d", Dir), err' = NoErr, open' = open, everOpened' = everOpened, written' = written,
    procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited }
  action delete(p: str): bool = all { not(exited), fs.keys().contains(p),
    if (fs.get(p) == Dir and fs.keys().exists(q => parent(q) == p))
      all { err' = NotEmpty, same }
    else all { fs' = fs.keys().exclude(Set(p)).mapBy(q => fs.get(q)), err' = NoErr, open' = open,
               everOpened' = everOpened, written' = written, procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited },
  }
  action openWriter = all { not(exited), everOpened < 2,
    if (open.size() >= Handles) all { err' = TooManyOpen, same }
    else all { open' = open.union(Set(everOpened)), written' = written.put(everOpened, []), everOpened' = everOpened + 1,
               err' = NoErr, fs' = fs, procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited },
  }
  action write(h: int, x: int): bool = all { not(exited), written.keys().contains(h), written.get(h).length() < 1,
    if (open.contains(h)) all { written' = written.setBy(h, l => l.append(x)), err' = NoErr,
                                fs' = fs, open' = open, everOpened' = everOpened, procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited }
    else all { err' = WriteClosed, same },
  }
  action close(h: int): bool = all { open.contains(h), open' = open.exclude(Set(h)), err' = err,
    fs' = fs, everOpened' = everOpened, written' = written, procs' = procs, outBuf' = outBuf, outSeen' = outSeen, exited' = exited }
  action print(x: int): bool = all { not(exited), outBuf.length() + outSeen.length() < 3, outBuf' = outBuf.append(x), err' = NoErr,
    fs' = fs, open' = open, everOpened' = everOpened, written' = written, procs' = procs, outSeen' = outSeen, exited' = exited }
  action flush = all { outBuf' = [], outSeen' = outSeen.concat(outBuf), err' = err,
    fs' = fs, open' = open, everOpened' = everOpened, written' = written, procs' = procs, exited' = exited }
  action start(c: int): bool = all { not(exited), procs.keys().size() < 2,
    if (procs.keys().filter(i => match procs.get(i) { | Running(_) => true | _ => false }).size() >= Procs)
      all { err' = TooManyProcs, same }
    else all { procs' = procs.put(procs.keys().size(), Running(c)), err' = NoErr,
               fs' = fs, open' = open, everOpened' = everOpened, written' = written, outBuf' = outBuf, outSeen' = outSeen, exited' = exited },
  }
  action finish(i: int): bool = all { procs.keys().contains(i),
    match procs.get(i) { | Running(_) => true | _ => false },
    procs' = procs.setBy(i, p => match p { | Running(c) => Exited(c) | Exited(c) => Exited(c) }), err' = err,
    fs' = fs, open' = open, everOpened' = everOpened, written' = written, outBuf' = outBuf, outSeen' = outSeen, exited' = exited }
  action waitShell(i: int, cont: bool): bool = all { not(exited), procs.keys().contains(i),
    match procs.get(i) { | Exited(_) => true | _ => false },
    err' = match procs.get(i) { | Exited(c) => if (c != 0 and not(cont)) NonZeroExit else NoErr | _ => NoErr }, same }
  action exit = all { not(exited), exited' = true, open' = Set(), outBuf' = [], outSeen' = outSeen.concat(outBuf), err' = err,
    fs' = fs, everOpened' = everOpened, written' = written, procs' = procs }
  action ended = all { exited, err' = err, same }

  action step = any {
    nondet p = Paths.oneOf()
    nondet x = Data.oneOf()
    nondet h = 0.to(1).oneOf()
    nondet c = Set(0, 1).oneOf()
    nondet cont = Set(true, false).oneOf()
    any { spit(p, 1), slurp(p), delete(p), write(h, 1), close(h), print(x), start(c), finish(h), waitShell(h, cont) },
    createDirs, openWriter, flush, exit, ended,
  }
  val vars = (fs, open, everOpened, written, procs, outBuf, outSeen, err, exited)

  val withinBounds = open.size() <= Handles and
    procs.keys().filter(i => match procs.get(i) { | Running(_) => true | _ => false }).size() <= Procs
  val foldersExist = fs.keys().forall(p => parent(p) == "" or isDir(fs, parent(p)))
  val exitFlushes = exited implies (open.size() == 0 and outBuf.length() == 0)
  temporal outInOrder = always(orKeep(
    outSeen.indices().forall(i => next(outSeen)[i] == outSeen[i]), vars))
  temporal closedStaysClosed = always(orKeep(
    written.keys().forall(h => not(open.contains(h)) implies next(written).get(h) == written.get(h)), vars))
}

module small {
  import effects(Handles = 1, Procs = 1).*

  run spitNeedsFolderTest = init.then(spit("d/b", 1)).expect(err == FileNotFound)
  run spitAfterDirsTest = init.then(createDirs).then(spit("d/b", 1)).then(slurp("d/b")).expect(err == NoErr)
  run deleteNonEmptyTest = init.then(createDirs).then(spit("d/b", 1)).then(delete("d")).expect(err == NotEmpty)
  run shellThrowsTest = init.then(start(1)).then(finish(0)).then(waitShell(0, false)).expect(err == NonZeroExit)
  run shellContinueTest = init.then(start(1)).then(finish(0)).then(waitShell(0, true)).expect(err == NoErr)
  run handleBoundTest = init.then(openWriter).then(openWriter).expect(err == TooManyOpen)
  run exitFlushesTest = init.then(print(1)).then(print(2)).then(exit).expect(outSeen == [1, 2])
}
