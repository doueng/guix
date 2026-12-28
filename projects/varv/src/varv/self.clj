(ns varv.self
  "Session-scoped live self-modification for varv on snabb: inspect tracked and
  live definitions, install exploratory mutations with exact undo (including
  out-of-order discard via baseline replay), exercise them, run clean-process
  snabb probes, and promote proven fixes directly into a jj workspace with
  shadow-hash freshness, parinfer stability and probe gating.

  All live mutations stay session-scoped (zero split-brain shadow store). Only
  append-only metadata is logged to events.jsonl for skill-review and eval:self."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rewrite-clj.zip :as z]
            [varv.facts :as facts]
            [varv.sysenv :as sysenv])
  (:import [java.io StringReader StringWriter]
           [java.security MessageDigest]))

(def varv-root
  "The varv directory this code was loaded from: the one holding bb.edn and src."
  (str (-> *file* fs/absolutize fs/parent fs/parent fs/parent)))

(def definition-heads
  "Top-level Clojure definition forms supported by live mutation and promotion."
  #{'defn 'defn- 'def 'defonce 'defmacro 'defmulti 'defmethod})

(def protected-namespaces
  "Namespaces that live self-modification refuses to mutate."
  #{'varv.self 'varv.biogate 'clojure.core})

(def impure-top-level-heads
  "Calls that should not run at top level inside a def/defonce value expression."
  #{'sh '$ 'job 'job-wait 'p/process 'p/shell 'p/sh 'spit 'future 'System/exit
    'Thread. 'java.lang.Thread. 'babashka.process/process 'babashka.process/shell})

(def ^:private parinfer-flags
  ["--no-lisp-vline-symbols" "--no-lisp-block-comments" "--no-guile-block-comments"
   "--no-scheme-sexp-comments" "--no-janet-long-strings"])

(def ^:private state-lock (Object.))

(defonce ^:private state
  (atom {:seq 0 :order [] :by-id {} :baselines {} :stacks {}}))

(defn default-log-path
  "Where self-mod telemetry metadata is appended (never replayed on startup)."
  []
  (or (sysenv/getenv "VARV_SELF_LOG")
      (str (fs/path (sysenv/app-dir
                     (or (sysenv/getenv "XDG_DATA_HOME")
                         (fs/path (or (sysenv/getenv "HOME") (fs/home)) ".local" "share")))
                    "self" "events.jsonl"))))

(defn- now-iso [] (str (java.time.Instant/now)))

(defn sha256-short
  "First 16 hex chars of the SHA-256 digest of S (UTF-8), or nil when S is nil."
  [s]
  (when (some? s)
    (let [md (MessageDigest/getInstance "SHA-256")]
      (.update md (.getBytes (str s) "UTF-8"))
      (subs (apply str (map #(format "%02x" %) (.digest md))) 0 16))))

(defn ns->rel-path
  "Relative Clojure source path under src/ for namespace symbol NS-SYM."
  [ns-sym]
  (str "src/" (-> (str ns-sym) (str/replace "." "/") (str/replace "-" "_")) ".clj"))

(defn find-source-file
  "Find the tracked .clj source file for NS-SYM under ROOT (supporting either a
  varv root or the monorepo root), or nil."
  [root ns-sym]
  (let [rel (ns->rel-path ns-sym)]
    (some (fn [cand] (when (fs/regular-file? cand) (str cand)))
          [(fs/path root rel)
           (fs/path root "projects" "varv" rel)])))

(defn- read-all-forms
  [source]
  (let [rdr (clojure.lang.LineNumberingPushbackReader. (StringReader. (str source)))]
    (binding [*read-eval* false]
      (loop [acc []]
        (let [form (read {:eof ::eof :read-cond :allow} rdr)]
          (if (= ::eof form)
            acc
            (recur (conj acc form))))))))

(defn parse-single-form
  "Parse SOURCE as exactly one complete Clojure form without read-eval. Throws
  ex-info on syntax error, empty input, or multiple top-level forms."
  [source]
  (let [text (str/trim (str source))]
    (when (str/blank? text)
      (throw (ex-info "source must contain one Clojure definition form" {:error :empty-source})))
    (let [forms (try (read-all-forms text)
                     (catch Exception e
                       (throw (ex-info (str "source failed to read: " (ex-message e))
                                       {:error :read-error} e))))]
      (when (not= 1 (count forms))
        (throw (ex-info (str "expected exactly one top-level form, got " (count forms))
                        {:error :multiple-forms :count (count forms)})))
      (first forms))))

(defn- form-spec
  [form]
  (when-not (and (seq? form) (symbol? (first form)) (definition-heads (first form)))
    (throw (ex-info (str "unsupported definition form; expected one of " (sort definition-heads))
                    {:error :unsupported-head :head (when (seq? form) (first form))})))
  (let [head (first form)
        nm (second form)]
    (when-not (symbol? nm)
      (throw (ex-info (str head " requires a symbol name, got " (pr-str nm))
                      {:error :invalid-name :head head :name nm})))
    (if (= 'defmethod head)
      (do (when (< (count form) 4)
            (throw (ex-info "defmethod requires a dispatch value and body" {:error :invalid-defmethod})))
          {:head head :name nm :dispatch-val (nth form 2)})
      {:head head :name nm :dispatch-val nil})))

(defn- walk-impure
  [form acc]
  (cond
    (and (seq? form) (seq form))
    (let [h (first form)]
      (cond
        ('#{fn fn* quote var} h) acc
        (impure-top-level-heads h) (conj acc (str "top-level call to " h))
        :else (reduce #(walk-impure %2 %1) acc form)))
    (coll? form) (reduce #(walk-impure %2 %1) acc form)
    :else acc))

(defn top-level-purity-warnings
  "Return a vector of warnings if FORM runs side-effecting calls at load time
  (inside a def/defonce value expression)."
  [form]
  (if (and (seq? form) ('#{def defonce} (first form)) (> (count form) 2))
    (vec (distinct (walk-impure (last form) [])))
    []))

(defn- loc-matches?
  [loc head nm dispatch-val]
  (when (= :list (z/tag loc))
    (when-let [c0 (z/down loc)]
      (let [h (try (z/sexpr c0) (catch Exception _ nil))]
        (when (and (symbol? h) (definition-heads h))
          (let [c1 (z/right c0)
                n (when c1 (try (z/sexpr c1) (catch Exception _ nil)))]
            (when (= nm n)
              (if (= 'defmethod head)
                (when (= 'defmethod h)
                  (let [c2 (when c1 (z/right c1))
                        dv (when c2 (try (z/sexpr c2) (catch Exception _ ::missing)))]
                    (= dv dispatch-val)))
                (not= 'defmethod h)))))))))

(defn- locate-top-level-loc
  [zloc head nm dispatch-val]
  (loop [loc zloc]
    (when loc
      (if (loc-matches? loc head nm dispatch-val)
        loc
        (recur (z/right loc))))))

(defn find-top-level-form
  "Locate the top-level definition of NAME (and DISPATCH-VAL for defmethod) in
  FILE-TEXT using rewrite-clj. Returns {:source :sha256 :head} or nil."
  [file-text head name-sym & [dispatch-val]]
  (when (and (string? file-text) (not (str/blank? file-text)))
    (when-let [loc (locate-top-level-loc (z/of-string file-text) head name-sym dispatch-val)]
      (let [src (z/string loc)
            h (z/sexpr (z/down loc))]
        {:source src :sha256 (sha256-short src) :head h}))))

(defn patch-source-text
  "Pure structural patch of FILE-TEXT for one top-level definition. Replaces the
  existing form when found (enforcing :shadow-sha256 unless :force is true) or
  appends at the end when new. Returns {:action :text :before :after}."
  [file-text {:keys [head name dispatch-val source shadow-sha256 force]}]
  (let [clean-src (str/trim (str source))
        z0 (z/of-string file-text)
        loc (locate-top-level-loc z0 head name dispatch-val)]
    (if loc
      (let [before (z/string loc)
            actual-sha (sha256-short before)]
        (when (and shadow-sha256 (not force) (not= shadow-sha256 actual-sha))
          (throw (ex-info (str "tracked definition of " name " changed since define! (expected " shadow-sha256 ", found " actual-sha "); re-inspect or pass :force true")
                          {:error :stale-shadow :name name :expected shadow-sha256 :actual actual-sha})))
        (let [replacement (z/node (z/of-string clean-src))
              patched (z/root-string (z/replace loc replacement))]
          {:action :replaced :text patched :before before :after clean-src}))
      (do (when (and shadow-sha256 (not force))
            (throw (ex-info (str "tracked definition of " name " disappeared since define! (expected " shadow-sha256 "); re-inspect or pass :force true")
                            {:error :stale-shadow :name name :expected shadow-sha256 :actual nil})))
          {:action :appended
           :text (str (str/trimr file-text) "\n\n" clean-src "\n")
           :before nil
           :after clean-src}))))

(defn unified-diff
  "Compact readable diff between BEFORE (nil for new) and AFTER for LABEL."
  [label before after]
  (let [a (if before (str/split-lines before) [])
        b (str/split-lines (str after))]
    (str "--- a/" label "\n+++ b/" label "\n"
         (str/join "\n" (concat (map #(str "-" %) a) (map #(str "+" %) b))))))

(defn- log-event!
  [log-path event]
  (let [path (or log-path (default-log-path))
        entry (cond-> (merge {:at (now-iso)} event)
                (sysenv/getenv "VARV_CONVERSATION") (assoc :conversation (sysenv/getenv "VARV_CONVERSATION"))
                (sysenv/getenv "VARV_WORKER") (assoc :worker (sysenv/getenv "VARV_WORKER")))]
    (try
      (fs/create-dirs (fs/parent path))
      (spit path (str (json/generate-string entry) "\n") :append true)
      (catch Throwable _ nil))
    (try (facts/mirror-self-event! entry) (catch Throwable _ nil))
    entry))

(defn read-events
  "Read all valid telemetry records from LOG-PATH (defaulting to default-log-path)."
  ([] (read-events (default-log-path)))
  ([log-path]
   (if-not (and log-path (fs/exists? log-path))
     []
     (->> (str/split-lines (slurp (str log-path)))
          (remove str/blank?)
          (keep #(try (json/parse-string % true) (catch Exception _ nil)))
          vec))))

(defn recent-events
  "Recent telemetry events from LOG-PATH (filtered by optional :since-ms and :limit)."
  ([] (recent-events {}))
  ([{:keys [log-path since-ms limit]}]
   (let [evts (read-events (or log-path (default-log-path)))
         evts (if since-ms
                (filterv (fn [{:keys [at]}]
                           (try (>= (.toEpochMilli (java.time.Instant/parse (str at))) (long since-ms))
                                (catch Exception _ true)))
                         evts)
                evts)]
     (if (and limit (> (count evts) limit))
       (vec (take-last limit evts))
       evts))))

(defn- resolve-target
  [target form-name]
  (when-not (symbol? target)
    (throw (ex-info (str "target must be a symbol (e.g. 'varv.tools/clip or 'varv.tools), got " (pr-str target))
                    {:error :invalid-target :target target})))
  (let [ns-part (namespace target)
        sym-part (symbol (name target))]
    (if ns-part
      (do (when (not= sym-part form-name)
            (throw (ex-info (str "target symbol " target " does not match definition name " form-name)
                            {:error :name-mismatch :target target :form-name form-name})))
          [(symbol ns-part) sym-part])
      [sym-part form-name])))

(defn- target-key
  [ns-sym head nm dispatch-val]
  (if (= 'defmethod head)
    [ns-sym nm :method dispatch-val]
    [ns-sym nm]))

(defn- capture-undo
  [target-ns head nm dispatch-val]
  (if (= 'defmethod head)
    (let [mv (ns-resolve target-ns nm)]
      (when-not (and mv (bound? mv))
        (throw (ex-info (str "defmulti " (ns-name target-ns) "/" nm " is not defined")
                        {:error :missing-defmulti :ns (ns-name target-ns) :name nm})))
      (let [mf @mv
            had? (contains? (methods mf) dispatch-val)
            prev-fn (when had? (get-method mf dispatch-val))]
        (fn []
          (if had?
            (.addMethod mf dispatch-val prev-fn)
            (remove-method mf dispatch-val)))))
    (let [existing (get (ns-interns target-ns) nm)]
      (if-not existing
        (fn [] (ns-unmap target-ns nm))
        (let [was-bound? (bound? existing)
              prev-val (when was-bound? @existing)
              prev-meta (meta existing)]
          (fn []
            (if was-bound?
              (do (alter-var-root existing (constantly prev-val))
                  (reset-meta! existing prev-meta))
              (do (ns-unmap target-ns nm)
                  (let [v (intern target-ns nm)]
                    (reset-meta! v prev-meta))))))))))

(defn- eval-in-ns!
  [target-ns form]
  (binding [*ns* target-ns]
    (eval form)))

(defn inspect
  "Inspect live var metadata, tracked source form (with shadow hash), and any
  active session mutations for SYM (e.g. 'varv.tools/clip)."
  ([sym] (inspect sym {}))
  ([sym {:keys [root]}]
   (let [ns-sym (if (namespace sym) (symbol (namespace sym)) (ns-name *ns*))
         nm (symbol (name sym))
         ns-obj (find-ns ns-sym)
         v (when ns-obj (get (ns-interns ns-obj) nm))
         m (when v (meta v))
         src-file (find-source-file (or root varv-root) ns-sym)
         tracked (when src-file (find-top-level-form (slurp src-file) nil nm))
         active (filterv #(and (= ns-sym (:ns %)) (= nm (:name %)))
                         (vals (:by-id @state)))]
     {:symbol (str ns-sym "/" nm)
      :ns ns-sym
      :name nm
      :ns-loaded? (boolean ns-obj)
      :defined? (boolean v)
      :bound? (boolean (and v (bound? v)))
      :private? (boolean (:private m))
      :macro? (boolean (:macro m))
      :arglists (:arglists m)
      :doc (:doc m)
      :source-file src-file
      :tracked-source (:source tracked)
      :tracked-sha256 (:sha256 tracked)
      :active-mutations (mapv #(select-keys % [:id :head :vent :reason :promoted?]) active)})))

(defn define!
  "Install one complete definition form SOURCE into TARGET ('ns/sym or 'ns) in
  the running REPL with exact undo tracking. Rolls back immediately if eval
  throws. Never writes to disk."
  ([target source] (define! target source {}))
  ([target source {:keys [vent reason root log-path]}]
   (let [form (parse-single-form source)
         {:keys [head name dispatch-val]} (form-spec form)
         [ns-sym nm] (resolve-target target name)
         _ (when (protected-namespaces ns-sym)
             (throw (ex-info (str "refusing to mutate protected namespace " ns-sym)
                             {:error :protected-namespace :ns ns-sym})))
         target-ns (or (find-ns ns-sym)
                       (throw (ex-info (str "namespace " ns-sym " is not loaded")
                                       {:error :namespace-not-loaded :ns ns-sym})))
         tkey (target-key ns-sym head nm dispatch-val)
         purity (top-level-purity-warnings form)
         src-file (find-source-file (or root varv-root) ns-sym)
         tracked (when src-file (find-top-level-form (slurp src-file) head nm dispatch-val))
         clean-src (str/trim (str source))]
     (locking state-lock
       (let [first-on-target? (empty? (get-in @state [:stacks tkey]))
             rollback-fn (capture-undo target-ns head nm dispatch-val)
             prev-baseline (get-in @state [:baselines tkey])]
         (try
           (eval-in-ns! target-ns form)
           (catch Throwable t
             (try (rollback-fn) (catch Throwable _ nil))
             (throw t)))
         (let [next-n (inc (:seq @state))
               id (str "m" next-n)
               baseline (if first-on-target?
                          {:undo-fn rollback-fn
                           :shadow-sha256 (:sha256 tracked)
                           :tracked-source (:source tracked)
                           :source-file src-file}
                          prev-baseline)
               rec {:id id
                    :tkey tkey
                    :ns ns-sym
                    :name nm
                    :symbol (str ns-sym "/" nm)
                    :head head
                    :dispatch-val dispatch-val
                    :source clean-src
                    :form form
                    :shadow-sha256 (:shadow-sha256 baseline)
                    :tracked-source (:tracked-source baseline)
                    :source-file (:source-file baseline)
                    :purity-warnings purity
                    :vent vent
                    :reason reason
                    :defined-at (now-iso)
                    :exercises []
                    :promoted? false}]
           (swap! state (fn [s]
                          (-> s
                              (assoc :seq next-n)
                              (update :order conj id)
                              (assoc-in [:by-id id] rec)
                              (assoc-in [:baselines tkey] baseline)
                              (update-in [:stacks tkey] (fnil conj []) id))))
           (log-event! log-path (cond-> {:event "define"
                                         :id id
                                         :symbol (:symbol rec)
                                         :ns (str ns-sym)
                                         :name (str nm)
                                         :head (str head)
                                         :shadow_sha256 (:shadow-sha256 rec)
                                         :purity_warnings (count purity)}
                                  vent (assoc :vent (str vent))
                                  reason (assoc :reason (str reason))))
           (cond-> {:id id
                    :symbol (:symbol rec)
                    :head head
                    :shadowed? (boolean (:shadow-sha256 rec))
                    :shadow-sha256 (:shadow-sha256 rec)}
             (seq purity) (assoc :purity-warnings purity)
             vent (assoc :vent vent))))))))

(defn- bound-str [x n]
  (let [s (str x)]
    (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn exercise!
  "Run a focused probe (Clojure source string or 0-arg fn) against the live
  state, attach pass/fail evidence to MUTATION (defaulting to the latest active
  mutation, or nil when none is active), and log it."
  ([probe] (exercise! probe {}))
  ([probe {:keys [mutation vent log-path]}]
   (let [mid (or mutation (peek (:order @state)))
         rec (when mid (get-in @state [:by-id mid]))
         _ (when (and mutation (nil? rec))
             (throw (ex-info (str "no active mutation named " mutation) {:error :unknown-mutation :id mutation})))
         start (System/nanoTime)
         out-w (StringWriter.)
         err-w (StringWriter.)
         res (try
               (let [v (binding [*out* out-w *err* err-w]
                         (if (fn? probe)
                           (probe)
                           (let [forms (read-all-forms (str probe))]
                             (reduce (fn [_ f] (eval f)) nil forms))))]
                 {:passed? true :value (bound-str (pr-str v) 1000)})
               (catch Throwable t
                 {:passed? false :error (bound-str (or (ex-message t) (str t)) 1000)}))
         ms (quot (- (System/nanoTime) start) 1000000)
         ex-rec (merge res
                       {:at (now-iso)
                        :mutation mid
                        :probe (if (fn? probe) "<fn>" (bound-str (str probe) 1000))
                        :out (bound-str (str out-w) 1000)
                        :err (bound-str (str err-w) 1000)
                        :ms ms})]
     (when mid
       (locking state-lock
         (when (get-in @state [:by-id mid])
           (swap! state update-in [:by-id mid :exercises] conj ex-rec))))
     (log-event! log-path (cond-> {:event "exercise"
                                   :id mid
                                   :symbol (:symbol rec)
                                   :passed (:passed? ex-rec)
                                   :ms ms}
                            (or vent (:vent rec)) (assoc :vent (str (or vent (:vent rec))))
                            (:error ex-rec) (assoc :error (:error ex-rec))))
     ex-rec)))

(defn diff
  "Return active exploratory mutations (all, or just ID) with tracked vs
  proposed diffs and exercise summaries."
  ([] (diff nil))
  ([id]
   (let [{:keys [order by-id]} @state
         ids (if id
               (if (contains? by-id id) [id]
                   (throw (ex-info (str "no active mutation named " id) {:error :unknown-mutation :id id})))
               order)]
     (mapv (fn [mid]
             (let [{:keys [symbol head vent reason tracked-source source shadow-sha256 exercises purity-warnings promoted?]} (by-id mid)]
               {:id mid
                :symbol symbol
                :head head
                :vent vent
                :reason reason
                :shadow-sha256 shadow-sha256
                :promoted? promoted?
                :purity-warnings purity-warnings
                :exercises {:total (count exercises)
                            :passed (count (filter :passed? exercises))
                            :failed (count (remove :passed? exercises))}
                :diff (unified-diff symbol tracked-source source)}))
           ids))))

(defn- discard-one!
  [id log-path]
  (let [rec (get-in @state [:by-id id])]
    (when-not rec
      (throw (ex-info (str "no active mutation named " id) {:error :unknown-mutation :id id})))
    (let [{:keys [tkey ns]} rec
          {:keys [undo-fn]} (get-in @state [:baselines tkey])
          remaining (vec (remove #{id} (get-in @state [:stacks tkey])))
          target-ns (find-ns ns)]
      (undo-fn)
      (doseq [rid remaining
              :let [r (get-in @state [:by-id rid])]]
        (eval-in-ns! target-ns (:form r)))
      (swap! state (fn [s]
                     (let [s (-> s
                                 (update :order #(vec (remove #{id} %)))
                                 (update :by-id dissoc id))]
                       (if (seq remaining)
                         (assoc-in s [:stacks tkey] remaining)
                         (-> s
                             (update :stacks dissoc tkey)
                             (update :baselines dissoc tkey))))))
      (log-event! log-path (cond-> {:event "discard"
                                    :id id
                                    :symbol (:symbol rec)
                                    :ns (str (:ns rec))
                                    :name (str (:name rec))}
                             (:vent rec) (assoc :vent (str (:vent rec)))))
      {:discarded id :symbol (:symbol rec) :remaining-on-symbol (count remaining)})))

(defn discard!
  "Undo one active mutation by ID, :all active mutations (in reverse order), or
  the most recent active mutation when called with no ID. Restores baseline and
  replays remaining mutations on the same target so out-of-order discard is exact."
  ([] (discard! nil {}))
  ([id-or-opts]
   (if (map? id-or-opts)
     (discard! (:id id-or-opts) id-or-opts)
     (discard! id-or-opts {})))
  ([id {:keys [log-path]}]
   (locking state-lock
     (cond
       (= :all id)
       (let [ids (vec (rseq (:order @state)))]
         (mapv #(discard-one! % log-path) ids))

       (nil? id)
       (if-let [last-id (peek (:order @state))]
         (discard-one! last-id log-path)
         (throw (ex-info "no active mutation to discard" {:error :nothing-to-discard})))

       :else
       (discard-one! id log-path)))))

(defn reset-session!
  "Discard every active session mutation and reset the in-memory sequence."
  ([] (reset-session! {}))
  ([opts]
   (locking state-lock
     (when (seq (:order @state))
       (discard! :all opts))
     (reset! state {:seq 0 :order [] :by-id {} :baselines {} :stacks {}}))
   :ok))

(defn- resolve-varv-dir
  [root]
  (let [r (or root varv-root)]
    (cond (fs/regular-file? (fs/path r "bb.edn")) (str r)
          (fs/regular-file? (fs/path r "projects" "varv" "bb.edn")) (str (fs/path r "projects" "varv"))
          :else (str r))))

(defn- base-classpath
  [vdir]
  (let [cfg (fs/path vdir "bb.edn")
        paths (when (fs/regular-file? cfg)
                (:paths (edn/read-string (slurp (str cfg)))))]
    (mapv #(str (fs/normalize (fs/path vdir %))) (or (seq paths) ["src"]))))

(defn parinfer-check
  "Check that TEXT is parinfer-stable using parinfer-rust (if installed).
  Returns {:ok? true} or {:ok? false :reason ...}."
  [text]
  (if-not (fs/which "parinfer-rust")
    {:ok? true :skipped? true}
    (let [run (fn [mode]
                (apply p/shell {:in text :out :string :err :string :continue true}
                       "parinfer-rust" "-m" mode parinfer-flags))
          p1 (run "paren")
          p2 (when (zero? (:exit p1)) (run "indent"))]
      (cond
        (not (zero? (:exit p1))) {:ok? false :reason (str/trim (str (:err p1) (:out p1)))}
        (not= text (:out p1)) {:ok? false :reason "paren mode would reindent it"}
        (not (zero? (:exit p2))) {:ok? false :reason (str/trim (str (:err p2) (:out p2)))}
        (not= text (:out p2)) {:ok? false :reason "indent mode would move its parens"}
        :else {:ok? true}))))

(defn probe!
  "Run a clean-process snabb probe with FBB_NO_NS_IMAGE=1. Accepts either:
  - {:id \"m1\" ...} (or nil for all active mutations) to probe active definitions, OR
  - {:ns 'varv.tools :rel-path \"src/varv/tools.clj\" :patched-text \"...\" ...}
    to probe a patched file in a temporary classpath overlay.
  Optional :check-expr runs inside the clean process after loading."
  ([] (probe! {}))
  ([{:keys [id ns rel-path patched-text check-expr root log-path timeout-ms]
     :or {timeout-ms 15000}}]
   (let [vdir (resolve-varv-dir root)
         tmp (str (fs/create-temp-dir {:prefix "varv-self-probe-"}))
         start (System/nanoTime)]
     (try
       (let [snabb-bin (or (some-> (fs/which "snabb") str) "snabb")
             cp (str/join ":" (cons tmp (base-classpath vdir)))
             [script sym-label mut-id vent]
             (if patched-text
               (let [dst (fs/path tmp (str/replace-first (str rel-path) #"^src/" ""))]
                 (fs/create-dirs (fs/parent dst))
                 (spit (str dst) patched-text)
                 [(str "(require '" ns ")\n"
                       (when check-expr (str check-expr "\n"))
                       "(println :varv-self-probe-ok)")
                  (str ns) id nil])
               (let [recs (if id
                            [(or (get-in @state [:by-id id])
                                 (throw (ex-info (str "no active mutation named " id) {:error :unknown-mutation :id id})))]
                            (mapv (:by-id @state) (:order @state)))
                     _ (when (empty? recs)
                         (throw (ex-info "no active mutations to probe" {:error :no-mutations})))
                     nss (distinct (map :ns recs))
                     body (str/join "\n"
                                    (concat (map #(str "(require '" % ")") nss)
                                            (for [{:keys [ns source]} recs]
                                              (str "(binding [*ns* (find-ns '" ns ")] (eval (read-string " (pr-str source) ")))"))
                                            (when check-expr [check-expr])
                                            ["(println :varv-self-probe-ok)"]))]
                 [body (str/join "," (distinct (map :symbol recs))) (or id (:id (last recs))) (:vent (last recs))]))
             proc (p/process {:out :string :err :string
                              :extra-env {"FBB_NO_NS_IMAGE" "1" "VIRKE_FACTS_DISABLE" "1"}}
                             snabb-bin "-cp" cp "-e" script)
             done (deref proc timeout-ms ::timeout)
             ms (quot (- (System/nanoTime) start) 1000000)
             res (if (= ::timeout done)
                   (do (p/destroy-tree proc)
                       {:ok? false :timeout? true :exit -1 :ms ms :out "" :err (str "probe timed out after " timeout-ms " ms")})
                   (let [{:keys [exit out err]} done]
                     {:ok? (and (zero? exit) (str/includes? (str out) ":varv-self-probe-ok"))
                      :exit exit :ms ms :out (bound-str out 2000) :err (bound-str err 2000)}))]
         (log-event! log-path (cond-> {:event "probe"
                                       :id mut-id
                                       :symbol sym-label
                                       :ok (:ok? res)
                                       :ms ms}
                                vent (assoc :vent (str vent))
                                (not (:ok? res)) (assoc :error (or (not-empty (str/trim (:err res)))
                                                                   (str "exit " (:exit res))))))
         res)
       (finally (fs/delete-tree tmp))))))

(defn promote!
  "Promote active mutation ID directly into REPO (defaulting to current working
  directory if it holds the target source file). Enforces:
  1. No load-time purity warnings (unless :force true).
  2. Shadow-hash freshness against the target file (unless :force true).
  3. Full file readability & parinfer stability (unless :parinfer? false).
  4. Clean-process snabb probe pass (unless :probe? false).
  Pass :dry-run true to preview diff and verification without writing."
  ([id] (promote! id {}))
  ([id {:keys [repo dry-run force check-expr parinfer? probe? log-path]
        :or {parinfer? true probe? true}}]
   (let [rec (or (get-in @state [:by-id id])
                 (throw (ex-info (str "no active mutation named " id) {:error :unknown-mutation :id id})))
         _ (when (and (seq (:purity-warnings rec)) (not force))
             (throw (ex-info (str "refusing to promote impure top-level definition: "
                                  (str/join "; " (:purity-warnings rec)))
                             {:error :impure-definition :warnings (:purity-warnings rec)})))
         repo-root (str (or repo (fs/cwd)))
         target-path (or (find-source-file repo-root (:ns rec))
                         (throw (ex-info (str "source file for " (:ns rec) " not found under " repo-root)
                                         {:error :source-not-found :ns (:ns rec) :repo repo-root})))
         before-text (slurp target-path)
         {:keys [action text before after]}
         (patch-source-text before-text {:head (:head rec)
                                         :name (:name rec)
                                         :dispatch-val (:dispatch-val rec)
                                         :source (:source rec)
                                         :shadow-sha256 (:shadow-sha256 rec)
                                         :force force})
         _ (try (read-all-forms text)
                (catch Exception e
                  (throw (ex-info (str "patched file failed to read: " (ex-message e))
                                  {:error :patched-read-error :path target-path} e))))
         pi (when parinfer? (parinfer-check text))
         _ (when (and pi (not (:ok? pi)))
             (throw (ex-info (str "patched file is not parinfer-stable: " (:reason pi))
                             {:error :parinfer-unstable :path target-path :reason (:reason pi)})))
         rel-path (ns->rel-path (:ns rec))
         probe-res (when probe?
                     (probe! {:id id
                              :ns (:ns rec)
                              :rel-path rel-path
                              :patched-text text
                              :check-expr check-expr
                              :root repo-root
                              :log-path log-path}))
         _ (when (and probe-res (not (:ok? probe-res)))
             (throw (ex-info (str "clean-process snabb probe failed: " (or (not-empty (:err probe-res)) (:out probe-res)))
                             {:error :probe-failed :probe probe-res})))
         d (unified-diff (str (fs/relativize repo-root target-path)) before after)]
     (when-not dry-run
       (let [tmp (str target-path ".self.tmp")]
         (spit tmp text)
         (fs/move tmp target-path {:replace-existing true :atomic-move true}))
       (locking state-lock
         (when (get-in @state [:by-id id])
           (swap! state assoc-in [:by-id id :promoted?] true)))
       (log-event! log-path (cond-> {:event "promote"
                                     :id id
                                     :symbol (:symbol rec)
                                     :ns (str (:ns rec))
                                     :name (str (:name rec))
                                     :action (name action)
                                     :path target-path
                                     :probe_ms (:ms probe-res)}
                              (:vent rec) (assoc :vent (str (:vent rec))))))
     {:ok? true
      :id id
      :dry-run? (boolean dry-run)
      :action action
      :path target-path
      :diff d
      :parinfer pi
      :probe probe-res})))
