# pstack principles for varv wf

The `principle-*` skills and `benchmark-checklist` come from the MIT-licensed pstack plugin in https://github.com/cursor/plugins, at pstack 0.15.36, commit `c742dd61706fbacc1b95f1a20b7b988cf096ce6c`, with upstream text unchanged. Keep the MIT license with them.

`varv.workflow` inlines the principles a workflow phase names into its brief. They are not Pi or varv skills: nothing loads them from a skill directory. The rest of the pstack bundle and the Pi poteto-mode extension were removed on 2026-12-07; jj history has them. A few principles still name skills that left with it, such as `show-me-your-work` and `typescript-best-practices`; the text stays as upstream wrote it.

To update, refresh the upstream checkout through the librarian workflow, copy the changed files over, record the new commit here and in `desktop/upstream.edn`, and run `cd desktop/build/varv && bb test:workflow`.
