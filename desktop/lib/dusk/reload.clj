(ns dusk.reload
  "Reload what Dusk's bb runs, inside the running process (T245). make refresh
  (desktop/bin/stale) sends the changed repo paths over Dusk's IPC as

    (load-file \"REPO/desktop/lib/dusk/reload.clj\") (dusk.reload/reload! REPO PATHS)

  so even a bb that started before this file existed takes it. plan, which also
  tells make status whether a change reloads live, sorts the paths. This file
  loads nothing at the top, so desktop/lib/stale.clj can require it."
  (:require [clojure.string :as str]))

(def sources
  "Repo globs of every file Dusk's bb loads: its runtime, the shell config, and
  what desktop/lib/dusk/session.clj loads for the keyboard's app layer, the
  which-key panel and the launcher. leader.edn and remap.edn are not here:
  keyleader and keyway read them again (keyway on keyway reload), so a change to
  them needs no Dusk reload.
  desktop/build/dusk/session_test.bb checks this against what a bb really loads."
  ["desktop/build/dusk/runtime/**" "desktop/configs/dusk/**"
   "desktop/lib/dusk/**" "desktop/lib/hypr/**" "desktop/lib/keylog.clj" "desktop/lib/mux.clj"
   "desktop/build/rexmux/sidecar/rexmux/{registry,schema}.clj"
   "desktop/bin/{hyprkan,keyleader,keyguide,palette}"])

(def restart-only
  "Files a running bb cannot take: runtime.clj holds the main loop and the reader
  of the core's messages, which keep running the code they started with."
  #{"desktop/build/dusk/runtime/dusk/runtime.clj"})

(def ^:private ns-roots
  ["desktop/build/dusk/runtime/" "desktop/lib/" "desktop/build/rexmux/sidecar/"])

(defn file-ns
  "The namespace a repo PATH under one of the classpath roots holds, or nil."
  [path]
  (when (str/ends-with? path ".clj")
    (some (fn [root]
            (when (str/starts-with? path root)
              (-> (subs path (count root) (- (count path) 4))
                  (str/replace "/" ".") (str/replace "_" "-") symbol)))
          ns-roots)))

(defn plan
  "What the changed repo PATHS ask of a running Dusk bb:
  {:restart paths it cannot take live, :nss namespaces to reload, :scripts
  desktop/bin scripts to load again, :config shell config files}."
  [paths]
  (reduce (fn [m p]
            (cond (restart-only p) (update m :restart conj p)
                  (str/starts-with? p "desktop/configs/dusk/") (update m :config conj p)
                  (str/starts-with? p "desktop/bin/") (update m :scripts conj p)
                  (file-ns p) (update m :nss conj (file-ns p))
                  :else m))
          {:restart [] :nss [] :scripts [] :config []}
          (sort (distinct paths))))

(defn- requires
  "The namespaces the ns form at the top of the file at PATH requires."
  [path]
  (let [form (try (read-string (slurp path)) (catch Exception _ nil))]
    (set (for [clause (when (and (seq? form) (= 'ns (first form))) (rest form))
               :when (and (seq? clause) (= :require (first clause)))
               spec (rest clause)]
           (if (sequential? spec) (first spec) spec)))))

(defn order
  "NSS with each after the ones among them it requires; DEPS maps a namespace
  to the set it requires."
  [nss deps]
  (loop [out [] todo (set nss)]
    (if (empty? todo)
      out
      (let [ready (or (seq (sort (filter (fn [n] (not-any? #(and (todo %) (not= n %)) (deps n))) todo)))
                      (sort todo))]
        (recur (into out ready) (reduce disj todo ready))))))

(def ^:private script-order
  "palette loads keyleader, which loads keyguide: load a changed one before the
  ones that load it, so each sees the newest."
  ["keyguide" "keyleader" "hyprkan" "palette"])

(defn reload!
  "Take the changed repo PATHS of the checkout REPO into this running bb:
  namespaces it has loaded, then scripts, then the shell config. After
  dusk.session reloads, its Hyprland follower restarts on the new code without
  a moment unfollowed. Returns {:reloaded [what]}, or {:restart paths} and
  changes nothing when a path cannot reload live."
  [repo paths]
  (let [{:keys [restart nss scripts config]} (plan paths)
        at #(str repo "/" %)
        file-of (into {} (for [p paths :let [n (file-ns p)] :when n] [n (at p)]))]
    (if (seq restart)
      {:restart restart}
      (let [nss (order (filter find-ns nss) #(requires (file-of %)))
            name-of #(str/replace % #".*/" "")
            ;; One it has not loaded yet, it loads fresh when first used.
            scripts (sort-by #(.indexOf ^java.util.List script-order (name-of %))
                             (filter #(find-ns (symbol (name-of %))) scripts))]
        (doseq [n nss] (require n :reload))
        (doseq [s scripts] (load-file (at s)))
        (when (seq config)
          (let [load-config! @(resolve 'dusk.runtime/load-config!)
                path @@(resolve 'dusk.runtime/config-path)]
            (load-config! [path])))
        (when (some #{'dusk.session} nss)
          ((resolve 'dusk.session/restart-follower!)))
        {:reloaded (vec (concat (map str nss) scripts config))}))))
