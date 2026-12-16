// Formal model of kaj's phone delta-sync backpressure & viewport ownership.
module kaj_phone_sync {
  pure val MAX_IN_FLIGHT = 2
  pure val MAX_GEN = 10

  var server_gen: int
  var sent_gen: int
  var ack_gen: int
  var in_flight: int
  var laptop_mapped: bool
  var fit_to_phone: bool
  var pty_resized_by_phone: bool

  action init = all {
    server_gen' = 0,
    sent_gen' = 0,
    ack_gen' = 0,
    in_flight' = 0,
    laptop_mapped' = true,
    fit_to_phone' = false,
    pty_resized_by_phone' = false,
  }

  action serverPublish = all {
    server_gen < MAX_GEN,
    server_gen' = server_gen + 1,
    sent_gen' = sent_gen,
    ack_gen' = ack_gen,
    in_flight' = in_flight,
    laptop_mapped' = laptop_mapped,
    fit_to_phone' = fit_to_phone,
    pty_resized_by_phone' = false,
  }

  action sendDelta = all {
    server_gen > sent_gen,
    in_flight < MAX_IN_FLIGHT,
    server_gen' = server_gen,
    sent_gen' = server_gen,
    ack_gen' = ack_gen,
    in_flight' = in_flight + 1,
    laptop_mapped' = laptop_mapped,
    fit_to_phone' = fit_to_phone,
    pty_resized_by_phone' = false,
  }

  action receiveAck = all {
    in_flight > 0,
    ack_gen < sent_gen,
    server_gen' = server_gen,
    sent_gen' = sent_gen,
    ack_gen' = sent_gen,
    in_flight' = in_flight - 1,
    laptop_mapped' = laptop_mapped,
    fit_to_phone' = fit_to_phone,
    pty_resized_by_phone' = false,
  }

  action toggleLaptop = all {
    laptop_mapped' = not(laptop_mapped),
    server_gen' = server_gen,
    sent_gen' = sent_gen,
    ack_gen' = ack_gen,
    in_flight' = in_flight,
    fit_to_phone' = fit_to_phone,
    pty_resized_by_phone' = false,
  }

  action phoneRequestResize = all {
    not(laptop_mapped) and fit_to_phone,
    pty_resized_by_phone' = true,
    server_gen' = server_gen,
    sent_gen' = sent_gen,
    ack_gen' = ack_gen,
    in_flight' = in_flight,
    laptop_mapped' = laptop_mapped,
    fit_to_phone' = fit_to_phone,
  }

  action toggleFit = all {
    fit_to_phone' = not(fit_to_phone),
    server_gen' = server_gen,
    sent_gen' = sent_gen,
    ack_gen' = ack_gen,
    in_flight' = in_flight,
    laptop_mapped' = laptop_mapped,
    pty_resized_by_phone' = false,
  }

  action step = any {
    serverPublish,
    sendDelta,
    receiveAck,
    toggleLaptop,
    toggleFit,
    phoneRequestResize,
  }

  val boundedInFlight = in_flight >= 0 and in_flight <= MAX_IN_FLIGHT
  val orderedGens = ack_gen <= sent_gen and sent_gen <= server_gen
  val laptopOwnsPtySize = not(laptop_mapped and pty_resized_by_phone)
  val allInvariants = and { boundedInFlight, orderedGens, laptopOwnsPtySize }
}
