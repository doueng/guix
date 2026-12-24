// Fit FSRS parameters to the learner's own review history with fsrs-rs, the
// reference Rust implementation compiled to WebAssembly
// (@open-spaced-repetition/binding, MIT). Reads JSON on stdin:
//   {model, current: [w] | null, retention, tzOffsetMin, nextDayStartsAt,
//    cards: [{id, createdAt, logs: [{rating, at}]}]}
// and prints {model, w, reviews, lossBefore, lossAfter, accepted, note}.
// New parameters are accepted only when they predict the history better than
// the current ones, as Anki does.
process.env.NAPI_RS_FORCE_WASI ??= '1'
import * as F from './fsrs.mjs'

const { computeParameters, convertCsvToFsrsItemsWithCardIds, FSRSBinding } = await import('@open-spaced-repetition/binding')

async function readStdin() {
  const chunks = []
  for await (const c of process.stdin) chunks.push(c)
  return JSON.parse(Buffer.concat(chunks).toString('utf8'))
}

function csvField(v) {
  const s = String(v)
  return /[,"\r\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s
}

// The srs-benchmark revlog CSV that fsrs-rs converts: state is the card's
// state before the review (0 new, 1 learning, 2 review, 3 relearning).
export function revlogCsv(s, cards) {
  const rows = ['card_id,review_time,review_rating,review_state,review_duration']
  for (const c of cards) {
    const logs = [...c.logs].sort((a, b) => a.at - b.at)
    if (!logs.length) continue
    const { states } = F.replay(s, c.id, c.createdAt, logs)
    logs.forEach((l, i) => rows.push(`${csvField(c.id)},${l.at},${l.rating},${states[i]},0`))
  }
  return rows.join('\n') + '\n'
}

export async function optimise(input) {
  const model = input.model || 'FSRS-7'
  const s = await F.scheduler({ version: model, weights: input.current, desiredRetention: input.retention || 0.9, enableFuzz: false })
  const csv = revlogCsv(s, input.cards)
  const { items, cardIds } = convertCsvToFsrsItemsWithCardIds(Buffer.from(csv), input.nextDayStartsAt ?? 4, input.tzOffsetMin ?? 0, model)
  const reviews = input.cards.reduce((n, c) => n + c.logs.length, 0)
  if (items.length === 0) return { model, w: null, reviews, accepted: false, note: 'no reviews to learn from yet' }
  const current = input.current && input.current.length ? input.current : Array.from(s.config.weights)
  let w, lossBefore, lossAfter
  try {
    w = Array.from(await computeParameters(items, { modelVersion: model, enableShortTerm: true, numRelearningSteps: 1, cardIds, timeout: 600000 }))
    lossBefore = new FSRSBinding(current).evaluate(items, cardIds).logLoss
    lossAfter = new FSRSBinding(w).evaluate(items, cardIds).logLoss
  } catch (e) {
    // fsrs-rs refuses histories too small to learn from (NotEnoughData).
    return { model, w: null, reviews, accepted: false, note: `kept the current parameters: ${e.message}` }
  }
  const accepted = lossAfter < lossBefore
  return { model, w, reviews, items: items.length, lossBefore, lossAfter, accepted,
           note: accepted ? 'fitted to your history' : 'kept the current parameters: the fit was not better' }
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const out = await optimise(await readStdin())
  process.stdout.write(JSON.stringify(out) + '\n')
}
