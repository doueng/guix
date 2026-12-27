# varv super-agent: design

Status: stages 0 through 5 implemented, including the Router sandbox, with offline integration coverage and a live Herdr pane replacement (before the move to Emacs on 2026-11-03, which was checked live with a Worker ask, pick, send and finish); suspend acceptance remains to be exercised. Stage 6 voice input and shortcut are implemented; recorded-clip acoustic acceptance remains pending. Written 2026-11-02.

`docs/super-state-machine-interactive.html` shows the state machines interactively, derived from the code; `docs/super-state-machine.html` is the older static version.

This document describes how varv could grow from separate conversations into one agent that you talk to from Herdr and the iPhone, by typing or by voice, and that works on several tasks at once. It adapts the Super-agent architecture from DeepSeek Harness (a Router, isolated Workers, event triggers, asynchronous tools) and the attention model of [Plannotator Inbox](https://github.com/backnotprop/plannotator#plannotator-inbox) (threads grouped by what they need from you, replies that wake the session that asked).

The shortest description is a small durable workflow controller with agents attached. The controller owns truth: work identity, events, lifecycle, delivery and who may run which command. The Router owns interpretation. Workers own execution. The surfaces own attention. Prompts never enforce correctness; code does.

## 1. Problem

Today every varv conversation is its own island. You start one per task, usually in a Herdr pane, and you are the scheduler.

- You remember which pane holds which task. `herdr-agent-pick` (Ctrl+b a, Alt+Space a) and the attention-sorted agent panel help, but they list sessions, not work.
- A question an agent asks sits in its pane until you happen to look. From the phone you can only see sessions that have an Emacs front end.
- Long commands block a turn (`job-wait`), and what you type meanwhile queues until the turn ends.

Human attention, not model ability, limits how many tasks run at once. In practice you can follow 3 to 5 live sessions.

## 2. Goals and non-goals

Goals
- One agent to talk to. You never pick a session to give an instruction.
- Work is tracked as threads (a task, a topic), with one short list of what needs you.
- An agent's question reaches you on whichever surface you are on, and your answer wakes the session that asked without that session waiting idle.
- Several tasks run in parallel without mixing their contexts.
- Everything keeps working across REPL restarts, rollovers and a laptop sleep. Work resumes when the laptop wakes.

Non-goals for the first version
- An always-on cloud host. The laptop is the only machine. Section 11 covers moving the Router later.
- Team use or other people's messages. Every input is yours.
- GitHub and CI integrations, work the agent starts on its own, and Emacs views. Section 11 holds them.
- Replacing Herdr or the phone page. The design adds views to them.
- Compaction. varv keeps its rollover model.
- Several Workers on one thread. A thread has one active Worker at a time (section 4).

## 3. What already exists

| Need | Existing piece |
|---|---|
| Long-lived conversation | varv never compacts. It rolls over at 350k tokens with a pointer to the old `messages.jsonl`. |
| Isolated execution sessions | varv conversations in Herdr panes, driven by `herdr agent start/prompt/wait/read/list`, with working, idle, blocked and done states. |
| Cheap routing | `jev-classify-task` picks a route, and the route table picks a `wf` workflow. |
| Structured task state | `wf` runs. Gates run in the runner, a fresh reviewer records verdicts, and `wf status` reads active, done or blocked. |
| Delivery into a session | `varv.inbox`, a `mailbox/` directory per conversation with at-least-once delivery (ack, retry, busy). |
| Phone surface | `varv web`, Scittle and Replicant, on `127.0.0.1:8766`, published with `tailscale serve` and limited to the node owner. |
| Background work | `job`, `job-status` and `jobs`, file-backed and surviving REPL restarts. |
| Recoverable state | Conversations, runs, jobs and workflow journals are files. `checkpoint.clj` (in progress) replays definitions after a REPL kill. |
| Spill with a pointer | Large tool output goes to `outputs/` with a `read-lines` pointer. |
| Voice | eko, local push-to-talk dictation on the M1's CPU. Holding Cmd+M types the transcript at the cursor, and `eko dictation stop --print` prints it instead. |

The design mostly connects these. The new parts are the thread store, the asks protocol, a small controller, the Router's restricted environment, a voice channel, and three views.

## 4. Concepts

Two identities are kept apart.

| Concept | Example | Purpose |
|---|---|---|
| Origin | `:rex`, `:emacs`, `:tern`, `:phone`, `:voice`, `:popup` (Cmd+I's Tern popup, T298; Cmd+Shift+I adds a screenshot, T353), `:obs` (~/guix's obs triage filing an anomaly on its own, T464; always to the Router) (`:herdr` until T236) | Where an event arrived. Never used for routing. |
| Thread id | `T12` | The varv work stream an event belongs to. Used for routing. |

**Thread.** A unit of work you care about, such as "fix the keybinding check" or "Alt+W closes windows everywhere". It has a short handle `T<n>` that every surface shows and that you can type or say anywhere. A thread lives as long as the work matters, which is longer than any one Worker.

**Event.** An accepted fact with a global sequence number: your message, a job exit, an ask, a reply, a Worker or `wf` state change. Events enter only through the controller (section 6).

**Worker.** A durable execution record: conversation id, `wf` run, jj workspace path, process identity, model and its jobs. A thread has at most one active Worker. When work arrives after a Worker has finished, the thread gets a new Worker generation that inherits the thread's history. An Emacs buffer is a view of a Worker, not its identity, so a resumed Worker gets a new buffer on the same conversation.

**Router.** One long-lived varv conversation that reads your messages and the events no thread owns. It replies to you, starts Workers and relays the rare decision that crosses threads. It has no shell, and what it can do is limited by the commands its token may run, not by its prompt.

**Ask.** Something a Worker needs from you: a `question` with options, an `action` only you can do, or a `review` of an immutable result. Each option has a stable id. `:stopped true` means the Worker cannot continue, `:holds-up "T14"` means another thread waits.

**Reply.** Your disposition of one or more asks on a thread: picks and notes, or an explicit dismissal. Replies are batched into one message per Worker and carry a stable reply id, so a repeated Send is one logical reply.

**Message record.** The Router may name the message of yours it acts for, with `:for "o66"` on `steer!`, `cancel!` or `start-worker!`. Each names a thread, never a Worker: a start on a thread whose Worker's session ended replaces that Worker, a start on an archived thread reopens it (`:thread-reopened`), and a steer of a Worker whose session ended resumes it first. A message to a thread without a Worker (`steer!`, a `reply!` that is only a note, or a `say!` that names the thread) starts one: it keeps the last Worker's workflow, repository and check, and its brief is the message plus that Worker's last message. It is a Claude Worker unless the message is tagged `#neon`, which opens a new Neon ticket. While Neon is still designing the thread, `steer!` and `reply!` are refused with the ticket's id and `say!` goes to the Router. The Router's verbs and a Worker's `super-*` helpers come from one table, `varv.super.verbs`. The controller checks that it recorded that message for the Router and writes it and its origin into the command's event, so the log says who asked. It grants nothing: the Router may act on any Worker without it.

## 5. Data model

### Store: SQLite

Authoritative orchestration state lives in `~/.local/share/varv/super/super.db`, SQLite in WAL mode with `synchronous=FULL`, `foreign_keys=ON` and a 5 s busy timeout. The controller is the only writer and the only reader: it holds the state in memory, and the Inbox buffer and the phone page ask it.

```
super.db
  events          append-only history, global seq
  commands        idempotency keys with the result each returned
  schema_version  PRAGMA user_version, migrated before the controller starts
```

An accepted command is one transaction: look up the command id and, if seen, return the original result; check the caller's identity and the expected state version; insert the events; commit. Outbox rows, deliveries owed, are state like the rest and come from folding those events. A failed check rolls everything back. The duplicate check comes before the version check, so a retried Send returns its original success rather than a conflict.

State transitions stay pure Clojure functions over events, and the state is nothing but their fold over the log. A `snapshot` event holds the whole state at one point, and the controller boots by folding from the newest one. Each event row carries the format version it was written in, and an older one is brought to today's format before it is folded, so a log outlives changes to its events. A property test checks that the log folded twice, folded from a snapshot and its tail, and folded by a store opened anew all give the state the controller held. Until version 2 the state was also kept in one table per record kind and booted from there; opening such a database backs it up to `super.db.v1.bak` and appends those tables' state as a snapshot. Nothing above the store knows SQL.

Delivery is at least once. The dispatcher writes each pending row into its conversation's varv mailbox and marks it sent. The session takes its own mail at the start of each input and before each model call, and deletes the file once its transcript holds it, which marks the row done; Emacs only wakes an idle session. A reply stays sent until the Worker calls `answered!`. A row for a Worker that has finished is dropped. A model turn, a shell command or a GitHub push cannot join the transaction, so each external side effect carries its own idempotency key and a reconciliation rule.

Binding: `babashka.sqlite`, which calls `libsqlite3` through `babashka.ffi`. bb 1.13.226 here has the FFI namespace, and Guix's `sqlite` package supplies the library; the library is experimental, so its git revision is pinned. Fallbacks are the `org.babashka/go-sqlite3` pod, whose aarch64 Linux build is unverified, and the `sqlite3` CLI with one SQL script per transaction. Backups use `.backup` or the backup API, never a copy of the file while WAL is active. Conversations, `wf` journals and job records keep their file formats.

### Records

```clojure
;; thread
{:id "T12" :title "Alt+W closes windows everywhere"
 :worker "W7"                        ; active generation, or nil
 :history ["W3"]                     ; earlier generations
 :resolved-at nil}

;; worker
{:id "W7" :thread "T12" :generation 2
 :conversation "20261102-114641-934" :wf-run "20261102-114816-571-change"
 :workspace "~/.local/share/varv/super/workspaces/T12-2"
 :buffer "T12 keybindings"           ; its Emacs buffer, may be nil
 :pid 4312 :model "claude/opus"
 :state :waiting}

;; ask
{:id "a1" :thread "T12" :worker "W7" :seq 5120 :kind :question
 :text "Keep Ctrl+Alt+W as an alias?"
 :options [{:id "no" :label "No"} {:id "week" :label "Yes, for a week"}]
 :recommended "no" :stopped true :state :open
 :details "Why, the evidence and the risk"   ; optional, folded in the Inbox
 :evidence "/abs/path/evidence.md"}       ; optional

;; reply (a command, then an event)
{:command-id "c-9f2" :thread "T12" :asks-version 5120
 :picks {"a1" "no"} :answers {} :note "" :dismiss #{}}
```

An ask's `:text` is one line of at most 160 characters, and `ask!` refuses a longer one, so the person can decide from the question and the options at a glance. What they need beyond that goes in `:details` or the `:evidence` file. `:answers` maps an ask to the person's own words, and it closes that ask the way a pick does.

Picks, typed answers and the note are the thread's `:draft` in the controller (`draft!`, `discard-draft!`), so the Inbox, voice and the phone show the same one, and the reply that sends it removes it. What you have read is shared too: each thread's `:read-seq` in the controller (`read!`), which Emacs and the phone both move. A Send carries `:asks-version`, the `seq` of the asks it saw. If another device answered since, the controller rejects the Send with the current state and the client shows the conflict rather than creating a second reply.

### Ask lifecycle

```
open ──pick (draft)──> picked ──send──> sent ──worker turn──> answered
 │                                                                                        
 ├──dismiss (mark read / skip)──> dismissed   (delivered to the Worker as "do not wait", never as an answer)
 └──newer ask supersedes──────> superseded  (shown as replaced)
```

Every terminal state is recorded and delivered. Dismissed never means approved. A Worker that cannot continue after a dismissal asks again or fails its `wf` phase.

### Worker lifecycle

```
queued (:workers) ─> starting ─> working <─> waiting (open stopped ask)
                                    │
                                    ├─> cancelling ─> cancelled
                                    ├─> done (super-done!, after landing its revision)
                                    └─> failed (super-failed!, a failed launch, or replaced)
```

A Worker whose session ended keeps its state, holds no slot and shows why under Needs attention until you resume it (`u` in the Inbox) on the same conversation and `wf` run, or end it.

#### Usage limits pause, they do not fail

A Claude Code usage limit (`You've hit your 5-hour limit · resets 3:20pm (Europe/London)`, the weekly and Opus limits, `usage limit reached`) ends the session's turn instead of failing it: `varv.limits/classify` reads the window and the reset, with the zone the text names, a date or weekday for a weekly limit, else the used-up window of Claude Code's `rate_limit_event`. The transcript says `[varv] Paused at the 5-hour limit until 15:20`, and agent.json carries the limit. A 429, 529 or overloaded API is not a limit: the session retries the turn after 15 s, 1 min and 4 min. Every pass the controller reads agent.json and commits `:limit-hit!`, so the Router or the working Worker is paused (`:session-paused`, with its `:resume-at` in the log, which a restart keeps). While paused, nothing but a cancel goes to its mailbox: the person's messages to the Router, replies, steering and job exits stay pending, in order. The Inbox line reads `paused until 15:20, 5-hour limit`, and the Inbox header and the phone say so for the Router. A minute after the reset, or 15 minutes after the limit when no reset parsed, a timer ends the pause (`:pause-ended!` `:timer`) and the session gets the held mail with a `[Resumed]` message that asks it to continue its interrupted turn. The Router goes first, each Worker waits 45 s more than the one paused before it, with up to 30 s jitter, and the timers end at most one pause per 45 s. `u` in the Inbox (`varv inbox resume T`) or `varv inbox resume router` resumes at once; `varv inbox unpause T|router` lifts the pause without the `[Resumed]` message. A limit hit again after resuming pauses again. `super.qnt`'s `pause` model checks the hold, the order, cancels and the resume.

### Follow-up lifecycle (T495)

```
filed (super-followup!, or :followups on super-done!/super-failed!) ─> proposed
proposed ─accept (a)─> accepted   (one start-worker! :accepts; names the thread and Worker that took it)
proposed ─defer (d)──> deferred ─(its date comes, or the thread it waits for has a Worker finish)─> due, back in Needs you
proposed ─dismiss (x, with a reason)─> dismissed
```

A follow-up is work a Worker leaves that another Worker could take: `{:title :why :brief :severity :evidence}`, stored per thread as `followup-filed` and `followup-triaged` events. A Worker's finish must name its follow-ups in `:followups`, `[]` when there are none, and the controller refuses it before landing otherwise, so nothing hides in a last message's prose. Only the person, or the Router acting for one of their messages (`:for`), triages one; finishing, archiving and compaction never touch them. Needs you is every open ask and every follow-up that is proposed or due; the badge counts them, and a thread with one shows under Follow-ups, ahead of Archived. Accepting starts one Worker, by default on a new thread whose `:parent` is the follow-ups' thread, its brief built from the items. `verify/quint/followups.qnt` checks that none is lost, and `test/varv/followups_mbt_test.clj` replays its traces on the model.

### Three dimensions, one derived section

Execution state, attention state and read state are independent facts. The section is derived from them and never stored.

| Dimension | Values |
|---|---|
| Execution (from the Worker) | queued, working, waiting, done, failed, none |
| Attention (from open asks) | stopped, holds-up, waiting, review, none |
| Read | unseen events after the thread's `:read-seq`, the thread's draft |

| Section | Rule, first match wins |
|---|---|
| Stopped on you | attention stopped |
| Holding up work | attention holds-up |
| Waiting on you | attention waiting or review |
| Needs attention | execution failed with no open ask. A technical blockage, not a decision. |
| Sent | a reply is sent but not yet answered |
| New | unseen events that are news: the thread's creation, an ask, a Worker's finish |
| Working | execution working or queued |
| Quiet | nothing above and not resolved |
| Archived | resolved, unless a row above matches. An ask opened after archiving needs you (archiving dismissed the asks open then); other new events show it as "came back" without unresolving. |

The badge counts the first three. Notes and milestones update the thread's summary line without making it New (T495: progress is not news); only the thread's creation, an ask and a Worker's finish do, and a milestone the controller itself marks `:news`, such as a landing that left your working copy where it was. When a Worker finishes, the controller replaces the summary with how it ended (`W3 done, landed abcd1234. Last note: …`, or `failed:` or `cancelled:` with the reason), and a new Worker starts with no summary, so a row never shows an old note as current. Each row also shows the thread's execution (queued, working, waiting, done, failed, cancelled), which the controller derives from its latest Worker. The list order holds while you look, and new rows wait behind an "N new" line.

Once the latest Worker's turn is over (it finished, or waits on a stopped ask), the thread also carries the last message that Worker wrote, which is usually its report. The controller reads it from the Worker's transcript (`messages.jsonl`, newest rollover first) each time it builds a view, caching it by file size and time, so no event stores a copy and no model is called. Paths and URLs in it are set off by spaces so they select whole. The Emacs Inbox shows it whole under `** Last message from W3`, after any asks (folded by default in the one-buffer outline, open in the split view; archived threads get the preview). The phone shows a one-line preview on rows that are not on you or stuck, and the whole message, as Markdown, under the ask cards in the thread view.

## 6. Architecture

```
 producers                 varv super (controller)                        consumers
 ---------                 ----------------------                        ---------
 phone page   --\          command socket (loopback)                    Router conversation
 Emacs buffers --+-------> validate, dedupe by command id, authorize     Worker conversations
 voice (varv say) /            |                                           (varv mailboxes)
 job exits, wf journal      commit: event + fold + outbox   ---------->  dispatcher drains the
                              |                                           outbox, retries until acked
 health pass (reconcile!)  super.db (SQLite, WAL)                        views read it read-only
```

**Controller.** `varv super`, a Guix Home Shepherd service that also serves the website. It listens on a loopback socket for commands, each with a stable `command-id`. A loopback socket does not identify its caller, so every command carries a token the controller issued: one for you (the surfaces), one for the Router, and one per Worker, handed to the Worker's environment at start and revoked when it ends. What a caller may run is bound to its token, not to the sender's claim. A command is deduplicated, authenticated, authorized, then committed. It holds no model and no conversation. Restarting it is safe at any point, because every effect it owes is in the outbox.

**Dispatcher.** Part of the controller. It drains `outbox` into the existing varv mailboxes as section 5 describes. The mailbox stays the transport.

**Commands.** The whole API is a dozen commands, callable from a REPL helper, the CLI (`varv super <command>`) or the socket.

```clojure
(thread! "Improve varv web layout")                       ; => "T12"
(start-worker! {:thread "T12" :workflow :change :brief ... :project "guix" :for "o12"}) ; the Router: (super-start! "T12" brief :for "o12"),
                                                          ; the rest from the thread's last Worker;
                                                          ; {:backend :neon :ticket "UT-12"} when Gemini Neon designs it
(ask! {:kind :question :text ... :options [...] :details ... :evidence ... :stopped true})
(note! "progress text")                                    ; summary only
(milestone! "pushed 3 commits")                           ; summary only, like note!
(reply! "T12" {:asks-version 5120 :picks {...} :answers {...} :note ... :dismiss #{}})
(steer! "T12" "also handle the phone layout")             ; resumes a Worker whose session ended first;
                                                          ; {:started true :worker "W9"} when it had to start one
(cancel! "T12" "reason")
(resume! "T12")                                         ; a Worker whose session ended
(approve! "T12" {:revision "c068de11" :evidence-sha ...})
```

**Fast path.** Every input is yours in this version, so the fast path is deduplication by command id and routing by handle. `policy.edn` holds how long a delivery may wait in a live Worker's mailbox.

**Routing.** Deterministic first. A handle in the text (`T12`, spoken "tee twelve") goes to that thread's Worker, or to a new one when the thread is closed, without a model. Everything else reaches the Router, which reads every message itself and gives noise no reply. A message routed by handle also rides along in the Router's next batch as context, and the Router does not act on it.

**Router environment.** A pinned varv conversation whose manifest exposes only the commands above plus read functions (`threads`, `thread`, `events`). Reads inline the ids of related objects so the Router can follow them hop by hop. Its mailbox is drained in batches ordered by `seq`. The Router has delegation authority, not execution authority: `start-worker!` names the task and, with `:for`, the message it serves, whose recorded origin the Worker keeps. So a Router with no shell can start a shell-capable Worker for your request.

**Workers.** Ordinary varv conversations running a `wf` workflow, with these additions.

- `start-worker!` creates a jj workspace per Worker (`jj workspace add`), so two Workers on the same repository never share a working copy, a `@` revision or generated files. The main checkout stays yours. The Worker's `wf` evidence directory is its own already.
- A system switch is always an `action` ask to you, never something a Worker runs.
- Every started Worker runs at once. An optional `:workers N` in `policy.edn` limits how many do; a Worker past it is `queued`, not working. Heavy commands still take turns for the heavy-job slot.
- A Worker's buffer opens in the background of the `varv-super` daemon, so Workers do not clutter what you are looking at.

**Three kinds of input to a busy Worker.** They have different semantics and are different commands.

| Command | When it arrives | Mechanism |
|---|---|---|
| `reply!` | After the current turn | Mailbox, as today. |
| `steer!` | At the next safe step | Appended to the next tool result, or prepended to the next model request if no tool runs first. Best effort within a turn, guaranteed by the next turn. |
| `cancel!` | Now | The controller kills the Worker's running job or REPL evaluation through varv's interrupt, then delivers the reason. Never depends on the model cooperating. |

**Jobs.** `job` reports exit through the controller, so a Worker can start long work, end its turn and be woken with the result. Job records survive a controller restart, and recovery rediscovers a running job by pid and start time rather than launching it again.

**Health and recovery.** Every controller pass compares each Worker record with reality: its session process, whether its REPL answers, its `wf` run, its jobs by pid and start time, and how long a delivery has waited in its mailbox. Silence alone is not an anomaly; a Worker waiting on you is expected to be quiet. Each Worker is classified as starting, running, waiting, session-ended or needs-human, and every needs-human classification carries the reason its Inbox row shows. Health is stored only when it changes. Nothing restarts automatically: a Worker whose session ended frees its slot and waits until you resume it (`u` in the Inbox or `varv inbox resume T12`) on the same conversation and `wf` run, and the resume text names the jobs a reboot killed. While the laptop sleeps nothing runs: no Router, no page, no Workers. Section 11 is the only way past that.

**Full duplex, in short.** Your input never waits on a long tool call, because long work is a job and messages have the three delivery kinds above.

## 7. Surfaces

Both surfaces show the same threads, sections and handles. The desk is Tern by default, with Emacs one switch away (below); the phone is for triage and answers away from it.

### Tern or Emacs: one switch (T258)

`varv frontend` prints which editor is the desk, `tern` or `emacs`. The choice is the first that is set of `VARV_FRONTEND`, `~/.local/state/varv/frontend` (`varv frontend tern|emacs` writes it and `varv frontend default` removes it), and `~/.config/varv/frontend`, which Guix Home writes from `feature-familiar-varv-web`'s `#:frontend`. Home sets `tern` unless `#:frontend 'emacs` is passed; with no file at all it is `emacs`. `varv inbox`, a notification's click (which puts the cursor on the ask) and Alt+Space i follow it.

With `tern`, Tern's varv module (`tern.mod.varv` in /home/engstrand/projects/tern) is the desk. It shows the Inbox (split and outline, the same keys as below), the Router's and Workers' transcripts read from their `messages.jsonl` as they grow, Docs, and images inline. It calls the controller's socket through `varv.super.pane`, as the Inbox verbs do, and what you write goes out with origin `:tern`. The sessions then run in `varv super host` (`varv.super.host`, the `varv-host` Home service) instead of the Emacs daemon. It starts `varv acp --id CONVERSATION` per session in its own process group and wakes an idle one with `[mail]`, as the daemon does. While no host answers, the controller keeps using the daemon. Sessions the daemon ran before the host started stay there until they end: the controller ends, releases and sweeps them in the daemon when the host does not know them, and a session the host opens, such as the Router restarting on new code, is first ended in the daemon so it never runs twice. To roll back, run `varv frontend emacs`, `herd stop varv-host` (which ends its sessions) and `herd start varv-emacs`; the controller then opens the Router in the daemon. Both services are defined whichever is chosen, so no rebuild is needed; `#:frontend 'emacs` in `feature-familiar-varv-web` makes the rollback survive the next `make switch`. Checks: `snabb test:tern-e2e [--display]`, `snabb test:bombadil --frontend tern`, `varv.host-test` in `snabb test`, and `snabb test:host-live`, which runs the host with a real Router and Worker on the model and no Emacs.

### Emacs: the main desk

The super-agent lives in one Emacs daemon, `varv-super`, which the `varv-emacs` Home service runs. You only see it through terminal frames (`emacsclient -s varv-super -t`), usually in a brygga pane (a Herdr pane until T236). The controller talks to the daemon with `emacsclient --eval`. If the daemon is down, starting a Worker fails with an error that says so. There is no fallback to Herdr panes.

- **Inbox buffer, `*varv inbox*`.** `varv inbox` (Alt+Space t in brygga) opens a terminal frame on it. It shows a live org outline of the threads in section order, newest thread first within a section, with the badge and the keys in the header line. When the buffer is created it opens a local port and registers it with the controller. The controller connects to that port whenever an event changes a thread, so the list reloads without polling. The order holds while you look, and new activity waits behind an "N new" line. Each thread's heading starts with its section and id. Under it is a heading per open ask, starting with the ask's id, with the one-line question and numbered options in its body. A folded Details heading holds the ask's `:details` and a link to its `:evidence` file. An Answer heading's body is the only text you can edit, and you type an answer in your own words there. A thread with no open ask shows its latest state, folded. A reload keeps your heading, your folds and any answer you typed but have not saved.
- **Router buffer, `Router`.** The Router conversation (`varv acp --id router` in agent-shell, sandboxed by `VARV_ROLE=router`). `varv super start-router` opens it and the Inbox. What you send from its composer or type at its prompt goes through `varv super say!` with origin `:emacs`, so it gets an `oN` id the Router can start Workers for, and a leading handle ("T12 ...") steers that thread instead.

**Split view, the default (design 4 of T85).** `varv inbox` lays out two windows. On the left is `*varv threads*`, one line per thread in section order, so threads waiting on you come first, and newest first within a section. Each line has a `•` for a change you have not opened, a status (● waiting on you, ◐ working, ✖ stuck, ✓ done, from the controller's section and execution), the id, the title, the open-ask count and the age. Archived threads fold into one row. On the right is `*varv inbox*`, holding only the selected thread: its open asks with the keys below, then its last eight progress events (milestones, notes, asks, replies, starts, finishes and steers), then a link to its Worker's buffer. `varv inbox split T` feeds both from one controller read. Moving in the list redraws the right side at once from what was loaded, and 0.3 s later one `split T select` fetches that thread's progress and records the selection for voice. A pushed reload keeps the list's selection and screen line, and the right side keeps your place, folds and unsaved answers as before. In a frame narrower than 110 columns the list sits above the thread. `gv` switches to the one-buffer outline of every thread and back.

| List key | Action |
|---|---|
| j, k, n, p | Next or previous thread. The right side follows. |
| ]t, [t | Next or previous thread waiting on you, wrapping. They work on the right side and in the one-buffer view too. |
| o, TAB | Go to the selected thread. `o` on the right side goes back. C-h and C-l move between the windows too. |
| RET | Show the thread's Worker transcript over the list and mark it seen (`i` there writes to the Worker, `q` goes back), or on the archived row, show or hide the archived threads. |
| A, m, a, x, u, J, gJ, R, S, gr | As in the thread, on the selected thread. |
| gv | Switch to the one-buffer view. |

The Inbox is an org buffer in evil normal state, so motions, search, `C-j`/`C-k` focus and the org and evil-org keys work as in any Doom org buffer, and SPC m lists the actions. The keys act on the ask under the cursor, else on the thread's newest open ask. Its keys:

| Key | Action |
|---|---|
| j, k, gg, G, / | Evil motions and search. |
| TAB, S-TAB, zo, zc, za, gj, gk, gh, gl | Org and evil-org folding and moves by heading. TAB on an ask shows its Details. |
| 1 to 9 | Pick an option. The pick is saved at once. |
| . | Pick the recommended option. |
| i | Go to the ask's Answer and type in insert state, where every printable key types itself. Leaving insert state saves what you typed to the draft, which the phone shows too. |
| r | Answer the ask, or on a thread with no open ask, write its note in the minibuffer. |
| s, C-n | Send the thread's picks, typed answers and note as one reply. C-n (Cmd+N through kanata) sends from anywhere in the Inbox, in insert and normal state, and from the split view's thread list; in the note prompt it saves the note and sends. While a completion popup is open it selects the next candidate. A typed answer closes its ask like a pick. |
| S | Send every thread's draft, after one question listing them. |
| C-c C-k | Discard the thread's draft. |
| A | Approve the review under the cursor, else the one the thread is waiting on. |
| RET | Pick the option on this line, open the link under the cursor, or open the buffer of the thread's latest Worker, running or finished, and mark the thread read. |
| m, M, U | Mark the thread read without opening it, mark every thread read, or mark the thread unread. The phone shows the same. |
| D | Dismiss the thread's asks, which tells the Worker not to wait. |
| a | Archive. Open asks become dismissed, which the Worker is told, and a queued Worker is cancelled before it launches. |
| R | Open the Router. |
| ]t, [t | Next or previous thread waiting on you. |
| o | In the split view, go to the thread list. |
| gv | Switch between the split view and the one buffer of every thread. |
| SPC m r, SPC m i | Open the Router or the Inbox. These two work in the Router's and Workers' buffers too. |
| gr | Reload in the current order, new threads included. Opening the Inbox does the same. |
| g? | Describe the mode and its keys. |
| q | Quit the window. |

Each view takes the whole frame: opening the Router, a Worker or the Inbox first closes every other window, side windows included. The split Inbox's two windows count as one view. In the Router's and Workers' composers, C-n sends (Cmd+N through kanata) and C-c C-k stops the turn. Normal-state `C-d` and `C-u` page the transcript. The transcript uses Doom's evil-org keys: `gj`/`gk` by element, `]h`/`[h` between prompts, `gh` up.

Each Worker gets one buffer, named after its thread (`T12 keybindings`). The buffer runs `varv acp --id super-W<n>` in the Worker's jj workspace with its token and `WF_RUN`. It opens in the background and never takes focus. A resumed Worker replaces its old buffer.

- **Toasts.** Only Stopped and Waiting asks raise a system toast (Herdr's until T236, now brygga's). Progress never does.

### iPhone: triage and answers away from the desk

The `varv web` page gains an Inbox view next to the session tabs. It stays loopback-only behind `tailscale serve` and the owner check, and it keeps the page's Financial Times idiom: paper background, a serif masthead, small uppercase sans labels, hairline rules, claret for what needs you and teal for actions, square corners. There are no notifications; you open the page when you want to know.

- **Inbox list.** Sections and badge as in section 5. A row shows handle, title, the open ask's first line and age. Nothing updates while the laptop sleeps; the page says when its data is older than a few minutes.
- **Thread view.** Events as a chat. Asks show as cards with large option buttons and the recommended option marked. A tap saves the pick at once, and Send at the bottom sends every pick and note on the thread. Archive and Dismiss (close the asks and tell the Worker not to wait) sit in the bottom bar beside Send. Opening a thread marks it read for every view.
- **Talk to the Router.** A composer at the bottom of the Inbox list sends to the Router. Typing a handle first ("T12 ...") goes to that thread.
- **Review on the phone.** A review card shows the summary, the gates that passed and the diff stat. Approving is allowed and names the exact revision. Line comments are left for the desk.
- **Hardening.** Text from Workers and jobs is rendered as text, never as HTML or Markdown links. Mutations carry the command id and the owner's Tailscale identity, requests are size-limited, and the page refuses cross-origin POSTs as `varv web` does today.

### Voice: talking to the agent

Dictation is a way of talking to the agent, not only a way of typing into a window. It works the same from every surface and arrives as an ordinary event with `:channel :voice` and the transcript, so the Router and Workers know the text was spoken and may contain recognition errors.

- **At the desk, hold to talk to the agent.** Holding Cmd+Shift+M runs `eko dictation start`. Releasing it runs `eko dictation stop --print` and hands the transcript to `varv say`, which appends a voice event. Nothing is pasted, so it works whatever window has focus. segel binds it (SUPER+SHIFT+M, Agent dictation (hold)), checked with roder's application layers; releasing Shift first suppresses plain Cmd+M dictation until the chord ends.
- **Where it goes.** A spoken handle ("T twelve, use plan B") goes to that thread. Anything else goes to the Router, whatever the Inbox cursor is on. Only `varv say --selected` acts on the thread the Inbox selected in the last minute; no binding uses it. The controller accepts spoken forms of handles such as "tee twelve".
- **Answering asks by voice.** "Option two", "the recommended one" or "yes, for a week" after a handle ("tee twelve, option two") become picks on that thread's ask, shown in the Inbox. A dictated reply is a draft until you say "send" or press s. Voice never approves an `action` ask on its own, such as `make switch`.
- **Plain Cmd+M stays as it is.** It pastes at the cursor, so you can still dictate a note in the Inbox's `r` prompt, the Router buffer or a Worker's buffer.
- **Spoken replies.** None. The Router answers in text.
- **On the iPhone.** The composer accepts iOS dictation from the keyboard's microphone key with no extra work.

## 8. User journeys

### J1. Morning triage on the iPhone

1. **iPhone.** At breakfast you open the varv page. The badge says 2, and T14 sits under Stopped on you: "which Herdr key for the thread picker?".
2. **iPhone.** You open the thread. The card offers "Alt+Space t (recommended)" and "Alt+Space a". You tap the first and press Send.
3. **System.** The controller commits the reply and an outbox record together, and the dispatcher writes one message to the Worker's mailbox. The thread shows Sent until the Worker acks, then the Worker, idle since it asked, starts a new turn with your answer. If the laptop had been asleep, the Send waits on the phone as a queued command until the page reaches it.
4. **iPhone.** Back in the Inbox list, T9 shows under Waiting with a review. You read the summary (gates passed, 4 files), tap Approve, and T9 moves to Archived.
5. **iPhone.** You type "T11 also handle the phone layout" in the Router composer. The handle routes it without a model, as a `steer!` to T11's Worker. The Router sees it in its batch summary and does nothing.

### J2. Start a task at the desk

1. **Emacs.** You type in the Router buffer "Make the varv web page show cost per session".
2. **System.** The Router calls Jev, gets `feature`, creates T15 and calls `start-worker!` with the `change` workflow. An Emacs buffer `T15 web cost` opens on the guix workspace and varv starts there with `wf start change ...`.
3. **Herdr.** The Router replies in one line: "Started T15 (change workflow). I'll ask if it needs you."
4. **Herdr.** T15 appears in the Inbox under Working. You keep typing other requests. Nothing waits on T15.

### J3. A Worker needs a decision while you are busy

1. **System.** T15's Worker finds two ways to get the cost and calls `ask!` with `:stopped true` and a recommendation, then ends its turn.
2. **Herdr.** T15 moves to the top of the Inbox under Stopped on you. Herdr shows a toast.
3. **Herdr.** At the desk you press Alt+Space t, which opens the Inbox with T15 at the top. T15's ask shows its question with options 1 and 2. You press 1 on it, then s.
4. **iPhone.** You could equally answer from the phone. If both you and the phone answered, the second Send carries a stale `:asks-version` and shows "already answered: option 1" instead of sending.

### J4. Changing your mind in another channel

1. **Herdr.** On Monday you told the Router in its buffer "T16 migrate to plan A".
2. **iPhone.** On Tuesday, on the phone, you write "T16 actually plan B, A breaks the Asahi build".
3. **System.** The message goes to T16's Worker as a new turn. The Worker reads its `wf` evidence, sees it is in `implement`, and either adjusts or calls `ask!` if plan B changes the shape. If so, its `wf` run goes back to `shape`, which `wf` already supports.

### J5. The laptop sleeps

1. **System.** You close the lid during a run. Every process stops, and nothing happens until you open it: no page, no Workers.
2. **System.** On wake the controller opens the database, SQLite recovers the WAL, and the dispatcher resumes pending outbox rows. The `varv-super` daemon starts again.
3. **System.** The health pass finds each Worker whose session died and marks it session-ended, so it holds no slot and its row says so. A running job is rediscovered by pid, not launched again; one the reboot killed is marked rebooted.
4. **Herdr.** You press u on the thread in the Inbox. Its buffer reopens on the same conversation and `wf` run, and the first message names the jobs that died.

### J6. Sign-off at the desk

1. **Herdr.** T15 reaches `done`. Its `review` ask shows under Waiting.
2. **Herdr.** In the Inbox you press RET on T15 and read the revision in its Worker's buffer. You add two line comments with r and press s.
3. **Herdr.** The Worker gets both comments in one turn, fixes them and asks for review again, with a new revision. The earlier approval is stale by construction. You approve the new revision, the Worker commits with jj, and the thread is archived.

### J7. Talking to the agent at the desk

1. **Voice.** You are reading a PR in Chrome. Without switching windows you hold Cmd+Shift+M and say "start a task, make Alt Space a open the inbox pane, and check kanata for Cmd Shift M".
2. **System.** On release eko prints the transcript and `varv say` sends a command to the controller, which stores a voice event. Nothing was pasted into Chrome.
3. **Herdr.** No handle was spoken, so the Router gets it, starts T18 with the `change` workflow, and its one-line reply shows in the Router buffer.
4. **Voice.** Later T18 stops with a question. You select it in the Inbox, hold Cmd+Shift+M and say "the recommended one, send". The pick and the Send show in the Inbox, and the Worker wakes.

### J8. Talking to the agent away from the desk

1. **iPhone.** Walking home you remember T16. You open the varv page on the iPhone, tap the composer and use the keyboard's microphone: "T16, also keep the old plan as a fallback branch."
2. **System.** The handle sends it straight to T16's Worker. The event is marked as dictated, so the Worker treats an odd word as a likely recognition error rather than an instruction.

## 9. Workflows

- The Router classifies the task, picks the workflow from the route table and starts the Worker with `wf start`. The Router itself is not a workflow run, the same as the manual route.
- One Worker is one `wf` run, which matches today's limit of one run per conversation.
- `wf` states drive the inbox. `blocked` is Stopped on you, a phase failure stays inside the Worker, `done` makes a review ask. A model's prose never decides that a task is done.
- Gates and the independent reviewer are what will make work the agent starts on its own safe to run unasked, when section 11 adds it.
- `large-project` could later hand each stage of its plan to its own Worker, with the stage's check as that Worker's `--check`. Not in the first version.

## 10. Security

Every input in this version is yours, so the risks are mistakes and what a Worker can do with a shell, not hostile authors. Permissions are enforced in code by what the controller accepts from each token, and starting work is separate from publishing its effects.

| Task origin | What its Worker may do |
|---|---|
| Your instruction (Herdr, phone, voice) | Today's varv workflow permissions in the Worker's own jj workspace. Committing to the main checkout and pushing go through a `review` ask. |
| System change (`make switch`, services) | Never run by a Worker. Always an `action` ask naming the exact command. |

- A jj workspace isolates working copies, not processes. A Worker is a varv REPL with a shell under your user, so what it may not do is enforced by what the controller will accept from its token and by the review gate before publishing. Filesystem and network restrictions need real process isolation, such as a bubblewrap or Guix container around the Worker's REPL, and belong with the external origins in section 11. Until then the token boundary holds only against a Worker that uses its own token. Running as your user, a Worker can read your owner token from `~/.local/share/varv/super/token`, or send the loopback web server a request with a `tailscale-user-login` header it made up, and either way it acts as you. Closing that needs Workers under a separate uid, or in a container without the token file and the loopback port. A check in the controller cannot close it.
- Approval refers to an immutable artifact: a revision id and the hash of its `wf` evidence. A later change makes the approval stale, and `approve!` on a stale revision is rejected.
- `wf` gates and the independent reviewer establish that code works. They are not a security boundary and do not stand in for your authorization of a side effect.
- Voice input is yours, but a transcription error is still an instruction, so dictated text never completes an `action` ask.
- The phone page keeps loopback binding, `tailscale serve` (never `funnel`) and the owner-login check, plus the hardening in section 7.
- Credentials stay out of events and asks. The controller refuses commands whose payload matches the secret patterns `make lint` already uses.
- nREPL ports stay on loopback. A remote endpoint (section 11) needs tailnet ACLs first.

## 11. Later

Each of these keeps the model above and adds an origin, a surface or a host.

- **GitHub and CI triggers.** A `gh` poller and a CI poller append events with external ids, deduplicated and coalesced per external object. Comments on a PR that names a thread's handle pass through to its Worker; a CI failure on main is a candidate for the Router. Besides durable delivery, execution isolation and token identity, they need per-origin permissions in code, which the controller does not have while every input is yours. External text is shown to you but never reaches a model with tools unless policy says so, and an external origin's Worker publishes only after your approval of the revision.
- **Work the agent starts on its own.** A CI failure on main starts a `bug-fix` Worker with `--repro` set to the failing check, in a thread marked speculative that stays in Quiet. It surfaces only when the `wf` run reaches `done` with an independent review; otherwise the output is discarded. Speculative Workers need real process isolation first.
- **Emacs views.** A thread view as an org buffer with asks as checkboxes beside a `jj diff`, an inbox buffer, and the varv composer pinned to the Router, for long replies and line-by-line review.
- **An always-on Router.** Moving the controller and the Router to an always-on host on the tailnet makes the agent reachable while the laptop sleeps. Workers that need the laptop's working copy then wait for it, and on wake the laptop's bb nREPL serves as the endpoint that runs commands. Needs tailnet ACLs on nREPL first.

## 12. Cost and measurement

The DeepSeek ablation measured about 23M cache-read tokens per run for the two-level design against 6 to 11M for one session with subagents, on a synthetic load with simulated coding and five runs per design. Treat it as a direction, not a prediction for this laptop. Expect parallel Workers to use Claude subscription limits faster. Mitigations are deterministic routing by handle and, when set, the `:workers` limit.

Measure outcomes against today's manual Herdr workflow on a dozen real varv tasks: time from request to Worker start, time spent waiting on you, time to done, routing mistakes, duplicate deliveries, recoveries, tokens, and the number of times you were interrupted. The goal is more finished work per unit of your attention, not more parallelism.

## 13. Rollout

The hard correctness properties come first, and the surfaces grow beside them. Each phase ends in a check you can run.

| Phase | Deliverable | Status |
|---|---|---|
| 0 | Plannotator spike | Done 2026-11-02: decision in section 14. |
| 1 | Controller and store | Done: `varv super`, the store, the socket, tokens and the dispatcher. Idempotent retry, rollback and replay are tested, and a live SIGKILL mid-reply kept the events. |
| 2 | Ask and reply protocol | Done: supersede, mark read, archive, the section rule, the `*varv inbox*` buffer and the phone's views. A stale Send is a 409 with the current asks. |
| 3 | Worker ownership and isolation | Done: a jj workspace, a `wf` run and an Emacs buffer per Worker, an optional `:workers` limit with queueing, generations with their own workspaces, and a finished Worker's revision landed on your line. |
| 4 | Router and dispatch | Done: handles route without a model, the rest reaches the Router in batches, and the Router runs in a sandbox with no shell or files. Routing accuracy on real requests is not yet measured. |
| 5 | Jobs and recovery | Done: job exits wake their Worker across controller restarts, jobs are never relaunched, a cancel kills only jobs whose pid and start time match, health names every needs-human reason, and a Worker whose session ended waits to be resumed and is told which jobs a reboot killed. Laptop suspend and resume is not acceptance-tested. |
| 6 | Voice | Done: Cmd+Shift+M sends dictation through `varv say`, spoken handles and picks work, and voice cannot pick or send action asks. The recorded-clip acoustic acceptance for "tee twelve, option two" remains unverified. |

## 14. Decisions

- This version has two surfaces, terminal Emacs (in the `varv-super` daemon, seen through Herdr) and the phone, and only your own input. GitHub and CI integrations and work the agent starts on its own wait for section 11.
- Voice uses Cmd+Shift+M for now, bound in segel; roder's application layers are checked when the bind is added, with the keybindings skill.
- Router replies are text only, also when the request was spoken.
- No push notifications. The phone shows what needs you when you open it, and the badge in the page title does the rest. The laptop cannot notify while asleep in any case.
- Plannotator: the phase 0 spike sent a question over its MCP HTTP endpoint and read it back, but replies reach an agent only by polling, the installed version lacks the documented `inbox call`, and a bridge would mirror its ask states into the controller. The ask lifecycle and both views are built in varv. Plannotator can become a later surface through `send_message` and `wait_for_reply`.
- Router model: deterministic routing by handle first, a mid-priced model for the rest. Routing accuracy is measured on real requests before the model is chosen.
- Memory: archived threads, their summaries, events and links to conversations and `wf` evidence are kept indefinitely and searchable. No memory subsystem until that is a problem.
