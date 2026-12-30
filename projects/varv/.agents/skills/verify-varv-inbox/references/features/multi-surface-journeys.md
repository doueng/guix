# Multi-surface journeys

Journeys spanning multiple varv Inbox features on a throwaway controller.

## Multi-thread streaming isolation + keyboard nav + reply
1. Seed a throwaway controller with 3 threads: thread A streaming transcript updates, thread B with an open `:question` ask, thread C idle.
2. Open the Inbox at laptop width (`thread-list-and-keys.md`), step with `j`/`k` from A to B while A receives SSE `transcript` events (`streaming-and-transcript.md`).
3. Submit a pick+note reply on B (`asks-and-replies.md`), step back to A, and confirm A's transcript kept updating without losing state or leaking into B.

## Phone viewport + offline reconnect + widget state
1. Open at 390×844 phone viewport (`snabb test:phone-look-e2e` / `snabb test:detail-layout-e2e`).
2. Toggle offline, emit a controller event, come back online (`snabb test:reconnect-e2e`), and confirm the Inbox resyncs and an open widget retains its persisted `/api/docs/state`.
