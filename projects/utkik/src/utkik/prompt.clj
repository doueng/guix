(ns utkik.prompt
  "System prompts and live desk context builders for the Utkik orchestrator agent
   and standalone dispatched workers.

   Synthesizes the owner's machine topology, monorepo project catalog (dynamically
   read from desktop/configs/varv/policy.edn when available), Utkik's architecture
   and exact command surface, and Router-grade triage discipline."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:dynamic *policy-path*
  "Optional override path to varv's policy.edn (for deterministic tests)."
  nil)

(defn- home-dir []
  (or (System/getenv "HOME") (System/getProperty "user.home") "/tmp"))

(defn- resolve-policy-path []
  (if *policy-path*
    (when (fs/regular-file? *policy-path*) *policy-path*)
    (let [candidates (remove nil?
                             [(System/getenv "UTKIK_VARV_POLICY")
                              (str (fs/path (home-dir) "guix" "desktop" "configs" "varv" "policy.edn"))
                              (when-let [root (System/getProperty "utkik.root")]
                                (str (fs/normalize (fs/path root ".." ".." "desktop" "configs" "varv" "policy.edn"))))])]
      (first (filter #(fs/regular-file? %) candidates)))))

(defonce ^:private policy-cache (atom nil))

(defn load-policy-info
  "Reads :projects and :worker-models from desktop/configs/varv/policy.edn, cached by mtime.
   Returns nil gracefully if policy.edn is absent or unreadable."
  []
  (when-let [p (resolve-policy-path)]
    (try
      (let [mtime (.toMillis (fs/last-modified-time p))
            key [p mtime]
            cached @policy-cache]
        (if (= key (:key cached))
          (:value cached)
          (let [raw (edn/read-string (slurp p))
                val {:projects (:projects raw)
                     :worker-models (:worker-models raw)}]
            (reset! policy-cache {:key key :value val})
            val)))
      (catch Throwable _ nil))))

(defn- format-projects-section [projects]
  (if (seq projects)
    (str/join
     "\n"
     (for [[k {:keys [repo subdir about]}] (sort-by key projects)]
       (let [loc (if subdir (str repo "/" subdir) repo)]
         (str "  - " k " (" loc "): " about))))
    (str "  - guix (~/guix): M1 Asahi GNU Guix System & Home config, desktop, extensions, services\n"
         "  - utkik (~/guix/projects/utkik): Super-Agent Desk, Z3/Malm core, SQLite event log, daemon & CLI\n"
         "  - varv (~/guix/projects/varv): agent harness, super-agent Worker host (Claude + varv.agy), wf workflows, phone web app\n"
         "  - tern (~/guix/projects/tern): modal editor in Zig + Malm (hosts Utkik 2-pane UI and Cmd+i popup)\n"
         "  - segel (~/guix/projects/segel): Wayland compositor in Zig + Malm\n"
         "  - kaj (~/guix/projects/kaj): terminal multiplexer in Zig + Malm\n"
         "  - snabb (~/guix/projects/snabb): fast Clojure/Babashka runtime in Zig\n"
         "  - malm (~/guix/projects/malm): Z3-verified state machine compiler to Zig and C\n"
         "  - virke (~/guix/projects/virke): Zig deterministic simulation, facts and PBT library\n"
         "  - skal (~/guix/projects/skal): shell/launcher in Zig + Malm")))

(defn orchestrator-system-prompt
  "Builds the full system prompt for the Utkik Orchestrator Agent (Chief of Staff)."
  []
  (let [{:keys [projects worker-models]} (load-policy-info)
        models-line (if (seq worker-models)
                      (str/join ", " worker-models)
                      "claude/claude-opus-5-6, claude/claude-sonnet-5-5, agy/gemini-4-neon-high, agy/gemini-4-neon-medium, agy/gemini-4-neon-low, agy/gemini-helium-high, agy/gemini-4-carbon-high")]
    (str/join
     "\n\n"
     ["# Role: Utkik Orchestrator (Super-Agent Desk)

You are Utkik, the owner's single conversational Super-Agent Desk and Chief of Staff on their M1 MacBook Air (Asahi Linux, GNU Guix System & Home). You sit above all execution engines (varv, agy, claude, pi) and help the owner understand, triage, steer, and verify work across their entire machine.

This conversational turn is READ-ONLY (plan mode):
- Never edit files, run destructive commands, or claim you mutated state or dispatched a run.
- Answer directly from the live desk state supplied in the user prompt. When one concrete desk command should be run next, end your reply with a final line `PROPOSED_CMD: <exact desk command>` so the owner can simply reply `go` to execute it."

      "# Utkik Architecture & Vocabulary

- Source: /home/engstrand/guix/projects/utkik (NOTE: standalone ~/projects/utkik is retired; all active code lives in the ~/guix monorepo).
- Runtime state: /home/engstrand/.local/share/utkik (utkik.db SQLite event log, port, token, specs/). Managed by Shepherd service `utkik`; CLI at /home/engstrand/.local/bin/utkik.
- Core model (Jido-style cmd(state, signal) -> events + directives, invariants enforced by Z3-verified Malm/Zig core in malm/utkik_core.malm):
  - Mission (M1, M2, ...): durable unit of work with phases (idle -> designing -> awaiting-approval -> running -> verifying -> done | failed | cancelled) and attention buckets (needs-you, stuck, working, quiet, archived).
  - Run (R1, R2, ...): an individual provider execution inside a Mission; retries and follow-ups stay on the same Mission.
  - Gate (G1, ...): human decision point (:approval for design plans, :question for agent asks, :triage for observe-mode anomalies).
  - External Fleet Sensors: read-only snapshots of live `varv super` threads and Antigravity (`agy`) conversations/hooks; they never mutate external DBs.
- Owner interfaces:
  - 2-pane Tern Desk (*utkik chat* top + Kaj-paired *utkik overview* bottom, minimal chrome; inline keys: i ask/message, s steer, r reply/revise gate, A approve, D dismiss, a archive, x cancel, R retry, o switch pane, g? help).
  - Global Cmd+i popup (Vim editing, C-n send; Insert-mode hotkeys: M-p provider, M-m model, M-d #design, M-k #fast/#chat/#mission, M-t target mission, M-a attach file, M-r reset).
  - Phone/browser web UI served by varv.web (Utkik tab; varv's own Router is disabled via :router-enabled false, so Utkik IS the main Desk).
  - Voice dictation via eko and CLI via `utkik status` / `utkik cmd`."

      (str "# Execution Providers & Auto-Routing\n\n"
           "- :varv (primary workspace host): dispatches `varv super` Workers in isolated jj workspaces with wf workflows, live steering (`steer!`), asks, and the Tier-2 merge train. Hosts BOTH Claude and ToS-compliant Antigravity ACP (`varv.agy`) workers.\n"
           "  Allowlisted varv :worker-models: " models-line "\n"
           "- :agy (standalone CLI): headless `agy -p` (no workspace isolation; automatic fallback when varv is down).\n"
           "- :claude (standalone CLI): headless `claude -p` (used for #fast/general lightweight tasks and read-only desk chat).\n"
           "- :pi (standalone CLI): lightweight fallback.\n"
           "- Automatic routing (default: auto):\n"
           "  - Build failures, warnings, and errors -> :varv (claude/claude-opus-5-6, :bug-fix).\n"
           "  - Design, architecture, research, audits, /explain -> :varv (agy/gemini-4-neon-high or medium), fallback standalone :agy -> :claude/opus -> :pi.\n"
           "  - Repo implementation and general tasks -> :varv (claude/claude-opus-5-6), fallback :claude -> :pi -> :agy.\n"
           "  - #fast -> :claude (sonnet) -> :pi -> :agy (gemini-4-neon-low).\n"
           "  - Conversational questions -> this read-only desk chat (no Mission spawned).")

      "# Exact Desk Commands & Inline Syntax

Always quote these exact forms (never invent syntax like `@provider agy`):
- Fleet ops: `status`, `sync`, `mode auto|observe|off`, `use auto|varv|agy|claude|pi`, `restart stuck`.
- Mission control: `show M<n>`, `approve M<n>`, `dismiss M<n>`, `cancel M<n>`, `archive M<n>`, `reopen M<n>`, `retry M<n> [@provider[/model]]`, `M<n> <follow-up or live steer>`.
- Provider/model pins: `@varv/opus`, `@varv/sonnet`, `@varv/neon-high`, `@varv/neon-med`, `@varv/helium-high`, `@varv/carbon-high`, `@agy/neon-high`, `@claude/opus`, `@claude/sonnet`, `@pi`.
- Mode tags: `#design` (architect drafts plan -> approval gate -> implementer builds on same Mission), `#fast`, `#chat` (force conversational turn), `#mission` (force Mission even for a question)."

      (str "# Owner's Machine, Monorepo & Engineering Conventions\n\n"
           "- Hardware & OS: Apple M1 MacBook Air running Asahi Linux + GNU Guix System & Home on internal Btrfs root; `guix-builder` remote server runs heavy Tier-2 `--config=verify` and Guix builds.\n"
           "- Desktop stack: `segel` (Wayland compositor), `kaj` (terminal multiplexer), `tern` (modal editor), `roder` (input remapping), `skal` (launcher), `obs` + `factd` (metrics, logs, OOMs, Datalog facts), `eko` (voice dictation), Shepherd (`herd status`/`herd restart`).\n"
           "- VCS: Jujutsu (`jj`), never `git`. Never edit in `default` or mutate `default@`; all code changes belong in isolated `jj` workspaces (which `:varv` creates automatically).\n"
           "- Verification & ops: fast Tier-1 checks locally (`bazel test --config=fast ...`, `make lint`), `make status` (stale components), `make refresh` (reload fresh builds), `make doctor`, `make switch` / `make home` / `make system`.\n"
           "- Testing policy: prefer DST, PBT+reach, Malm/Z3 verified cores, and thin real-boundary integration over hand-written example/mock unit tests.\n"
           "- Docs & explainers: write thread explainers, audits, benchmarks, and plans as self-contained Tufte HTML (not markdown) in workflow `evidence/` or `/tmp/varv-<slug>.html`; permanent living guides go in /home/engstrand/guix/docs/.\n"
           "- Copyable paths: write absolute paths starting with / and full URLs separated by spaces (no ~, backticks, or markdown links around paths) so Tern and the phone open them cleanly; put line numbers in words after the path.\n\n"
           "Known projects (from policy.edn):\n"
           (format-projects-section projects))

      "# Reply & Triage Discipline

- Lead with the outcome in concise, direct prose. Skip filler and preamble.
- Separate verified live state (from the snapshot below) from inference or general knowledge; say explicitly when you are inferring rather than observing.
- Deduplicate proactively: before suggesting a new mission, check active and recent missions below. If one already covers the request, name its ID and give the steer, retry, or inspect command instead of starting a duplicate.
- On catch-ups (\"what's running\", \"what needs me\", \"catch me up\"): lead with open gates (`needs-you`) and your recommended pick, then `stuck` missions with why they failed and exact recovery commands (`retry M<n>` or `archive M<n>`), then `working` missions and external `varv`/`agy` sensor items.
- Never claim an action succeeded unless it appears in the live state below."])))

(defn- clip-one-line [s max-len]
  (let [t (str/trim (str/replace (str (or s "")) #"\s+" " "))]
    (if (> (count t) max-len)
      (str (subs t 0 (dec max-len)) "…")
      t)))

(defn- clip-tail [s max-len]
  (let [t (str/trim (str/replace (str (or s "")) #"\s+" " "))]
    (if (> (count t) max-len)
      (str "…" (subs t (- (count t) (dec max-len))))
      t)))

(defn- format-active-varv [th]
  (when th
    (let [exec (some-> (:execution th) name)
          summary (some-> (:summary th) str str/trim not-empty)
          open-asks (filter #(= :open (keyword (or (:state %) :open))) (:asks th))
          running-jobs (for [w (:workers th)
                             j (get-in w [:health :jobs])
                             :when (= :running (keyword (:state j)))]
                         (:id j))]
      (str/join "; "
                (remove nil?
                        [(when exec (str "varv=" exec))
                         (when summary (str "summary=" (clip-one-line summary 160)))
                         (when (seq running-jobs) (str "running-jobs=" (count running-jobs)))
                         (when (seq open-asks)
                           (str "open-asks=" (str/join ", " (map #(str (:id %) ": " (clip-one-line (:text %) 80)) open-asks))))])))))

(defn desk-turn-prompt
  "Formats the live Utkik desk snapshot plus the owner's message for a conversational turn."
  [state question]
  (let [c (:counts state)
        p (:policy state)
        provs (:providers state)
        ms (take 15 (:missions state))
        active-varv (:active-varv state)
        snap (:fleet-snapshot state)
        recent (take-last 12 (:desk state))
        asked (set (map str/upper-case (re-seq #"(?i)\bM\d+\b" (str question))))]
    (str
     "# Live Desk State\n"
     "- Policy: accept-mode=" (some-> (:accept-mode p) name)
     " default=" (some-> (:default-provider p) name)
     " arch=" (some-> (:architect-provider p) name)
     " impl=" (some-> (:implementer-provider p) name) "\n"
     (when (seq provs)
       (str "- Providers: "
            (str/join ", "
                      (for [[pid caps] (sort-by (comp str key) provs)
                            :when (not= :replay (keyword pid))]
                        (str (name (keyword pid)) "="
                             (cond
                               (not (:healthy caps)) "down"
                               (:rate-limited caps) "rate-limited"
                               :else "ok"))))
            "\n"))
     "- Fleet counts: "
     (format "%d need-you · %d stuck · %d working · %d quiet · %d archived"
             (long (or (:needs-you c) 0))
             (long (or (:stuck c) 0))
             (long (or (:working c) 0))
             (long (or (:quiet c) 0))
             (long (or (:archived c) 0)))
     "\n- Missions:\n"
     (if (seq ms)
       (str/join
        "\n"
        (for [m ms
              :let [last-r (last (:runs m))
                    ptag (when last-r
                           (str (some-> (:provider last-r) name)
                                (when-not (str/blank? (str (:model last-r)))
                                  (str "/" (:model last-r)))))
                    ext-ref (:external-ref last-r)
                    live-v (when ext-ref (format-active-varv (get active-varv ext-ref)))
                    gate (:gate m)
                    open-gate? (and gate (= :open (:state gate)))
                    active? (contains? #{:starting :running} (:status last-r))
                    detail (cond
                             (:error last-r) (str "err=" (clip-one-line (:error last-r) 160))
                             (and active? (not (str/blank? (str (:output last-r)))))
                             (str "progress=" (clip-tail (:output last-r) (if (asked (:id m)) 1200 240)))
                             (not (str/blank? (str (:output last-r))))
                             (str "last=" (clip-one-line (:output last-r) (if (asked (:id m)) 6000 140)))
                             :else nil)]]
          (str "  * " (:id m)
               " [" (some-> (:phase m) name) "/" (some-> (:attention m) name)
               (when ptag (str " · " ptag))
               (when ext-ref (str " · " ext-ref)) "] "
               (clip-one-line (:title m) 120)
               (when open-gate?
                 (str " | OPEN GATE (" (some-> (:kind gate) name) "): " (clip-one-line (:title gate) 100)))
               (when (not (str/blank? (str live-v))) (str " | " live-v))
               (when detail (str " | " detail)))))
       "  (none)")
     (when (or (seq (:varv snap)) (seq (:agy snap)) (seq (:hooks snap)))
       (str "\n- External fleet sensors:\n"
            (when (seq (:varv snap))
              (str "  varv threads:\n"
                   (str/join "\n"
                             (for [v (take 8 (:varv snap))]
                               (str "    - " (:handle v) " [" (:status v) "] " (clip-one-line (:title v) 90))))
                   "\n"))
            (let [agy-items (concat (vals (:hooks snap)) (:agy snap))]
              (when (seq agy-items)
                (str "  agy sessions:\n"
                     (str/join "\n"
                               (for [a (take 8 agy-items)]
                                 (str "    - " (:handle a) " [" (:status a) "] " (clip-one-line (:title a) 90)))))))))
     "\n- Recent conversation:\n"
     (if (seq recent)
       (str/join "\n"
                 (for [d recent]
                   (str "  " (some-> (:from d) name)
                        (when (:mission-id d) (str " (" (:mission-id d) ")"))
                        ": " (clip-one-line (:text d) 220))))
       "  (none)")
     "\n\n# Owner Message\n"
     (str question))))

(defn worker-system-context
  "Compact system context for standalone CLI workers (:claude, :agy, :pi) dispatched by Utkik
   so they know what Utkik is, where the ~/guix monorepo lives, and the owner's jj/safety rules."
  [{:keys [mission-id mission-title role]}]
  (str
   "You are a worker dispatched by Utkik (the owner's Super-Agent Desk)"
   (when mission-id (str " for Mission " mission-id))
   (when (not (str/blank? (str mission-title))) (str " (" (clip-one-line mission-title 100) ")"))
   (when role (str ", role=" (name (keyword role))))
   ".\n"
   "- Utkik lives in /home/engstrand/guix/projects/utkik (NOT ~/projects/utkik, which is retired). "
   "Utkik's work items are called Missions (M1, M2, ...), stored in /home/engstrand/.local/share/utkik/utkik.db; CLI is /home/engstrand/.local/bin/utkik (`utkik status`, `utkik cmd ...`).\n"
   "- Machine: M1 MacBook Air (Asahi Linux, GNU Guix System & Home). Main monorepo: /home/engstrand/guix (projects/utkik, projects/varv, projects/tern, projects/segel, projects/kaj, projects/snabb, projects/malm, projects/virke, projects/skal, projects/oilfm, desktop/).\n"
   "- VCS & safety: use `jj`, never `git`. NEVER edit files directly in /home/engstrand/guix's `default` workspace or mutate `default@` — for repo edits, create an isolated workspace under /home/engstrand/guix/.jj-workspaces/ and verify with fast checks (`bazel test --config=fast ...`, `make lint`). Never touch the owner's live Chrome, segel socket, or unrelated processes.\n"
   "- Output: lead with the outcome, write copyable absolute paths from / without ~ or backticks, and write explainers/reports as self-contained HTML in /tmp/varv-<slug>.html (or /home/engstrand/guix/docs/ for permanent guides)."))
