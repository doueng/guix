# spejare

Spejare (Swedish: scout) is a co-pilot for the live desktop. It looks at the
screen, marks what you ask about, and, only when you approve it, moves the
pointer and types. You can spell the steps out yourself (`control`), let a
model plan them toward a goal (`do`), have it only show you what to do
(`guide`), or let a coding agent ask for single steps over MCP. The caged
background desktop (Mode A) is named in the policy and nothing here enters
it, because nothing starts a cage yet.

## Use

    bin/spejare annotate "circle the budget window"
    bin/spejare annotate "arrow to the save button" --image shot.png
    bin/spejare annotate --dry-run "box 100,200 300x80"
    bin/spejare clear
    bin/spejare control "click budget; type 42; press enter"
    bin/spejare do "rename the open file to notes-2026"
    bin/spejare do --approval dry-run "export the budget as PDF"
    bin/spejare guide "show me how to add a column"
    bin/spejare steer "use the second sheet"      # to a running do or guide
    bin/spejare pause | resume | abort | status
    bin/spejare voice --asr moonshine --mode annotate
    bin/spejare voice --mode annotate --toggle        # Cmd+Space oa
    # Hold Cmd+Alt+M: press starts eko + --snapshot, release runs voice --mode annotate

- `annotate` only draws. The prompt's words pick the shape (circle, box,
  arrow, label). It prints the marks and draws them with
  `segel.main/set-annotations!`. A segel without that function gets nothing,
  and the command says so and exits 1.
- `clear` removes the marks. So does Escape in segel.
- `control` takes steps separated by `;` or `then`: `click TARGET`,
  `move TARGET`, `type TEXT`, `press CHORD`. A target is a window's name or
  `X,Y`. A session lasts at most 120 s, counted
  from when it asks for approval, and ends at the first refusal.
- `do` and `guide` are described under [A planner](#a-planner).
- `voice` ends a running dictation (`eko dictation start` begins one) and uses
  what was said as the prompt. With `--toggle` it starts an eko dictation when
  none is running, so one key pressed twice does both. While a `do` or `guide`
  runs, what you say steers it instead.

One EDN map on stdout says what happened, and a sentence for people goes to
stderr. Exit codes: 0 done, 1 failed, unavailable or stopped short, 2 usage,
3 refused, 4 nothing found or said. A `voice` command is started from a key,
with no terminal to read, so what went wrong is also put on the screen as a
label, and spoken through `tala` unless `SPEJARE_SPEAK=0`.

The segel socket is `--segel-socket`, else `SEGEL_SOCKET`, else the live session socket under `XDG_RUNTIME_DIR` (`segel-session.display` or `WAYLAND_DISPLAY`), else `/tmp/segel.sock`.

## What control needs

These hold for every way in, `control`, `do` and MCP alike, because all of
them hand their steps to one broker.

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
  seat back. `control` stops with `:human-preempted`; `do` pauses.

A target outside every window, or a segel that cannot hash one window, is
checked against the whole frame instead.

Segel compares the hash again in the same call that delivers the input, and
drops the input itself once you have touched anything. Up to 16 characters go
in one call, so that many may still arrive as you grab the keyboard.

Input goes through segel's agent seat, not through roder. Segel hears roder as
a keyboard and mouse of yours, so roder's first key would end the session.
Typing assumes a US layout. A segel without a frame hash and an agent seat is
refused control.

In `control`, which click counts as submitting is judged from the words of
your step. A click on `900,400` is an ordinary click, whatever is there.

`--allow-test-cap` stands in for biogate, and only on a segel named with
`--segel-socket` that is not the session's own or in the runtime directory.

## How it finds things

| tier | when | sees |
|---|---|---|
| local | the prompt gives numbers, points with the cursor, or asks for one window by name as a window; or no other tier answers | window names |
| jev | TYPESAFE_API_KEY or `~/.env/jev` is present, and no `--image` | window names |
| ocr | `tesseract` is on PATH, or SPEJARE_OCR_BIN names it | one cropped PPM picture, on this machine |
| local-vlm | SPEJARE_LOCAL_VLM_URL is set | one cropped PNG picture, on this machine |
| d1 | OPENROUTER_API_KEY or `~/.env/open_router` is present (`liquid/d1.3` -> `liquid/d1.3-ultra` via OpenRouter Decisions API + 2x zoom + batch grounding) | one cropped PNG picture |

Without a key everything stays on this machine. With `OPENROUTER_API_KEY` (or
`~/.env/open_router`; set `OPENROUTER_API_KEY=""` to disable), a picture of the
screen goes to OpenRouter's Decisions API (`liquid/d1.3`, escalating uncertain
boxes to `liquid/d1.3-ultra`) when no local tier answers. `--image` needs one
of the last three tiers. Values that look like secrets are cut from prompts,
window names and error text, but not from pictures. `SPEJARE_D1_MODEL` and
`SPEJARE_D1_ESCALATE_MODEL` override the OpenRouter Decisions models.

