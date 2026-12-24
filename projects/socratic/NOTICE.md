# Credits and licences

- The tutoring method is Jane Street's socratic-tutor skill, used unchanged:
  https://github.com/janestreet/agent_skills/blob/master/socratic-tutor/SKILL.md
  MIT licence, copyright 2026 Jane Street Group, LLC. A copy and its licence
  are in resources/socratic-tutor.
- The text of Julius Caesar is the Folger Shakespeare edition, edited by
  Barbara A. Mowat and Paul Werstine with Michael Poston and Rebecca Niles,
  Folger Shakespeare Library, https://www.folger.edu/explore/shakespeares-works/julius-caesar/
  It is licensed under Creative Commons Attribution-NonCommercial 3.0
  Unported (https://creativecommons.org/licenses/by-nc/3.0/); this app uses
  it non-commercially, with attribution. The play itself is in the public
  domain. subjects/julius-caesar.edn is derived from Folger's TEIsimple file.
- ts-fsrs (https://github.com/open-spaced-repetition/ts-fsrs) and
  @open-spaced-repetition/binding, which compiles fsrs-rs
  (https://github.com/open-spaced-repetition/fsrs-rs) to WebAssembly: MIT,
  the Open Spaced Repetition project. Bundled into the built app and
  optimiser.
- test/vectors: reference values from ts-fsrs's FSRS-7 spec (computed with
  fsrs-rs and srs-benchmark) and from py-fsrs's tests
  (https://github.com/open-spaced-repetition/py-fsrs), MIT.
- src/socratic/sqlite.clj is babashka.sqlite by Michiel Borkent, MIT.
- Replicant by Christian Johansen, MIT.
