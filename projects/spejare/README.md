# spejare

Spejare (Swedish: scout) is a co-pilot for the live desktop. It looks at the
screen, marks what you ask about, and, only when you approve it, moves the
pointer and types. This is phase 1, Mode B. The caged background desktop
(Mode A) is named in the policy but refused, because nothing starts one yet.

## Use

    bin/spejare annotate "circle the budget window"
    bin/spejare annotate "arrow to the save button" --image shot.png
    bin/spejare annotate --dry-run "box 100,200 300x80"
    bin/spejare clear
    bin/spejare control "click budget; type 42; press enter"
    bin/spejare voice --asr moonshine --mode annotate
    bin/spejare voice --mode annotate --toggle        # Cmd+Space o a

- `annotate` only draws. The prompt's words pick the shape (circle, box,
  arrow, label). It prints the marks and draws them with
  `segel.main/set-annotations!`. A segel without that function gets nothing,
  and the command says so and exits 1.
- `clear` removes the marks. So does Escape in segel.
- `control` takes steps separated by `;` or `then`: `click TARGET`,
  `move TARGET`, `type TEXT`, `press CHORD`. A target is a window's name or
  `X,Y`. A session lasts at most 120 s, counted
  from when it asks for approval, and ends at the first refusal.
- `voice` ends a running dictation (`eko dictation start` begins one) and uses
  what was said as the prompt. With `--toggle` it starts an eko dictation when
  none is running, so one key pressed twice does both.

One EDN map on stdout says what happened, and a sentence for people goes to
stderr. Exit codes: 0 done, 1 failed or unavailable, 2 usage, 3 refused,
4 nothing found or said.

The segel socket is `--segel-socket`, else SEGEL_SOCKET, else /tmp/segel.sock.

## What control needs

- **Approval.** Each session needs a biogate approval (`cua_live_control`).
  Enter, a click on something named submit, send, delete and the like, and a
  click that pays each need one of their own. No biogate, a denial or a
  malformed answer is a refusal. A biogate built before it knew the `cua_*`
  actions denies every live session; `make switch` replaces it. The session's
  token goes on to segel, which arms its agent seat only for one that biogate
  signed for this action and user, that has not expired and that it has not
  seen before. So a program that talks to segel without spejare gets no seat
  either.
- **A still window.** Before each action spejare compares segel's hash of the
  window it aims at, and of what covers it, with the one the action was planned
  on. A change is `:stale-version`. Other windows may change, and so may a
  terminal's blinking cursor where segel draws it (SGTG), as in Kaj.
- **You, hands off.** Any key, click or touch of yours takes segel's agent
  seat back. The session stops with `:human-preempted`.

A target outside every window, or a segel that cannot hash one window, is
checked against the whole frame instead.

Segel compares the hash again in the same call that delivers the input, and
drops the input itself once you have touched anything. Up to 16 characters go
in one call, so that many may still arrive as you grab the keyboard.

Input goes through segel's agent seat, not through roder. Segel hears roder as
a keyboard and mouse of yours, so roder's first key would end the session.
Typing assumes a US layout. A segel without a frame hash and an agent seat is
refused control.

Which click counts as submitting is judged from the words of your step. A
click on `900,400` is an ordinary click, whatever is there.

`--allow-test-cap` stands in for biogate, and only on a segel named with
`--segel-socket` that is not the session's own or in the runtime directory.

## How it finds things

| tier | when | sees |
|---|---|---|
| local | the prompt gives numbers, or no other tier answers | window names |
| jev | TYPESAFE_API_KEY is set, and no `--image` | window names |
| vlm | OPENROUTER_API_KEY, ANTHROPIC_API_KEY or OPENAI_API_KEY is set | one cropped picture |

Without a key everything stays on this machine, and `--image` is not used. With a VLM key, a picture of
the screen goes to that provider when the first two tiers do not answer. Keys
are read from the environment. Values that look like secrets are cut from
prompts, window names and error text, but not from pictures.
SPEJARE_VLM_MODEL picks another model.

## Parts

- malm/spejare_gate.malm: the policy, as pure functions. Z3 proves that a
  read-only session only draws, that no input passes on a stale frame or
  after you took over, and that submit, credential, payment and starting
  control all need approval. zig/spejare_gate_malm.zig is generated from it.
- zig/main.zig: `spejare-gate`, the policy as a line protocol.
- src/spejare/paths.clj: where the programs it runs are.
- src/spejare/broker.clj: runs a prompt, and asks the gate before every mark
  and every action.
- src/spejare/perceive.clj, local.clj: the tiers. keys.clj: text as key codes.
  segel.clj, biogate.clj,
  wire.clj: the sockets. redact.clj: secrets.
- src/spejare/facts.clj: records mode, tier, refusal, approval and step time
  in virke's fact store, never prompts or typed text. VIRKE_FACTS_DISABLE=1
  turns it off.

The proofs cover the policy's answers. That the broker asks at the right
moment is tested, not proved.

## Build and check

From /home/engstrand/guix:

    bazel build //projects/spejare:spejare_gate
    bazel test --config=fast //projects/spejare/...   # proofs and property tests
    bazel test //projects/spejare:e2e_test            # bin/spejare on a throwaway segel

`e2e_test` builds `//projects/segel` too, and needs a desktop's Guix profiles
(sway, ghostty). It is tagged manual, so only its own name runs it.

`bin/spejare` runs the gate at SPEJARE_GATE_BIN, else the one Bazel built, else
build/spejare-gate. `voice --asr moonshine` runs SPEJARE_MOONSHINE_BIN, else
/home/engstrand/guix/projects/moonshine-mini/bin/moonshine-mini, else
`moonshine-mini` on PATH.

Without Bazel, from /home/engstrand/guix/projects/spejare:

    zig build        # build/spejare-gate (Zig 0.17.1)
    ./check.sh       # everything below
    ./check.sh core  # without the headless segel, for a build machine

check.sh proves the policy, checks that the generated Zig is current, builds,
runs the property tests (test/run.clj) and drives bin/spejare against a
throwaway headless segel (test/e2e.clj). It never touches the live desktop.
A failed property prints a seed; `SPEJARE_PROP_SEED=N snabb test/run.clj NS`
replays it.
