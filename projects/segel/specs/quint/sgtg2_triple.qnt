module sgtg2_triple {
  pure val SLOTS = Set(0, 1, 2)
  pure val MAX_GEN = 8

  var published_slot: int
  var pub_gen: int
  var slot_seq: int -> int
  var slot_gen: int -> int
  var slot_payload: int -> int

  var writer_phase: str
  var writer_slot: int
  var writer_next: int

  var reader_phase: str
  var reader_slot: int
  var reader_seq0: int
  var reader_seen_gen: int
  var reader_seen_payload: int
  var reader_torn_detected: bool
  var reader_committed_ok: bool

  action init = all {
    published_slot' = 0,
    pub_gen' = 0,
    slot_seq' = Map(0 -> 0, 1 -> 0, 2 -> 0),
    slot_gen' = Map(0 -> 0, 1 -> 0, 2 -> 0),
    slot_payload' = Map(0 -> 0, 1 -> 0, 2 -> 0),
    writer_phase' = "idle",
    writer_slot' = 0,
    writer_next' = 1,
    reader_phase' = "idle",
    reader_slot' = 0,
    reader_seq0' = 0,
    reader_seen_gen' = 0,
    reader_seen_payload' = 0,
    reader_torn_detected' = false,
    reader_committed_ok' = false,
  }

  action writerBegin = {
    val candidate = if (writer_next == published_slot) (writer_next + 1) % 3 else writer_next
    val next_after = (candidate + 1) % 3
    val odd_seq = slot_seq.get(candidate) + 1
    all {
      writer_phase == "idle",
      pub_gen < MAX_GEN,
      writer_phase' = "seq_odd",
      writer_slot' = candidate,
      writer_next' = next_after,
      slot_seq' = slot_seq.set(candidate, odd_seq),
      slot_gen' = slot_gen,
      slot_payload' = slot_payload,
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      reader_phase' = reader_phase,
      reader_slot' = reader_slot,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = reader_seen_gen,
      reader_seen_payload' = reader_seen_payload,
      reader_torn_detected' = reader_torn_detected,
      reader_committed_ok' = reader_committed_ok,
    }
  }

  action writerWritePayload = {
    val w = writer_slot
    all {
      writer_phase == "seq_odd",
      writer_phase' = "writing",
      writer_slot' = w,
      writer_next' = writer_next,
      slot_seq' = slot_seq,
      slot_gen' = slot_gen.set(w, pub_gen + 1),
      slot_payload' = slot_payload.set(w, -1),
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      reader_phase' = reader_phase,
      reader_slot' = reader_slot,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = reader_seen_gen,
      reader_seen_payload' = reader_seen_payload,
      reader_torn_detected' = reader_torn_detected,
      reader_committed_ok' = reader_committed_ok,
    }
  }

  action writerCommit = {
    val w = writer_slot
    val new_gen = pub_gen + 1
    val even_seq = slot_seq.get(w) + 1
    all {
      writer_phase == "writing",
      writer_phase' = "idle",
      writer_slot' = w,
      writer_next' = writer_next,
      slot_payload' = slot_payload.set(w, new_gen),
      slot_gen' = slot_gen.set(w, new_gen),
      slot_seq' = slot_seq.set(w, even_seq),
      published_slot' = w,
      pub_gen' = new_gen,
      reader_phase' = reader_phase,
      reader_slot' = reader_slot,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = reader_seen_gen,
      reader_seen_payload' = reader_seen_payload,
      reader_torn_detected' = reader_torn_detected,
      reader_committed_ok' = reader_committed_ok,
    }
  }

  action readerStart = {
    val s = published_slot
    val seq0 = slot_seq.get(s)
    all {
      reader_phase == "idle",
      seq0 > 0 and (seq0 % 2 == 0),
      reader_phase' = "read_meta",
      reader_slot' = s,
      reader_seq0' = seq0,
      reader_seen_gen' = 0,
      reader_seen_payload' = 0,
      reader_torn_detected' = false,
      reader_committed_ok' = false,
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      slot_seq' = slot_seq,
      slot_gen' = slot_gen,
      slot_payload' = slot_payload,
      writer_phase' = writer_phase,
      writer_slot' = writer_slot,
      writer_next' = writer_next,
    }
  }

  action readerReadMeta = {
    val s = reader_slot
    all {
      reader_phase == "read_meta",
      reader_phase' = "read_payload",
      reader_slot' = s,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = slot_gen.get(s),
      reader_seen_payload' = reader_seen_payload,
      reader_torn_detected' = false,
      reader_committed_ok' = false,
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      slot_seq' = slot_seq,
      slot_gen' = slot_gen,
      slot_payload' = slot_payload,
      writer_phase' = writer_phase,
      writer_slot' = writer_slot,
      writer_next' = writer_next,
    }
  }

  action readerReadPayload = {
    val s = reader_slot
    all {
      reader_phase == "read_payload",
      reader_phase' = "validating",
      reader_slot' = s,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = reader_seen_gen,
      reader_seen_payload' = slot_payload.get(s),
      reader_torn_detected' = false,
      reader_committed_ok' = false,
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      slot_seq' = slot_seq,
      slot_gen' = slot_gen,
      slot_payload' = slot_payload,
      writer_phase' = writer_phase,
      writer_slot' = writer_slot,
      writer_next' = writer_next,
    }
  }

  action readerValidate = {
    val seq1 = slot_seq.get(reader_slot)
    val ok = (seq1 == reader_seq0) and (seq1 % 2 == 0)
    all {
      reader_phase == "validating",
      reader_phase' = "idle",
      reader_slot' = reader_slot,
      reader_seq0' = reader_seq0,
      reader_seen_gen' = reader_seen_gen,
      reader_seen_payload' = reader_seen_payload,
      reader_torn_detected' = not(ok),
      reader_committed_ok' = ok,
      published_slot' = published_slot,
      pub_gen' = pub_gen,
      slot_seq' = slot_seq,
      slot_gen' = slot_gen,
      slot_payload' = slot_payload,
      writer_phase' = writer_phase,
      writer_slot' = writer_slot,
      writer_next' = writer_next,
    }
  }

  action step = any {
    writerBegin,
    writerWritePayload,
    writerCommit,
    readerStart,
    readerReadMeta,
    readerReadPayload,
    readerValidate,
  }

  val publishedSlotIsEven = (pub_gen == 0) or (slot_seq.get(published_slot) % 2 == 0)
  val writerNeverOverwritesPublished = (writer_phase == "idle") or (writer_slot != published_slot)
  val noTornCommittedRead =
    not(reader_committed_ok) or (reader_seen_gen > 0 and reader_seen_payload == reader_seen_gen)
  val seqMonotonic =
    SLOTS.forall(s => slot_seq.get(s) >= 0)

  val allInvariants = and {
    publishedSlotIsEven,
    writerNeverOverwritesPublished,
    noTornCommittedRead,
    seqMonotonic,
  }
}