- **A private window is shown to no tier.** A password manager or a system
  prompt (polkit, pinentry, biogate, the greeter) loses its title before any
  tier sees the window list. While one shows in the focused window's part of
  the screen, the three tiers that read pixels are not asked at all, on any
  command. A picture you give with `--image` is yours to show.
- **A window by name.** "circle the budget window" says that it means a
  window. When every other word it names is in one window's title or class,
  and in no other's, that window is the answer and no model or picture is
  asked. "click budget" does not say so, and goes through the tiers.
- **This, here.** "click this", "circle what is under the cursor" and the like
  mean the topmost window under the cursor, or the cursor's place where no
  window is. `click this` clicks at the cursor, not in the window's middle.
- **Jev is asked twice** when there are two windows or more, the second time
  with the list in another order. If it then picks another window, it went by
  place in the list, and the next tier is asked.
- **OCR** answers only when the words you name, or quote, are at exactly one
  place in the picture. No tesseract, or a failing one, is skipped.
- **The local model** is any server that speaks OpenAI's chat completions, such
  as llama-server: `SPEJARE_LOCAL_VLM_URL=http://127.0.0.1:8080/v1/chat/completions`.
  SPEJARE_LOCAL_VLM_MODEL names the model, else `gemma-4-E2B-it`. Only
  127.0.0.1, localhost and [::1] are accepted; another host is a usage error,
  and a redirect is not followed.
- **The same picture is not looked at twice.** What the last three tiers find
  is kept for the last 64 pairs of picture and prompt, as long as the process
  runs. A window that segel gives no hash is always looked at anew.

## A second opinion

With SPEJARE_LOCAL_VLM_URL set, the broker also asks that model about each
ordinary click, scroll, drag, text and chord: could this send, buy, delete,
run or reveal something? It gets the app, the window names and the step, with
the text to type, and no picture. Only a plain `no` lets the step run as
before. Any other answer, or none, asks you through biogate for that step, as
for a submit. It can only add questions: what the rules hold back is not put
to it. So a local server that is down makes spejare ask about every step.

## A planner

`do GOAL` lets a model propose one step a turn toward the goal, and `guide
GOAL` lets it only point: it marks the next thing for you to do and waits
until the screen changes. The planner is the model at OpenRouter that
`SPEJARE_PLANNER_MODEL` names, or the local model under `--privacy
local-only`, or when a private window shows. It is given the goal, the window
list and, when no private window shows, a picture of the screen.

The planner is not trusted, and sends nothing itself. Each proposal becomes
steps as data, and before the broker runs one:

- **It is held to the agents' app policy**, the one the MCP server uses.
  Terminals, password managers and system prompts are refused, and in a code
  editor every step asks you first. The window is checked again at the moment
  of each input.
- **What a click commits is read off the screen.** The words the planner
  uses for the target and for its intent, the name the tiers found it by, and
  what tesseract reads at that spot are all judged together, and the strictest
  decides. A planner cannot talk a Pay button down by calling it "the blue
  button". The approval you are shown starts with the screen's words. A
  payment whose amount nothing shows is asked as amount `unknown`. Without
  tesseract a click on bare coordinates is still only as risky as its words;
  `--approval per-step` asks about every step.
- **It is bound to what the planner saw.** A step runs only while the window
  it was found in still shows what it showed then. Otherwise the planner is
  asked again, a few times.

While it runs, `do` prints each step to stderr and listens on a private socket
(`--session-socket`, else `SPEJARE_SESSION_SOCKET`, else
`$XDG_RUNTIME_DIR/spejare-session.sock`):

- `steer TEXT` tells the planner something, or answers its question. `stop`,
  `cancel` and the like end the run.
- `pause` holds it before the next step and gives the agent seat back;
  `resume` asks biogate for a new session and goes on. Your own key or touch
  pauses it the same way. A pause nobody resumes ends after five minutes.
- `abort` ends it. `status` says what it is doing.

The socket steers a run that you started. It cannot start one, and cannot
change what the run may do. A session that runs out after 120 s is asked for
again rather than left half done.

`do` is done only when the planner's claim holds against what spejare kept:
the state hash changed; a window or control now shows a text, of three
characters or more and taken literally, that was not there at the start;
OpenRouter's picture model confirms a before and after, where privacy lets
pictures leave; or a file of the named pattern came to `~/Downloads` since
the start. A run that changed nothing may
finish as it is. The first two are weak evidence, and say so.

`--approval` is `smart` (the rules above), `per-step`, or `dry-run`, which
shows each step and sends none. `--privacy` is `hybrid` or `local-only`.
`--speed fastest` drops the pause that shows a step before it runs.
`--max-steps` is at most 100, 25 unless set. A value that is none of these is
a usage error. The same can stand in `~/.config/spejare/prefs.edn`
(`:approval`, `:privacy`, `:speed`, `:max-steps`, `:planner-model`,
`:planner-endpoint`, `:custom-instructions`, `:speak?`) or in `SPEJARE_*`
variables.

