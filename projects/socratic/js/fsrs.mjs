// The app's only door to FSRS: ts-fsrs, the reference TypeScript
// implementation (MIT, https://github.com/open-spaced-repetition/ts-fsrs).
// The phone bundles this file for scheduling; the optimiser imports it to
// replay history. A card's memory state is never stored as truth: it is the
// replay of its review logs through these functions.
import { DefaultScheduler, State } from 'ts-fsrs'

export const MODELS = ['FSRS-7', 'FSRS-6']

// Anki's defaults: learning steps 1m and 10m, one 10m relearning step, fuzz on.
export const CONFIG = {
  learningSteps: ['1m', '10m'],
  relearningSteps: ['10m'],
  maximumInterval: 36500,
  enableShortTerm: true,
}

export async function scheduler({ version = 'FSRS-7', weights = null, desiredRetention = 0.9, enableFuzz = true } = {}) {
  const opts = { ...CONFIG, version, desiredRetention, enableFuzz }
  if (weights && weights.length) opts.weights = weights
  return DefaultScheduler(opts)
}

export function newCard(s, id, createdAt) {
  return s.newCard({ now: new Date(createdAt), cardId: id })
}

// logs: [{rating 1-4, at epoch ms}] in time order. Returns the card after
// them and, for each review, the state the card was in before it.
export function replay(s, id, createdAt, logs) {
  let card = newCard(s, id, createdAt)
  const states = []
  for (const l of logs) {
    const now = new Date(Math.max(l.at, card.lastReviewAt ? +new Date(card.lastReviewAt) : 0))
    const r = s.review({ card, grade: l.rating, now })
    states.push(r.revlog.state)
    card = r.card
  }
  return { card, states }
}

// The due time of each grade if the card were reviewed at NOW.
export function preview(s, card, now) {
  const out = {}
  for (const p of s.preview({ card, now: new Date(now) })) out[p.grade] = +new Date(p.card.dueAt)
  return out
}

export function retrievability(s, card, now) {
  if (!card.lastReviewAt) return null
  const elapsed = s.chrono.difference(new Date(card.lastReviewAt), new Date(now))
  return s.model.forgettingCurve(card, elapsed)
}

export function isNew(card) { return card.state === State.New }
export function stateName(card) { return ['new', 'learning', 'review', 'relearning'][card.state] }
export function due(card) { return +new Date(card.dueAt) }
