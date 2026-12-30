# Socratic feature map

Sweep order for broad regressions (or open only the file matching your change):

1. [subjects-and-guides](subjects-and-guides.md): subject catalog, Folger TEI / guide EDN import, starter cards, passage/ref rendering.
2. [tutor-session](tutor-session.md): Socratic tutoring sessions (`claude -p`, no tools), multi-turn conversation, generated cards.
3. [fsrs-reviews-and-sync](fsrs-reviews-and-sync.md): offline `ts-fsrs` scheduling, IndexedDB store, server SQLite sync.
4. [optimiser-and-export](optimiser-and-export.md): `fsrs-rs` WASM parameter fitter (`min-reviews` gate), manual card editing.
5. [multi-surface-journeys](multi-surface-journeys.md): subject pick → tutor turn → save card → offline FSRS review → sync round-trip.

## Entry contract

Every feature file uses the same four H2 headings:
1. `Sub-features`
2. `How to get to it (user POV)`
3. `Driving it with WebKit / snabb`
4. `Gotchas`
