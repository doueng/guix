// The FSRS the app ships (js/fsrs.mjs over ts-fsrs) against independent
// reference values: fsrs-rs and srs-benchmark for FSRS-7 (via ts-fsrs's own
// spec), and py-fsrs's tests for FSRS-6.
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import * as F from '../../js/fsrs.mjs'

const DAY = 86400000
const ref7 = JSON.parse(readFileSync(new URL('../vectors/fsrs7-reference.json', import.meta.url)))
const ref6 = JSON.parse(readFileSync(new URL('../vectors/fsrs6-py-fsrs.json', import.meta.url)))

function close(actual, expected, key, what) {
  const tol = Math.max(1e-7, Math.abs(expected) * 1e-4)
  assert.ok(Math.abs(actual - expected) <= tol, `${what} ${key}: ${actual} vs ${expected}`)
}

test('FSRS-7: replaying review logs gives the reference memory states', async () => {
  const s = await F.scheduler({ version: 'FSRS-7', enableFuzz: false })
  for (const [h, { history, states }] of ref7.histories.entries()) {
    let t = Date.UTC(2026, 0, 1, 12)
    const logs = history.map(({ deltaT, rating }) => ({ rating, at: (t += Math.round(deltaT * DAY)) }))
    for (let i = 1; i <= logs.length; i++) {
      const { card } = F.replay(s, `h${h}`, logs[0].at, logs.slice(0, i))
      for (const k of ['stability', 'stabilityFast', 'difficulty']) close(card[k], states[i - 1][k], k, `history ${h} review ${i}`)
    }
  }
})

test('FSRS-7: each grade from each reference state, recall and intervals', async () => {
  const s = await F.scheduler({ version: 'FSRS-7', enableFuzz: false })
  for (const c of ref7.cases) {
    if (c.input) close(s.model.forgettingCurve(c.input, c.elapsedDays), c.retrievability, 'R', 'case')
    c.next.forEach((expected, i) => {
      const actual = s.model.step({ memoryState: c.input, elapsedDays: c.elapsedDays, rating: i + 1 })
      for (const k of ['stability', 'stabilityFast', 'difficulty']) close(actual[k], expected.state[k], k, `grade ${i + 1}`)
      for (const { retention, interval } of expected.intervals) {
        const got = s.model.nextInterval(expected.state, retention)
        assert.ok(Math.abs(got - interval) <= Math.max(1e-8, interval * 2e-3), `interval at ${retention}: ${got} vs ${interval}`)
      }
    })
  }
})

test('FSRS-6: py-fsrs interval history for Good x6, Again x2, Good x5', async () => {
  const s = await F.scheduler({ version: 'FSRS-6', enableFuzz: false })
  const v = ref6.review_card
  let at = Date.parse(v.start)
  const logs = []
  const ivls = []
  for (const rating of v.ratings) {
    logs.push({ rating, at })
    const { card } = F.replay(s, 'py', logs[0].at, logs)
    ivls.push(Math.floor((F.due(card) - +new Date(card.lastReviewAt)) / DAY))
    at = F.due(card)
  }
  assert.deepEqual(ivls, v.intervals)
})

test('FSRS-6: py-fsrs memory state after Again then Good x5', async () => {
  const s = await F.scheduler({ version: 'FSRS-6', enableFuzz: false })
  const v = ref6.memo_state
  let at = Date.parse(v.start)
  const logs = v.ratings.map((rating, i) => ({ rating, at: (at += v.gaps_days[i] * DAY) }))
  const { card } = F.replay(s, 'py', logs[0].at, logs)
  assert.ok(Math.abs(card.stability - v.stability) <= 1e-4, `S ${card.stability}`)
  assert.ok(Math.abs(card.difficulty - v.difficulty) <= 1e-4, `D ${card.difficulty}`)
})

test('the state before each review is what the optimiser needs: new, then learning or review', async () => {
  const s = await F.scheduler({ version: 'FSRS-7', enableFuzz: false })
  const t = Date.UTC(2026, 0, 1)
  const { states } = F.replay(s, 'x', t, [{ rating: 1, at: t }, { rating: 3, at: t + 60000 }, { rating: 3, at: t + 3 * DAY }])
  assert.equal(states[0], 0)
  assert.ok(states.slice(1).every(x => x >= 1 && x <= 3))
})

test('fuzz is deterministic per card, so replays agree across devices', async () => {
  const s = await F.scheduler({ version: 'FSRS-7' })
  const t = Date.UTC(2026, 0, 1)
  const logs = [3, 3, 3, 3].map((rating, i) => ({ rating, at: t + i * 20 * DAY }))
  const a = F.replay(s, 'card-1', t, logs).card
  const b = F.replay(await F.scheduler({ version: 'FSRS-7' }), 'card-1', t, logs).card
  assert.equal(F.due(a), F.due(b))
})
