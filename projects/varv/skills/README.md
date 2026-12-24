# varv's skills

Each skill is `<name>/SKILL.md`. config/init.clj lists them for every Worker
and the Router. Besides `name` and `description`, a skill's header records why
it exists and when it can go, so skills that no longer earn their tokens get
retired instead of piling up:

- `created-because:` the friction behind it, citing the vents (v12) and
  sessions (super-W685) or thread (T487) it came from.
- `retire-when:` an observable condition, such as "no vent about X for 30
  days" or "varv does Y itself".

The skill reviewer (varv.super.skill-review, T497) proposes new skills, edits
and retirements from the open vents, at most four per run, as asks the person
accepts, defers or dismisses. test/varv/skill_review_test.clj fails when a
skill here lacks either field.
