(ns varv.surface-property-test
  "Property tests for high-value pure surfaces outside the controller state
  machine (delimiters, web.markdown, super.final, kaj, super.notify, heavy)
  plus scale probes past fixed thresholds (compact-keep = 200, max-removed-closers = 256)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.delimiters :as delim]
            [varv.heavy :as heavy]
            [varv.kaj :as kaj]
            [varv.props :as props]
            [varv.super.final :as final]
            [varv.super.model :as model]
            [varv.super.notify :as notify]
            [varv.web.markdown :as md]))

;; 1. varv.delimiters

(def ^:private gen-delim-piece
  (gen/elements ["(" ")" "[" "]" "{" "}" " " "\n" "foo" "1" "\"ok)\"" "\"a\\\"b\"" "\\)" "\\(" "; comment )" "; tail" "\""]))

(def ^:private gen-delim-input
  (gen/frequency
   [[4 (gen/fmap #(apply str %) (gen/vector gen-delim-piece 0 24))]
    [2 (gen/let [body (gen/elements ["(defn f [x] (+ x 1)" "(let [a {:k [1 2" "(do (foo ; trailing comment" "(foo \\)" "(+ 1 2)) ; )"])
                 extra (gen/elements ["" ")" "))" ")))" " ; end"])]
         (str body extra))]
    [1 (gen/let [prefix (gen/elements ["" "(str " "(let [x "])
                 body (gen/elements ["\"unclosed" "\"escaped\\\"" "\"a\nb"])]
         (str prefix body))]
    [1 (gen/return nil)]
    [1 gen/string]]))

(deftest property-delimiters-repair-is-sound-idempotent-and-safe
  (props/check "delimiters repair" 400
               (prop/for-all [s gen-delim-input]
                 (let [sc (delim/scan s)
                       r (delim/repair s)]
                   (props/reached! :clean (= :clean (:kind r)))
                   (props/reached! :repaired (= :repaired (:kind r)))
                   (props/reached! :unbalanced (= :unbalanced (:kind r)))
                   (props/reached! :unclosed-string (= :unclosed-string (get-in sc [:balance :kind])))
                   (props/reached! :trailing-comment-repaired
                                   (and (= :repaired (:kind r)) (string? s) (str/includes? s ";")
                                        (str/includes? (:content r) "\n")))
                   (props/reached! :nil-input (nil? s))
                   (and (contains? #{:clean :repaired :unbalanced} (:kind r))
                        ;; Unclosed strings are never :clean or :balanced
                        (if (= :unclosed-string (get-in sc [:balance :kind]))
                          (and (not= :clean (:kind r)) (not= :balanced (get-in sc [:balance :kind])))
                          true)
                        ;; Any repaired output MUST scan :balanced and repair to :clean (idempotent)
                        (if (= :repaired (:kind r))
                          (and (= :balanced (get-in (delim/scan (:content r)) [:balance :kind]))
                               (= {:kind :clean} (delim/repair (:content r))))
                          true))))
               :reach #{:clean :repaired :unbalanced :unclosed-string :trailing-comment-repaired :nil-input}))

(deftest property-delimiters-scale-probe-past-256-closers
  (props/check "delimiters >256 closers" 80
               (prop/for-all [n (gen/one-of [(gen/choose 1 256) (gen/choose 257 320)])
                              closer (gen/elements [\) \] \}])]
                 (let [s (str "(+ 1 2)" (apply str (repeat n closer)))
                       r (delim/repair s)]
                   (props/reached! :within-256 (<= n 256))
                   (props/reached! :past-256 (> n 256))
                   (if (<= n 256)
                     (and (= :repaired (:kind r)) (= "(+ 1 2)" (:content r)))
                     (= :unbalanced (:kind r)))))
               :reach #{:within-256 :past-256}))

;; 2. varv.web.markdown

(def ^:private allowed-md-tags
  #{:p :h3 :blockquote :ul :ol :li :pre :code :code.path :strong
    :a :a.ref :a.ref.path :span.path :div.table :table :thead :tbody :tr :th :td})

(defn- hiccup-nodes
  "All hiccup element vectors inside TREE."
  [tree]
  (tree-seq vector? #(if (and (vector? %) (keyword? (first %)))
                       (let [start (if (map? (second %)) 2 1)] (subvec % start))
                       %)
            tree))

(def ^:private gen-markdown-text
  (gen/frequency
   [[4 (gen/fmap #(str/join "\n" %)
                 (gen/vector
                  (gen/elements ["# Heading"
                                 "Plain text with **bold** and `code`"
                                 "[click](javascript:alert(1))"
                                 "[img](data:text/html,<script>alert(1)</script>)"
                                 "[multi\nline](https://example.com/path)"
                                 "<script>alert(1)</script><img src=x onerror=alert(1)>"
                                 "See https://example.com/a. and T12 and W34"
                                 "Open /tmp/report.html and /home/user/file.clj"
                                 "> quoted line"
                                 "- list item"
                                 "1. ordered item"
                                 "| a | b |\n| - | - |\n| 1 | 2 |"
                                 "```clj\n(+ 1 2)\n```"])
                  1 5))]
    [1 (gen/return nil)]
    [2 gen/string]]))

(deftest property-markdown-never-emits-unsafe-links-raw-html-or-nil-href
  (props/check "markdown safety" 300
               (prop/for-all [text gen-markdown-text]
                 (let [blocks (md/render text)
                       inlines (md/inline text)
                       elems (filter #(and (vector? %) (keyword? (first %)))
                                     (concat (hiccup-nodes blocks) (hiccup-nodes inlines)))
                       links (filter #(#{:a :a.ref :a.ref.path} (first %)) elems)]
                   (props/reached! :nil-markdown (nil? text))
                   (props/reached! :multiline-link (and (string? text) (str/includes? text "multi\nline")))
                   (props/reached! :xss-input (and (string? text) (or (str/includes? text "javascript:") (str/includes? text "<script>"))))
                   (props/reached! :has-safe-link (seq links))
                   (and (vector? blocks)
                        (vector? inlines)
                        (every? #(allowed-md-tags (first %)) elems)
                        (every? (fn [el]
                                  (let [attrs (when (map? (second el)) (second el))
                                        href (:href attrs)
                                        children (subvec el (if attrs 2 1))]
                                    (and (string? href)
                                         (boolean (re-find #"^(?:https?://|#)" href))
                                         (not (re-find #"(?i)^\s*(?:javascript|data|vbscript):" href))
                                         (every? some? children))))
                                links))))
               :reach #{:nil-markdown :multiline-link :xss-input :has-safe-link}))

;; 3. varv.super.final

(def ^:private gen-final-text
  (gen/frequency
   [[4 (gen/fmap #(str/join " " %)
                 (gen/vector (gen/elements ["See" "`/home/a/b.clj`," "**/tmp/x.html**."
                                            "(https://example.com/a?b=1)" "word\nnext" "**bold**" "`code`" ""])
                             0 8))]
    [1 (gen/return nil)]
    [2 gen/string]]))

(deftest property-final-preview-and-loosen-bounds-and-idempotence
  (props/check "final preview and loosen" 300
               (prop/for-all [text gen-final-text
                              n (gen/one-of [(gen/elements [0 1 2 3 10 50 200]) (gen/choose 0 120)])]
                 (let [p (final/preview text n)
                       s (str text)
                       l1 (final/loosen s)
                       l2 (final/loosen l1)]
                   (props/reached! :n-zero (= 0 n))
                   (props/reached! :n-one (= 1 n))
                   (props/reached! :n-two (= 2 n))
                   (props/reached! :truncated (str/ends-with? p "…"))
                   (props/reached! :loosened-changed (not= s l1))
                   (and (<= (count p) n)
                        (not (str/includes? p "\n"))
                        (not (str/includes? p "**"))
                        (not (str/includes? p "`"))
                        (= l1 l2))))
               :reach #{:n-zero :n-one :n-two :truncated :loosened-changed}))

;; 4. varv.kaj

(def ^:private gen-bad-cmd
  (gen/one-of
   [(gen/let [a gen/string-alphanumeric
              sep (gen/elements ["\n" "\r" "\u0000" "\r\n"])
              b gen/string-alphanumeric]
      (str a sep b))
    (gen/elements ["" "   " "\t" nil 123])]))

(def ^:private gen-bad-pane-id
  (gen/one-of
   [(gen/elements ["../secret" "../../etc/passwd" "1/../2" "1\ncheckpoint" "1\r\nstatus" "1\u0000" "" "abc" "-1" "1.5" nil])
    (gen/let [a (gen/elements ["../" "/tmp/" "1 " "a"])
              b gen/string-alphanumeric]
      (str a b))]))

(deftest property-kaj-rejects-injection-and-path-traversal
  (let [tmp (str (fs/create-temp-dir {:prefix "kaj-prop"}))
        vals-dir (str (fs/create-dirs (fs/path tmp "kaj" "values")))]
    (try
      ;; Plant a secret EDN file outside values-dir that "../secret" would reach without validation.
      (spit (str (fs/path tmp "kaj" "secret.edn")) (pr-str {:table {:headers ["secret"] :rows [["leaked"]]}}))
      (spit (str (fs/path vals-dir "42.edn")) (pr-str {:table {:headers ["ok"] :rows [["1"]]}}))
      (with-redefs [kaj/values-dir (constantly vals-dir)]
        (props/check "kaj reject direction" 250
                     (prop/for-all [bad-cmd gen-bad-cmd
                                    bad-pane gen-bad-pane-id
                                    op (gen/elements ["tab.new" "tab.close" "tab.next" "tab.prev" "tab.select" "checkpoint" "evil.op"])
                                    bad-arg (gen/let [a gen/string-alphanumeric
                                                      sep (gen/elements ["\n" "\r" "\u0000"])
                                                      b gen/string-alphanumeric]
                                              (str a sep b))]
                       (let [r-cmd (kaj/send-command "/tmp/nonexistent-kaj.sock" bad-cmd)
                             r-pane (kaj/pane-frame "/tmp/nonexistent-kaj.sock" bad-pane)
                             r-tbl (kaj/read-pane-table bad-pane)
                             r-ctl (kaj/ctl! "/tmp/nonexistent-kaj.sock" {:op op :arg bad-arg})
                             ok-tbl (kaj/read-pane-table "42")]
                         (props/reached! :bad-cmd-rejected (= {:ok false :error "invalid command"} r-cmd))
                         (props/reached! :bad-pane-rejected (= {:ok false :error "invalid pane-id"} r-pane))
                         (props/reached! :traversal-blocked (and (= "../secret" bad-pane) (nil? r-tbl)))
                         (props/reached! :ctl-bad-arg-rejected (and (not= "evil.op" op) (= {:ok false :error "invalid arg"} r-ctl)))
                         (props/reached! :ctl-bad-op-rejected (and (= "evil.op" op) (false? (:ok r-ctl))))
                         (and (false? (:ok r-cmd))
                              (false? (:ok r-pane))
                              (nil? r-tbl)
                              (false? (:ok r-ctl))
                              (= {:headers ["ok"] :rows [["1"]]} ok-tbl))))
                     :reach #{:bad-cmd-rejected :bad-pane-rejected :traversal-blocked
                              :ctl-bad-arg-rejected :ctl-bad-op-rejected}))
      (finally (fs/delete-tree tmp)))))

;; 5. varv.super.notify

(def ^:private gen-notify-state
  (gen/let [t-ids (gen/return ["T1" "T2" "T3"])
            asks (gen/vector (gen/hash-map :t (gen/elements t-ids)
                                           :open? gen/boolean
                                           :at (gen/one-of [(gen/return nil) (gen/choose 1000 10000)]))
                             0 4)
            workers (gen/vector (gen/hash-map :t (gen/elements t-ids)
                                              :state (gen/elements [:starting :working :cancelling :failed :done])
                                              :state-at (gen/choose 1000 10000)
                                              :trouble (gen/elements [nil :needs-human :session-ended]))
                                0 3)
            delay-s (gen/elements [nil 0 5 10])
            now (gen/elements [1000 5000 6000 15000 620000])]
    (let [threads (into {} (for [t t-ids] [t {:id t :title (str "title-" t)}]))
          ask-map (into {} (map-indexed (fn [i {:keys [t open? at]}]
                                          (let [id (str "a" (inc i))]
                                            [id {:id id :thread t :state (if open? :open :answered)
                                                 :text (str "ask " id) :opened-at at :options []}]))
                                        asks))
          worker-map (into {} (map-indexed (fn [i {:keys [t state state-at trouble]}]
                                             (let [id (str "W" (inc i))]
                                               [id (cond-> {:id id :thread t :state state :state-at state-at}
                                                     trouble (assoc :health {:classification trouble :since state-at :problem "p"}))]))
                                           workers))
          threads (reduce (fn [ts [id w]] (update-in ts [(:thread w) :history] (fnil conj []) id)) threads worker-map)]
      {:state (assoc model/empty-state :threads threads :asks ask-map :workers worker-map)
       :policy {:notify-delay-seconds delay-s}
       :now now})))

(deftest property-notify-due-next-at-plan-and-focus-form
  (props/check "notify pure planning" 300
               (prop/for-all [{:keys [state policy now]} gen-notify-state
                              addr-hi (gen/elements [0 1 0x7fff 0x8000 0xffff])
                              addr-lo (gen/choose 0 0xffffffff)]
                 (let [d (notify/due state now policy)
                       na (notify/next-at state policy now)
                       w (notify/waiting state now)
                       p (notify/plan w state now)
                       hex (format "0x%x%012x" addr-hi (bit-and addr-lo 0xffffffffffff))
                       ff (notify/focus-form hex)
                       parsed (edn/read-string ff)
                       live-threads (set (map :thread (vals w)))]
                   (props/reached! :nil-delay-safe (nil? (:notify-delay-seconds policy)))
                   (props/reached! :due-nonempty (seq d))
                   (props/reached! :due-empty-with-pending (and (empty? d) (some? na)))
                   (props/reached! :plan-single (= 1 (count live-threads)))
                   (props/reached! :plan-burst (> (count live-threads) 1))
                   (props/reached! :high-64bit-hex (>= addr-hi 0x8000))
                   (and (if (seq d) (and (some? na) (<= na now)) true)
                        (case (count live-threads)
                          0 (empty? p)
                          1 (and (= 1 (count p)) (= (first live-threads) (:key (first p))))
                          (and (= 1 (count p)) (= :burst (:key (first p)))))
                        (if (seq p)
                          (= (= :critical (:urgency (first p)))
                             (boolean (some #(= :critical (:urgency %)) (vals w))))
                          true)
                        (list? parsed)
                        (= 'segel.main/focus! (first parsed))
                        (integer? (second parsed)))))
               :reach #{:nil-delay-safe :due-nonempty :due-empty-with-pending :plan-single :plan-burst :high-64bit-hex}))

;; 6. varv.heavy

(defn- sq
  "S in bash single quotes, a quote inside written '\\''."
  [s]
  (str "'" (str/replace s "'" "'\\''") "'"))

(defn- dq
  "S in bash double quotes."
  [s]
  (str "\"" (str/replace s #"[\"\\\\$`]" #(str "\\" %)) "\""))

(def ^:private heavy-cores
  ["make test" "make -C desktop test ONLY=roder" "snabb test" "snabb test:tern" "./check.sh" "dev/check.sh"
   "zig build test" "zig test m.zig -l c" "guix system reconfigure c.scm" "guix home -L m build h.scm" "guix pull" "npm run check" "cargo test"
   "quint verify a.qnt" "snabb eval:replay r1" ".venv/bin/pytest -x"])

(def ^:private light-cores ["jj log" "make lint" "snabb lint" "wf status" "guix describe" "echo done" "ls"])

(def ^:private offloaded-cores
  "guix commands whose builds the laptop's daemon (--max-jobs=0) sends to
  guix-builder, and guix system or home actions that only read."
  ["guix build -f x.scm" "guix build -L modules -e '(@ (p) tern)'" "guix package -i hello" "guix build -d -f x.scm"
   "guix system describe" "guix home list-generations" "guix system -L m search zig"])

(def ^:private print-only-flags
  "Heavy commands and flags that make each only print or plan."
  {"make test" ["-n" "--dry-run" "--just-print" "-q" "LIST=1" "--help"]
   "make -C desktop test ONLY=roder" ["-n" "LIST=1" "--version"]
   "zig build test" ["-l" "--list-steps" "--help"]
   "cargo test" ["--help" "--version"]
   "quint verify a.qnt" ["--help"]
   "guix system reconfigure c.scm" ["-n" "--dry-run" "--help"]
   "guix pull" ["-l" "--list-generations=1m" "--news" "--roll-back"]
   "chromium --headless http://x" ["--version"]})

(defn- with-flag
  "CMD with FLAG after the tool's word, or guix's subcommand (AT :front), or
  at the end."
  [cmd flag at]
  (let [ws (str/split cmd #" ")
        k (if (= "guix" (first ws)) 2 1)]
    (str/join " " (if (= at :front) (concat (take k ws) [flag] (drop k ws)) (conj ws flag)))))

(def ^:private gen-shell-core
  "One simple command and the slot it needs: a heavy command, a light one, a
  reader whose quoted argument names a heavy command, or a browser."
  (gen/one-of
   [(gen/fmap (fn [c] [c :heavy]) (gen/elements heavy-cores))
    (gen/fmap (fn [c] [c nil]) (gen/elements light-cores))
    (gen/fmap (fn [c] [c nil :offloaded]) (gen/elements offloaded-cores))
    (gen/let [[c flags] (gen/elements (vec print-only-flags))
              flag (gen/elements flags)
              at (gen/elements [:front :end])]
      [(with-flag c flag at) nil :prints-only])
    (gen/let [[c flags] (gen/elements (vec (dissoc print-only-flags "chromium --headless http://x")))
              flag (gen/elements flags)]
      [(str c " -- " flag) :heavy :flag-after-dashdash])
    (gen/let [reader (gen/elements ["rg -n -e foo" "grep -n foo" "jj diff" "jj file show" "git diff" "cat"])
              path (gen/elements ["check.sh" "dev/check.sh" "make test" "snabb test"])]
      [(str reader " -- " path) nil :paths-after-dashdash])
    (gen/let [script (gen/elements ["./check.sh" "dev/check.sh" "snabb test"])
              flag (gen/elements ["--help" "--version" "-n"])]
      [(str script " " flag) :heavy :script-flag])
    (gen/let [opt (gen/elements ["-n" "-nx" "-n -e"])
              script (gen/elements ["check.sh" "dev/check.sh"])]
      [(str "bash " opt " " script) nil :syntax-only])
    (gen/let [h (gen/elements heavy-cores)
              said (gen/elements ["%s" "don't %s" "run %s; ok" "a && %s" "$(%s)" "`%s`" "%s | tail"])
              quote (gen/elements [sq dq])
              reader (gen/elements ["rg -n" "grep -nE" "jj describe -m" "jj commit -m" "wf attest --claim" "git log --grep" "echo"])]
      [(str reader " " (quote (format said h)) " src") nil])
    (gen/fmap (fn [f] [(str "cat " f) nil]) (gen/elements ["check.sh" "dev/check.sh" "Makefile"]))
    (gen/let [bin (gen/elements ["chromium" "flatpak run --filesystem=/tmp/s com.google.Chrome" "/usr/bin/chrome"])
              shot (gen/elements [nil "--screenshot=/tmp/a.png" "--print-to-pdf=/tmp/a.pdf"])]
      [(str bin " --headless" (when shot (str " " shot)) " http://x") (if shot :light :heavy)])]))

(def ^:private shell-wrappers
  "How a command line puts a command at command position: each takes the
  inner text and gives the outer."
  {:cd #(str "cd /tmp/w && " %)
   :env #(str "env -u WF_RUN A=1 " %)
   :assign #(str "ZIG=/z/zig " %)
   :timeout #(str "timeout -k 5 600 " %)
   :bash-c #(str "bash -c " (sq %))
   :sh-c #(str "sh -c " (dq %))
   :subshell #(str "(" % ")")
   :pipe #(str % " 2>&1 | tail -5")
   :for #(str "for i in 1 2; do " % "; done")
   :guix-shell #(str "guix shell -e '(load \"z.scm\")' -- " %)})

(def ^:private gen-shell-line
  "A command line of 1 to 4 wrapped commands, with the slot it needs: heavy
  when any command needs it, else light when any does. Which wrappers can
  occur is drawn per case."
  (gen/let [active (gen/not-empty (gen/set (gen/elements (keys shell-wrappers))))
            parts (gen/vector (gen/tuple gen-shell-core (gen/vector (gen/elements (vec active)) 0 3)) 1 4)
            seps (gen/vector (gen/elements [" && " "; " " || " "\n" " | "]) 3)]
    (let [texts (map (fn [[[c _] ws]] (reduce #((shell-wrappers %2) %1) c ws)) parts)
          kinds (set (map (comp second first) parts))
          ;; Run where check.sh carries the self marker, a check.sh needs no
          ;; slot from its caller, unless a cd (to /tmp/w) came before it.
          self-kinds (loop [[[[c k] ws] & more] parts, cd? false, acc #{}]
                       (if-not c
                         acc
                         (let [cd? (or cd? (boolean (some #{:cd} ws)))
                               mine? (and (not cd?) (re-find #"^(\./|dev/)?check\.sh(\s|$)" c))]
                           (recur more cd? (conj acc (if mine? :self k))))))
          slot (fn [ks] (cond (ks :heavy) :heavy (ks :light) :light))]
      {:cmd (apply str (first texts) (mapcat vector seps (rest texts)))
       :want (slot kinds)
       :want-self (slot self-kinds)
       :self-skip? (contains? self-kinds :self)
       :wrapped (some (comp seq second) parts)
       :tags (set (keep #(get (first %) 2) parts))
       :reader (some (fn [[[c k] ws]] (and (nil? k) (some #(str/includes? c %) heavy-cores) (seq ws))) parts)})))

(def ^:private slot-dirs
  "Two scratch directories with a check.sh and dev/check.sh: :self's carry the
  heavy/self-marker line, :plain's do not."
  (delay (into {} (for [k [:self :plain]
                        :let [d (str (fs/create-temp-dir {:prefix "varv-slot-"}))]]
                    (do (doseq [f ["check.sh" "dev/check.sh"]]
                          (fs/create-dirs (fs/parent (fs/path d f)))
                          (spit (str (fs/path d f)) (str "#!/usr/bin/env snabb\n" (when (= k :self) ";; varv-heavy: self\n") "(println 1)\n")))
                        [k d])))))

(deftest property-heavy-slot-kind-and-estimate-safety
  (props/check "heavy slot-kind and estimate" 300
               (prop/for-all [{:keys [cmd want want-self self-skip? wrapped reader tags]} (gen/frequency [[9 gen-shell-line] [1 (gen/return {:cmd nil :want nil})]])
                              self? gen/boolean
                              durations (gen/vector (gen/one-of [(gen/choose -1000 100000) (gen/return Long/MAX_VALUE)]) 0 6)
                              elapsed (gen/one-of [(gen/return nil) (gen/choose -500 200000)])
                              ahead (gen/one-of [(gen/return nil) (gen/choose -5 10)])]
                 (let [got-slot (heavy/slot-kind cmd :dir (@slot-dirs (if self? :self :plain)))
                       want (if self? want-self want)
                       est (heavy/estimate {:durations durations :elapsed-ms elapsed :ahead ahead})
                       nonneg (filter #(and (number? %) (not (neg? %))) durations)]
                   (props/reached! (or want :none))
                   (props/reached! :nil-cmd (nil? cmd))
                   (props/reached! :self-slotted-skipped (and self? self-skip?))
                   (props/reached! :self-slotted-still-heavy (and self? self-skip? (= :heavy want)))
                   (props/reached! :unmarked-check-heavy (and (not self?) self-skip?))
                   (props/reached! :wrapped-heavy (and wrapped (= :heavy want)))
                   (props/reached! :wrapped-reader-only (and reader (nil? want)))
                   (doseq [t [:offloaded :prints-only :flag-after-dashdash :paths-after-dashdash :script-flag :syntax-only]]
                     (props/reached! t (contains? tags t)))
                   (props/reached! :only-unslotted-variants (and (seq tags) (nil? want)))
                   (props/reached! :estimate-huge (some #(= Long/MAX_VALUE %) durations))
                   (props/reached! :estimate-nil (nil? est))
                   (props/reached! :estimate-present (some? est))
                   (and (= want got-slot)
                        (if (empty? nonneg)
                          (nil? est)
                          (and (>= (:ms est) 0)
                               (>= (:mean est) 0)
                               (= (count nonneg) (:holds est)))))))
               :reach #{:heavy :light :none :nil-cmd :wrapped-heavy :self-slotted-skipped :self-slotted-still-heavy :unmarked-check-heavy :wrapped-reader-only
                        :offloaded :prints-only :flag-after-dashdash :script-flag :syntax-only :only-unslotted-variants
                        :estimate-huge :estimate-nil :estimate-present}))

(deftest property-guix-shell-runs-outside-heavy-lock
  (props/check "guix shell unwraps outside heavy lock" 120
               (prop/for-all [with-cd? gen/boolean
                              expr-arg? gen/boolean
                              inner (gen/elements ["zig build test"
                                                   "./check.sh"
                                                   "make test"
                                                   "echo hi"
                                                   "zig build test && echo done"])]
                 (let [cd-part (if with-cd? "cd /tmp/ws && " "")
                       g-args (if expr-arg? "-e '(load \"guix.scm\")'" "zig glslang")
                       cmd (str cd-part "guix shell " g-args " -- " inner)
                       kind (heavy/slot-kind cmd :dir (@slot-dirs :plain))
                       out (heavy/wrap-command cmd kind :dir (@slot-dirs :plain) :lock "/tmp/fake-heavy.lock")
                       split (heavy/split-guix-shell cmd)
                       chained? (str/includes? inner "&&")
                       heavy-inner? (= :heavy (heavy/slot-kind inner :dir (@slot-dirs :plain)))]
                   (props/reached! :unwrapped (and heavy-inner? (not chained?) (some? split)))
                   (props/reached! :with-cd (and with-cd? (some? split)))
                   (props/reached! :non-heavy-untouched (not heavy-inner?))
                   (props/reached! :chained-falls-back (and chained? (nil? split)))
                   (cond
                     (not heavy-inner?) (= cmd out)
                     chained? (and (nil? split) (str/includes? out "flock"))
                     :else (and (some? split)
                                (str/starts-with? out (str cd-part "guix shell " g-args " -- bash -c "))
                                (str/includes? out "flock")
                                (< (str/index-of out "guix shell") (str/index-of out "flock"))))))
               :reach #{:unwrapped :with-cd :non-heavy-untouched :chained-falls-back}))

;; 7. Scale probe: model/compactable past compact-keep = 200

(deftest property-compactable-scale-probe-past-200
  (props/check "compactable >200 outbox rows" 40
               (prop/for-all [total (gen/choose 201 280)
                              seed-n gen/nat]
                 (let [rows (into {}
                                  (for [i (range 1 (inc total))
                                        :let [id (str "o" i)
                                              st ([:done :dropped :pending :sent] (mod (+ i seed-n) 4))
                                              conv (["router" "c-done" "c-live"] (mod (+ i (quot seed-n 3)) 3))]]
                                    [id {:id id :thread "T1" :conversation conv :state st :text "t"}]))
                       open-reply-row (str "o" (inc (mod seed-n (max 1 (- total model/compact-keep)))))
                       state (assoc model/empty-state
                                    :counters {:outbox total :workers 2 :threads 1}
                                    :threads {"T1" {:id "T1" :worker "W2"}}
                                    :workers {"W1" {:id "W1" :thread "T1" :state :done :conversation "c-done"}
                                              "W2" {:id "W2" :thread "T1" :state :working :conversation "c-live"}}
                                    :replies {"r1" {:id "r1" :state :sent :outbox open-reply-row :worker "W2"}}
                                    :outbox rows)
                       c (model/compactable state model/compact-keep)
                       dropped-ids (:outbox c)
                       newest-cutoff (- total model/compact-keep)
                       expected (vec (for [i (range 1 (inc newest-cutoff))
                                           :let [id (str "o" i)
                                                 o (rows id)]
                                           :when (and (#{:done :dropped} (:state o))
                                                      (not= id open-reply-row)
                                                      (not= "c-live" (:conversation o)))]
                                       id))
                       compacted (model/fold state {:seq 1 :at 0 :kind :compacted :data c})]
                   (props/reached! :compacted-rows (seq dropped-ids))
                   (props/reached! :kept-newest-200 (every? #(contains? (:outbox compacted) (str "o" %))
                                                            (range (inc newest-cutoff) (inc total))))
                   (and (= expected dropped-ids)
                        (empty? (:outbox (model/compactable compacted model/compact-keep))))))
               :reach #{:compacted-rows :kept-newest-200}))
