// -*- mode: quint; -*-
module pipelineModel {
  const Cap: int
  const Total: int
  const Need: int
  const ProgramProducer: bool
  const ProgramConsumer: bool

  type PState = Writing | Ended(int)
  type CState = Reading | Finished

  pure val Infinite = -1
  pure val SigPipe = 141
  pure val SigTerm = 143
  pure val ThreadStopped = -1

  var written: int
  var buffered: int
  var consumed: int
  var producer: PState
  var consumer: CState
  var readOpen: bool
  var writeOpen: bool
  var cleaned: bool
  var failure: bool

  pure def more(w: int): bool = Total == Infinite or w < Total

  action init = all {
    written' = 0, buffered' = 0, consumed' = 0, producer' = Writing, consumer' = Reading,
    readOpen' = true, writeOpen' = true, cleaned' = false, failure' = false,
  }

  action write = all {
    producer == Writing, more(written), readOpen, buffered < Cap,
    written' = written + 1, buffered' = buffered + 1,
    consumed' = consumed, producer' = producer, consumer' = consumer, readOpen' = readOpen, writeOpen' = writeOpen,
    cleaned' = cleaned, failure' = failure,
  }

  action writeClosed = all {
    producer == Writing, more(written), not(readOpen),
    producer' = Ended(if (ProgramProducer) SigPipe else ThreadStopped), writeOpen' = false,
    written' = written, buffered' = buffered, consumed' = consumed, consumer' = consumer, readOpen' = readOpen,
    cleaned' = cleaned, failure' = failure,
  }

  action producerEnds = all {
    producer == Writing, not(more(written)),
    producer' = Ended(0), writeOpen' = false,
    written' = written, buffered' = buffered, consumed' = consumed, consumer' = consumer, readOpen' = readOpen,
    cleaned' = cleaned, failure' = failure,
  }

  action read = all {
    consumer == Reading, buffered > 0,
    val c = consumed + 1
    all {
      buffered' = buffered - 1, consumed' = c,
      consumer' = if (c >= Need) Finished else Reading,
      readOpen' = if (c >= Need and ProgramConsumer) false else readOpen,
      written' = written, producer' = producer, writeOpen' = writeOpen, cleaned' = cleaned, failure' = failure,
    }
  }

  action eof = all {
    consumer == Reading, buffered == 0, not(writeOpen),
    consumer' = Finished, readOpen' = if (ProgramConsumer) false else readOpen,
    written' = written, buffered' = buffered, consumed' = consumed, producer' = producer, writeOpen' = writeOpen,
    cleaned' = cleaned, failure' = failure,
  }

  action cleanup = all {
    not(ProgramConsumer), consumer == Finished, not(cleaned),
    readOpen' = false, cleaned' = true,
    producer' = if (producer == Writing and ProgramProducer) Ended(SigTerm) else producer,
    writeOpen' = if (producer == Writing and ProgramProducer) false else writeOpen,
    failure' = match producer { | Ended(c) => not(Set(0, SigPipe, SigTerm, ThreadStopped).contains(c)) | Writing => false },
    written' = written, buffered' = buffered, consumed' = consumed, consumer' = consumer,
  }

  action step = any { write, writeClosed, producerEnds, read, eof, cleanup }

  val bufferBounded = 0 <= buffered and buffered <= Cap
  val conserved = written == buffered + consumed
  val readsWhatWasWritten = consumed <= written and (consumer == Reading implies consumed < Need)
  val noBlockedWriter = (consumer == Finished and (ProgramConsumer or cleaned)) implies not(readOpen)
  val earlyEndIsNoFailure = not(failure)
  val typeOK = bufferBounded and readsWhatWasWritten

  val finished = producer != Writing and consumer == Finished and (ProgramConsumer or cleaned)
  temporal ends = (weakFair(step, vars)) implies eventually(finished)
  val vars = (written, buffered, consumed, producer, consumer, readOpen, writeOpen, cleaned, failure)
}

module programs {
  import pipelineModel(Cap = 2, Total = -1, Need = 2, ProgramProducer = true, ProgramConsumer = true).*
  run sigpipeTest = init.then(write).then(write).then(read).then(read).then(writeClosed)
    .expect(producer == Ended(SigPipe) and not(failure))
}

module valueIntoProgram {
  import pipelineModel(Cap = 2, Total = -1, Need = 2, ProgramProducer = false, ProgramConsumer = true).*
  run writerStopsTest = init.then(write).then(write).then(read).then(read).then(writeClosed)
    .expect(producer == Ended(ThreadStopped))
}

module programIntoClojure {
  import pipelineModel(Cap = 2, Total = -1, Need = 2, ProgramProducer = true, ProgramConsumer = false).*
  run cleanupStopsTest = init.then(write).then(write).then(read).then(read).then(cleanup)
    .expect(producer == Ended(SigTerm) and not(readOpen) and not(failure))
}

module shortIntoClojure {
  import pipelineModel(Cap = 2, Total = 3, Need = 5, ProgramProducer = true, ProgramConsumer = false).*
  run eofTest = init.then(write).then(write).then(read).then(write).then(producerEnds).then(read).then(read).then(eof).then(cleanup)
    .expect(consumed == 3 and finished and not(failure))
}

module resolution {
  type Name = { keyword: bool, forced: bool, builtin: bool, command: bool, program: bool, cljFn: bool, coreFn: bool }
  type Kind = Get | Shell | Command | Program | ClojureFn | Unknown

  pure def resolve(n: Name, valuesIn: bool): Kind =
    if (n.keyword) Get
    else if (n.forced) Program
    else if (n.builtin) Shell
    else if (n.command) Command
    else if (valuesIn and n.cljFn and not(n.coreFn)) ClojureFn
    else if (n.program) Program
    else if (n.cljFn) ClojureFn
    else Unknown

  pure val top = { keyword: false, forced: false, builtin: false, command: false, program: true, cljFn: true, coreFn: false }
  pure val cat = { keyword: false, forced: false, builtin: false, command: false, program: true, cljFn: true, coreFn: true }
  pure val reverse = { keyword: false, forced: false, builtin: false, command: false, program: false, cljFn: true, coreFn: true }

  run topTest = all {
    assert(resolve(top, true) == ClojureFn),
    assert(resolve(top, false) == Program),
    assert(resolve(top.with("forced", true), true) == Program),
  }
  run coreTest = all {
    assert(resolve(cat, true) == Program),
    assert(resolve(reverse, true) == ClojureFn),
    assert(resolve(reverse, false) == ClojureFn),
  }
  run keywordTest = assert(resolve({ ...top, keyword: true }, true) == Get)

  run bytesKeepProgramsTest = all {
    assert(tuples(Set(true, false), Set(true, false)).forall(((f, c)) =>
      resolve({ keyword: false, forced: false, builtin: false, command: false, program: true, cljFn: f, coreFn: c }, false) == Program)),
  }
}
