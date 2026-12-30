# varv skills

Each skill lives at `<name>/SKILL.md`. `config/init.clj` injects `(skill-index)` into Worker/standalone system prompts, and `/skill:NAME` expands a skill in any session.

In addition to `name` and `description`, every skill frontmatter must declare:
- `created-because:` the friction/vents/sessions motivating the skill.
- `retire-when:` an observable retirement condition.

`varv.super.skill-review` proposes skill additions, edits, and retirements from open vents, and `test/varv/skill_review_test.clj` enforces both fields on every skill in this directory.