## MCP server

`bin/spejare-mcp` is a stdio JSON-RPC 2.0 MCP server, one message per line.
Its tools are `look`, `annotate`, `clear`, `click`, `type`, `press` and
`screenshot`. `screenshot` is off unless you start it with
`SPEJARE_MCP_ALLOW_SCREENSHOT=1`, and it never shows a private window. Input
is refused when the window it would land in is an off-limits app (a terminal,
a password manager or a system prompt), and every step in a code editor asks
you through biogate first. Each call is a session of its own, which you
approve.

## Speech

`voice` drops the fillers a step opens with (okay, um, uh, hey spejare) and
takes the last of a self-correction: "click budget, actually notes" clicks
notes, as the verb need not be said again. The pause has to be there as punctuation, so a window called
"What I actually said" keeps its name. Quoted text and what a `type` step types
stay as you said them.

With `--toggle` (or `--snapshot` before a hold-to-talk `voice` call), the first
press notes where the cursor is and the hashes of what is there, without window
names, in spejare-voice.edn in XDG_RUNTIME_DIR (else in /tmp), readable by you
alone. The stop/second press reads and removes it. If what you pointed at still
looks the same, "this" means that, wherever the cursor went as you spoke; else
it means where the cursor is now.

## Parts

Every front end turns what it was asked into steps as data. Two pure modules
say what a step may do, and one broker is the only code that sends input.

    command line, voice     controls DSL     planner (do)     MCP tools
    local.clj               controls.clj     loop.clj         mcp.clj
          |                      |                \             /
          |                      |                 agent.clj         admits an agent's step
          |                      |                     |
          +----------------------+---------------------+
                                 |
          risk.clj   what a step may commit: its words, its keys, the screen's words
          apps.clj   which windows are private, and which no agent may control
                                 |
          broker.clj   settle, ask the gate, ask you, act: the only caller of :act!
                                 |
          gate.clj -> spejare-gate     segel.clj     biogate.clj     perceive.clj

- malm/spejare_gate.malm: the policy, as pure functions. Z3 proves that a
  read-only session only draws, that no input passes on a stale frame or
  after you took over, and that submit, credential, payment and starting
  control all need approval. zig/spejare_gate_malm.zig is generated from it.
- zig/main.zig: `spejare-gate`, the policy as a line protocol.
- src/spejare/broker.clj: opens a session, runs one step at a time and closes
  it, and asks the gate before every mark and every action.
- src/spejare/risk.clj, apps.clj: the one list of words and keys that commit,
  and the one list of private and off-limits apps.
- src/spejare/agent.clj: holds a step that you did not type or say to
  apps.clj before the broker gets it, and again at each input.
- src/spejare/loop.clj, planner.clj, router.clj, evidence.clj, session.clj,
  prefs.clj: `do` and `guide`.
- src/spejare/perceive.clj, local.clj, ocr.clj: the tiers. keys.clj: text as
  key codes. segel.clj, biogate.clj, wire.clj: the sockets. redact.clj:
  secrets. paths.clj: where the programs it runs are.
- src/spejare/facts.clj: records mode, tier, refusal, approval and step time
  in virke's fact store, never prompts or typed text. VIRKE_FACTS_DISABLE=1
  turns it off.

The proofs cover the policy's answers. That the broker asks at the right
moment, and that every front end goes through it, is tested, not proved.

## Build and check

From /home/engstrand/guix:

    bazel build //projects/spejare:spejare_gate
    bazel test --config=fast //projects/spejare/...   # proofs and property tests
    bazel test //projects/spejare:e2e_test            # bin/spejare on a throwaway segel

`e2e_test` builds `//projects/segel` too, and needs a desktop's Guix profiles
(sway, foot). It is tagged manual, so only its own name runs it.

`bin/spejare` runs the gate at SPEJARE_GATE_BIN, else the one Bazel built, else
build/spejare-gate, else `spejare-gate` on PATH. `voice --asr moonshine` runs SPEJARE_MOONSHINE_BIN, else
/home/engstrand/guix/projects/moonshine-mini/bin/moonshine-mini, else
`moonshine-mini` on PATH.

Without Bazel, from /home/engstrand/guix/projects/spejare:

    zig build                                      # build/spejare-gate (Zig 0.17.1)
    snabb test/run.clj                             # the property tests
    snabb test/run.clj spejare.agent-test          # one namespace

The property tests run the same broker, loops and MCP server against
simulated desktops. They never touch the live desktop. A failed property
prints a seed; `SPEJARE_PROP_SEED=N snabb test/run.clj NS` replays it.
