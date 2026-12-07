# pstack principles for varv wf

The 16 `principle-*` skills referenced by `src/varv/workflows/*.edn` come from the MIT-licensed pstack plugin in https://github.com/cursor/plugins, at pstack 0.15.36, commit `c742dd61706fbacc1b95f1a20b7b988cf096ce6c`, with upstream text unchanged. Keep the MIT license with them.

`varv.workflow` inlines the principles a workflow phase names into its brief (including into the Worker's opening prompt via `varv.super`). They are not Pi or varv skills: nothing loads them from a skill directory. The rest of the pstack bundle, the Pi poteto-mode extension, and the 9 unreferenced principle directories (including `benchmark-checklist`) were removed on 2026-12-07; jj history has them.

To update, refresh the upstream checkout through the librarian workflow, copy the changed files over, record the new commit here and in `desktop/upstream.edn`, and run `cd desktop/build/varv && bb test:workflow`.
