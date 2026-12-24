// The optimiser end to end on a synthetic learner, through the real fsrs-rs.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import * as F from '../../js/fsrs.mjs'
import { optimise, revlogCsv } from '../../js/optimise.mjs'

const DAY = 86400000

// A learner who forgets faster than the defaults expect: recall follows a
// curve with half the default stability, sampled with a fixed seed.
async function learner(model, nCards) {
  const s = await F.scheduler({ version: model, enableFuzz: false })
  let seed = 7
  const rnd = () => (seed = (seed * 16807) % 2147483647) / 2147483647
  const cards = []
  for (let c = 0; c < nCards; c++) {
    const createdAt = Date.UTC(2026, 0, 1) + c * 3600000
    let card = F.newCard(s, `c${c}`, createdAt)
    const logs = []
    let at = createdAt
    for (let i = 0; i < 8; i++) {
      const r = F.retrievability(s, { ...card, stability: card.stability / 2, stabilityFast: (card.stabilityFast ?? 0) / 2 }, at)
      const rating = logs.length === 0 ? (rnd() < 0.7 ? 3 : 1) : (rnd() < (r ?? 1) ? 3 : 1)
      logs.push({ rating, at })
      card = s.review({ card, grade: rating, now: new Date(at) }).card
      at = Math.max(at + 60000, F.due(card))
    }
    cards.push({ id: `c${c}`, createdAt, logs })
  }
  return cards
}

test('the CSV states come from replay: first review new', async () => {
  const s = await F.scheduler({ version: 'FSRS-7', enableFuzz: false })
  const csv = revlogCsv(s, [{ id: 'a', createdAt: 500, logs: [{ rating: 3, at: 1000 }, { rating: 3, at: 1000 + 5 * DAY }] }])
  const rows = csv.trim().split('\n')
  assert.equal(rows[0], 'card_id,review_time,review_rating,review_state,review_duration')
  assert.equal(rows[1], 'a,1000,3,0,0')
  assert.notEqual(rows[2].split(',')[3], '0')
})

for (const model of ['FSRS-7', 'FSRS-6']) {
  test(`${model}: fitting a fast-forgetting learner lowers the log loss and is accepted`, async () => {
    const cards = await learner(model, 150)
    const out = await optimise({ model, current: null, cards, tzOffsetMin: 0 })
    assert.equal(out.model, model)
    assert.equal(out.w.length, model === 'FSRS-7' ? 34 : 21)
    assert.ok(out.w.every(Number.isFinite))
    assert.ok(out.lossAfter < out.lossBefore, `${out.lossAfter} < ${out.lossBefore}`)
    assert.equal(out.accepted, true)
  })
}

test('fitting again from fitted parameters keeps them unless it is better', async () => {
  const cards = await learner('FSRS-7', 120)
  const first = await optimise({ model: 'FSRS-7', current: null, cards })
  const again = await optimise({ model: 'FSRS-7', current: first.w, cards })
  assert.equal(again.accepted, again.lossAfter < again.lossBefore)
})

function parseCsvRow(line) {
  const fields = []
  let cur = ''
  let inQuotes = false
  for (let i = 0; i < line.length; i++) {
    const ch = line[i]
    if (inQuotes) {
      if (ch === '"' && line[i + 1] === '"') { cur += '"'; i++ }
      else if (ch === '"') inQuotes = false
      else cur += ch
    } else if (ch === '"') {
      inQuotes = true
    } else if (ch === ',') {
      fields.push(cur); cur = ''
    } else {
      cur += ch
    }
  }
  fields.push(cur)
  return fields
}

test('revlogCsv escapes card IDs with commas, quotes and newlines', async () => {
  const s = await F.scheduler({ version: 'FSRS-7', enableFuzz: false })
  const trickyIds = ['plain', 'has,comma', 'has"quote', 'has,"both"', 'multi\nline']
  for (const id of trickyIds) {
    const csv = revlogCsv(s, [{ id, createdAt: 500, logs: [{ rating: 3, at: 1000 }] }])
    const body = csv.slice(csv.indexOf('\n') + 1, -1)
    const cols = parseCsvRow(body)
    assert.equal(cols.length, 5, `expected 5 columns for id ${JSON.stringify(id)}, got ${JSON.stringify(cols)}`)
    assert.equal(cols[0], id)
    assert.equal(cols[1], '1000')
    assert.equal(cols[2], '3')
    assert.equal(cols[3], '0')
    assert.equal(cols[4], '0')
  }
})
