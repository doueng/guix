(ns updates.cli
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [builder]
            [cheshire.core :as json]
            [clojure.string :as str]
            [updates.apply :as ap]
            [updates.cache :as cache]
            [updates.check :as check]
            [updates.pins :as pins]
            [updates.version :as ver]))

(def source-order
  ["channel" "package" "override" "release" "vendored" "skills" "flatpak" "pi"])

(def valid-sources (set source-order))

(def source-aliases
  {"guix" "channel"
   "github" "package"
   "vendor" "package"
   "hand" "package"
   "latest" "override"
   "upstream" "vendored"})

(def opt-in-sources #{"release"})

(def rebuild-order
  ["make prebuild" "make pull" "make home" "make switch" "snabb desktop/stow-home"])

(defn warn! [& parts]
  (binding [*out* *err*]
    (println (apply str "updates: " parts))))

(defn make-context [repo & [opts]]
  (let [home (System/getProperty "user.home")
        guix (or (System/getenv "GUIX") (str home "/.config/guix/current/bin/guix"))
        builder-up (delay (ap/builder-reachable?))
        bflags (fn []
                 (if @builder-up
                   ["--max-jobs=0" (str "--substitute-urls=" builder/substitute-urls)]
                   (do (warn! "builder unreachable at " builder/publish "; building on the laptop") [])))
        pins-file (or (System/getenv "UPDATES_PINS") (str repo "/" pins/pins-filename))
        channels-file (or (System/getenv "UPDATES_CHANNELS") (str repo "/channels.scm"))]
    (merge {:repo repo
            :home home
            :guix guix
            :pins-file pins-file
            :channels-file channels-file
            :cache-file (or (System/getenv "UPDATES_CACHE") (cache/default-cache-file))
            :builder-up? (fn [] @builder-up)
            :builder-flags bflags
            :warn! warn!}
           opts)))

(defn normalize-selector [sel]
  (let [[src item] (str/split sel #"/" 2)
        canonical (get source-aliases src src)]
    (if item
      {:raw sel :source canonical :name item :explicit-item? true :aliased? (not= src canonical)}
      {:raw sel :source canonical :name nil :explicit-item? false :aliased? (not= src canonical)})))

(defn validate-selectors!
  "Validate source names (before inventory) and item names (after inventory).
  Throws ex-info with helpful message on any unknown source or item."
  [parsed-sels]
  (let [bad (remove #(valid-sources (:source %)) parsed-sels)]
    (when (seq bad)
      (throw (ex-info (str "unknown source: " (str/join ", " (map :raw bad))
                           " (valid sources: " (str/join ", " source-order) ")")
                      {:bad bad})))))

(defn validate-matched-items! [parsed-sels items]
  (let [present (set (map (juxt :source :name) items))
        missing (for [{:keys [source name raw]} parsed-sels
                      :when (and name (not (contains? present [source name])))]
                  raw)]
    (when (seq missing)
      (throw (ex-info (str "unknown item: " (str/join ", " missing)) {:missing missing})))))

(defn select-items [parsed-sels items]
  (if (empty? parsed-sels)
    items
    (filter (fn [{:keys [source name]}]
              (some (fn [sel]
                      (and (= source (:source sel))
                           (or (nil? (:name sel)) (= name (:name sel)))))
                    parsed-sels))
            items)))

(defn- package-then [{:keys [rebuild]}]
  (let [r (set rebuild)]
    (cond-> #{"make prebuild"}
      (r "home") (conj "make home")
      (r "system") (conj "make switch"))))

(defn- channel-inventory [{:keys [channels-file]}]
  (for [ch (pins/parse-channels (slurp channels-file))]
    (assoc ch
           :source "channel"
           :check {:type :git-head :url (:url ch) :branch (:branch ch)}
           :then #{"make prebuild" "make pull" "make home" "make switch"})))

(defn- package-inventory [pins-data]
  (for [p (:packages pins-data)]
    (assoc p
           :source "package"
           :current (if (= :git-head (get-in p [:check :type]))
                      (:commit p)
                      (:version p))
           :then (package-then p))))

(defn- override-inventory [pins-data]
  (for [o (:overrides pins-data)]
    (assoc o
           :source "override"
           :current (:version o)
           :check {:type :github-release :repo (:repo o) :prefix nil}
           :then #{"make prebuild" "make home" "make switch"})))

(defn- guix-introspection [{:keys [guix repo home cache-file]}]
  (let [key (cache/introspect-cache-key guix repo home)]
    (or (cache/read-introspect-cache cache-file key)
        (let [installed (check/installed-guix-packages guix home)
              info (check/introspect-guix-packages guix repo (map :name installed))
              data {:installed installed :info info}]
          (when (seq installed)
            (cache/write-introspect-cache! cache-file key data))
          data))))

(defn- release-inventory [{:keys [channels-file]} pins-data cache-data {:keys [installed info]}]
  (let [pin-names (into (set (map :name (:packages pins-data)))
                        (map :name (:overrides pins-data)))
        candidates (remove #(pin-names (:name %)) installed)
        channel-impact (apply merge (keep #(get-in cache-data [:latest ["channel" (:name %)] :impact])
                                          (pins/parse-channels (slurp channels-file))))]
    (sort-by :name
             (for [{:keys [name current]} candidates
                   :let [{:keys [custom? repo module var version]} (get info name)
                         bumped (get-in channel-impact [name :after])
                         eff-current (if (and bumped (not= bumped "removed")) bumped (or version current))]
                   :when (and (not custom?) repo)]
               {:source "release"
                :name name
                :via "guix"
                :current eff-current
                :repo repo
                :module module
                :var var
                :check {:type :github-release :repo repo :prefix nil}
                :then #{"make prebuild" "make home" "make switch"}}))))

(defn- vendored-inventory [pins-data]
  (for [v (:vendored pins-data)]
    (assoc v
           :source "vendored"
           :current (:commit v)
           :check {:type :git-tree :repo (:repo v) :path (:path v)}
           :then #{"snabb desktop/stow-home"})))

(defn- skills-inventory [{:keys [repo]}]
  (let [lock (str repo "/skills-lock.json")]
    (when (fs/exists? lock)
      (for [[skill {:keys [source sourceType skillPath computedHash]}]
            (sort-by key (:skills (json/parse-string (slurp lock) true)))
            :when (= sourceType "github")]
        {:source "skills"
         :name (clojure.core/name skill)
         :repo source
         :path (some-> (fs/parent skillPath) str)
         :current computedHash
         :check {:type :skill}}))))

(defn- pi-inventory [{:keys [repo]}]
  (let [settings (str repo "/desktop/pi/agent/settings.json")]
    (when (fs/exists? settings)
      (for [src (:packages (json/parse-string (slurp settings) true))
            :let [[_ pkg ver] (re-find #"^npm:(.+)@([^@]+)$" src)]
            :when pkg]
        {:source "pi"
         :name pkg
         :current ver
         :check {:type :npm :package pkg}}))))

(defn inventory [ctx parsed-sels cache-data]
  (let [wanted (if (empty? parsed-sels) valid-sources (set (map :source parsed-sels)))
        pins-data (pins/read-pins (:pins-file ctx))
        introspect* (delay (guix-introspection ctx))
        loaders {"channel" #(channel-inventory ctx)
                 "package" #(package-inventory pins-data)
                 "override" #(override-inventory pins-data)
                 "release" #(release-inventory ctx pins-data cache-data @introspect*)
                 "vendored" #(vendored-inventory pins-data)
                 "skills" #(skills-inventory ctx)
                 "flatpak" #(check/flatpak-installed)
                 "pi" #(pi-inventory ctx)}
        all-by-source (into {}
                            (check/map-bounded
                             4
                             (fn [src]
                               [src (try (vec ((get loaders src)))
                                         (catch Exception e
                                           [{:source src :name "?" :error (check/last-line (ex-message e))}]))])
                             (filter wanted source-order)))
        flat (vec (mapcat #(get all-by-source %) (filter wanted source-order)))
        selected (vec (select-items parsed-sels flat))]
    (validate-matched-items! parsed-sels flat)
    {:items selected
     :pins pins-data
     :guix-introspect (when (realized? introspect*) @introspect*)
     :all-names-by-source (into {}
                                (for [[src xs] all-by-source
                                      :when (not-any? :error xs)]
                                  [src (set (map :name xs))]))}))

(defn drop-pruned
  "Cached channel :prunable lists outlive `updates prune`; keep only overrides
  still in pins.lock."
  [pins-data items]
  (let [live (set (map :name (:overrides pins-data)))]
    (mapv (fn [item]
            (cond-> item
              (contains? item :prunable) (update :prunable #(filterv (comp live :name) %))))
          items)))

(defn merge-cached [cache-data items]
  (mapv (fn [{:keys [source name] :as item}]
          (let [cached (dissoc (get-in cache-data [:latest [source name]]) :current)
                merged (merge item cached)
                cl (check/changelog-of merged)]
            (cond-> merged cl (assoc :changelog cl))))
        items))

(defn refresh-items!
  "Check stale items using orthogonal checkers (batching all GitHub release
  checks across package/override/release into parallel two-pass GraphQL)."
  [ctx items pins-data & [{:keys [cache-data guix-introspect]}]]
  (check/reset-checkout-session!)
  (let [by-kind (group-by (fn [item]
                            (cond
                              (= "channel" (:source item)) :channel
                              (= "flatpak" (:source item)) :flatpak
                              (= :github-release (get-in item [:check :type])) :github-release
                              :else (or (get-in item [:check :type]) :unknown)))
                          (remove :error items))
        tasks (cond-> []
                (seq (:channel by-kind))
                (conj #(check/check-channels (assoc ctx
                                                    :pins-data pins-data
                                                    :cache-data cache-data
                                                    :guix-introspect guix-introspect)
                                             (:channel by-kind)))

                (seq (:github-release by-kind))
                (conj #(check/check-github-batch (:github-release by-kind)))

                (seq (:flatpak by-kind))
                (conj #(check/check-flatpak (:flatpak by-kind)))

                (seq (:git-head by-kind))
                (conj #(check/map-bounded 6 check/check-git-head (:git-head by-kind)))

                (seq (:git-tree by-kind))
                (conj #(check/map-bounded 4 (partial check/check-git-tree (:home ctx)) (:git-tree by-kind)))

                (seq (:npm by-kind))
                (conj #(check/map-bounded 6 check/check-npm (:npm by-kind)))

                (seq (:json-manifest by-kind))
                (conj #(check/map-bounded 4 check/check-json-manifest (:json-manifest by-kind)))

                (seq (:skill by-kind))
                (conj #(check/map-bounded 4 (partial check/check-skill (:home ctx)) (:skill by-kind))))]
    (vec (mapcat identity (check/map-bounded 4 #(%) tasks)))))

(defn resolve-latest! [ctx parsed-sels mode]
  (let [now (java.time.Instant/now)
        now-str (str now)
        cache-data (cache/read-cache (:cache-file ctx) (:warn! ctx))
        {:keys [items pins all-names-by-source guix-introspect]} (inventory ctx parsed-sels cache-data)
        {:keys [stale fresh reasons]} (case mode
                                        :all {:stale (vec (remove :error items)) :fresh [] :reasons (zipmap (distinct (map :source items)) (repeat #{"--refresh"}))}
                                        :none {:stale [] :fresh items :reasons {}}
                                        :stale (cache/partition-stale cache-data items now))
        kept-sources (remove (set (keys reasons)) (distinct (map :source (remove :error items))))
        oldest (first (sort (keep #(get-in cache-data [:refreshed %]) kept-sources)))]
    (when-not (:quiet? ctx)
      (when (seq stale)
        (warn! "refreshing "
               (str/join ", " (for [[s whys] (sort-by key reasons)]
                                (str s " (" (str/join "; " (sort whys)) ")")))
               "..."))
      (println (str (cond (empty? stale) "Latest versions cached"
                          (empty? fresh) "Latest versions refreshed just now"
                          :else (str "Refreshed " (count stale) " item(s); the rest cached"))
                    (when (and (seq kept-sources) oldest) (str " " (cache/age oldest now) " ago"))
                    (when (and (seq kept-sources) (nil? oldest)) ", never refreshed")
                    (when (seq kept-sources) " (updates --refresh looks again)")
                    ".")))
    (let [final-cache (if (seq stale)
                        (let [checked (refresh-items! ctx stale pins {:cache-data cache-data
                                                                      :guix-introspect guix-introspect})
                              updated (cache/merge-results cache-data checked now-str
                                                           {:prune-sources all-names-by-source
                                                            :valid-sources valid-sources})]
                          (cache/write-cache! (:cache-file ctx) updated)
                          updated)
                        cache-data)]
      {:items (drop-pruned pins (merge-cached final-cache items))
       :cache final-cache
       :pins pins})))

(defn outdated? [{:keys [current latest build latest-build commit latest-commit error]}]
  (and (not error)
       (boolean (or (and latest (not= current latest))
                    (and latest-build build (not= build latest-build))
                    (and latest-commit commit (not= commit latest-commit))))))

(defn display-current [{:keys [via current build]}]
  (str (when via (str via " "))
       (ver/short-rev current)
       (when build (str " (" build ")"))))

(defn display-latest [{:keys [latest latest-build latest-commit error] :as item}]
  (cond
    error "error"
    (nil? latest) "?"
    (outdated? item) (str (ver/short-rev latest)
                          (when (and latest-build (not= latest-build (:build item)))
                            (str " (" latest-build ")"))
                          (when (and latest-commit (= latest (:current item)) (not= latest-commit (:commit item)))
                            (str " (" (ver/short-rev latest-commit) ")")))
    :else "="))

(defn display-source [{:keys [source apply]}]
  (if (= :manual apply) (str source " [manual]") source))

(defn table-rows [items]
  (for [{:keys [name changelog error] :as item} items]
    [(display-source item)
     name
     (display-current item)
     (display-latest item)
     (or error (when (outdated? item) changelog) "")]))

(defn print-table [items]
  (let [rows (table-rows items)
        widths (apply map (fn [& cells] (apply max (map count cells)))
                      ["SOURCE" "NAME" "CURRENT" "LATEST" ""] rows)]
    (doseq [row (cons ["SOURCE" "NAME" "CURRENT" "LATEST" "CHANGELOG"] rows)]
      (println (str/trimr (str/join "  " (map #(format (str "%-" (max 1 %1) "s") %2) widths row)))))))

(defn print-channel-impact [items]
  (doseq [{:keys [source name impact prunable] :as item} items
          :when (and (= "channel" source) (outdated? item))]
    (if (contains? item :impact)
      (do
        (when (seq impact)
          (println (str "\nGuix package changes in channel/" name " (" (count impact) "):"))
          (doseq [[pkg {:keys [before after]}] (take 30 impact)]
            (println (str "  " pkg "  " before " -> " after)))
          (when (> (count impact) 30)
            (println (str "  ... and " (- (count impact) 30) " more"))))
        (when (seq prunable)
          (println (str "\nOverrides Guix has caught up to (run `updates prune`): "
                        (str/join ", " (map #(str (:name %) " (" (:override %) " <= " (:guix %) ")") prunable))))))
      (println (str "\nGuix package impact for channel/" name " not evaluated (run `updates refresh --impact channel`).")))))

(defn print-status [items]
  (let [shown (filter outdated? items)
        errored (filter :error items)
        unknown (filter #(and (nil? (:latest %)) (not (:error %))) items)]
    (when (seq shown) (print-table shown))
    (print-channel-impact shown)
    (doseq [[[source error] group] (group-by (juxt :source :error) errored)]
      (println (str "ERROR " source " (" (count group) " items): " error)))
    (println (str (count shown) " of " (count items) " have updates; "
                  (count unknown) " unknown"
                  (when (seq errored) (str ", " (count errored) " failed"))
                  "."
                  (when (seq shown) " Apply with: updates apply [SOURCE[/NAME] ...]")))
    (boolean (seq errored))))

(defn plan-apply [items parsed-sels]
  (let [explicit? (fn [{:keys [source name]}]
                    (some #(and (= source (:source %)) (= name (:name %))) parsed-sels))]
    (->> items
         (select-items parsed-sels)
         (filter (fn [item]
                   (and (outdated? item)
                        (or (explicit? item)
                            (and (not (opt-in-sources (:source item)))
                                 (not= :manual (:apply item))))))))))

(defn print-diff [items parsed-sels]
  (let [planned (vec (plan-apply items parsed-sels))
        manual (filter #(and (outdated? %) (= :manual (:apply %))) items)]
    (if (empty? planned)
      (println "Nothing would be applied.")
      (do
        (println (str "Would apply " (count planned) " update(s):"))
        (print-table planned)
        (print-channel-impact planned)
        (let [steps (set (mapcat :then planned))]
          (when (seq steps)
            (println "\nRebuild steps after apply:")
            (doseq [s rebuild-order :when (steps s)]
              (println (str "  " s)))))))
    (when (seq manual)
      (println (str "\nManual updates skipped unless named explicitly: "
                    (str/join ", " (map #(str (:source %) "/" (:name %)) manual)))))))

(defn run-apply! [ctx parsed-sels mode]
  (let [{:keys [items cache]} (resolve-latest! ctx parsed-sels mode)
        planned (vec (plan-apply items parsed-sels))
        opt-in-only? (and (empty? planned)
                          (seq (filter #(and (outdated? %) (opt-in-sources (:source %))) items)))]
    (cond
      (and (empty? planned) opt-in-only?)
      (do (println "Nothing to update (release is opt-in: pass explicit release/NAME selectors).")
          false)

      (empty? planned)
      (do (println "Nothing to update.")
          false)

      :else
      (let [groups (group-by :source planned)
            results
            (doall
             (for [src source-order
                   :let [group (get groups src)]
                   :when (seq group)]
               (do
                 (println (str "Updating " src ": " (str/join ", " (map :name group))))
                 (let [res (case src
                             "channel" (ap/apply-channels! ctx group)
                             "package" (ap/apply-each! (partial ap/apply-package! ctx) group (:warn! ctx))
                             "override" (ap/apply-each! (partial ap/apply-override! ctx) group (:warn! ctx))
                             "release" (ap/apply-each! (partial ap/apply-release! ctx) group (:warn! ctx))
                             "vendored" (ap/apply-each! (partial ap/apply-vendored! ctx) group (:warn! ctx))
                             "flatpak" (ap/apply-each! (partial ap/apply-flatpak! ctx) group (:warn! ctx))
                             "pi" (ap/apply-each! (partial ap/apply-pi! ctx) group (:warn! ctx))
                             "skills" (try (ap/apply-skills! ctx group)
                                           (catch Throwable e
                                             {:updated [] :failed (mapv #(hash-map :item % :error (ap/failure-msg e)) group)
                                              :skipped [] :conflicts []})))]
                   (assoc res :source src)))))
            all-updated (vec (mapcat :updated results))
            all-failed (vec (mapcat :failed results))
            steps (set (mapcat :then all-updated))
            _ (when (seq all-updated)
                (cache/write-cache! (:cache-file ctx)
                                    (cache/record-applied cache all-updated (str (java.time.Instant/now)))))
            prebuild (when (and (steps "make prebuild") (not (:no-prebuild? ctx)))
                       (ap/prebuild! ctx))]
        (when (seq steps)
          (println "Review the repository diff with jj diff, then run:")
          (doseq [step rebuild-order :when (and (steps step) (not= step "make prebuild"))]
            (println (str "  " step (when (and (= prebuild :skipped) (#{"make pull" "make home" "make switch"} step))
                                      " JOBS=1")))))
        (boolean (or (seq all-failed) (= prebuild :failed)))))))

(defn revision [repo]
  (let [jj #(apply p/shell {:dir repo :out :string :err :string :continue true} "jj" "--ignore-working-copy" %&)
        {:keys [exit out]} (jj "log" "--no-graph" "-r" "latest(::@ & files(root:\"desktop/bin/updates\"))"
                               "-T" "change_id.short(8) ++ \" \" ++ committer.timestamp().format(\"%Y-%m-%d\")")]
    (str "updates " (if (and (zero? exit) (seq (str/trim out))) (str/trim out) "(no jj revision)")
         " in " repo)))

(defn usage [exit-code]
  (println "usage: updates [status|list|refresh|diff|apply|prune] [FLAGS] [SOURCE[/NAME] ...]")
  (println (str "sources: " (str/join " " source-order)))
  (println "aliases: guix->channel  github|vendor|hand->package  latest->override  upstream->vendored")
  (println "flags:   --refresh  --cached  --impact  --dry-run  --edn  --json  --no-build  --no-prebuild  -h/--help")
  (println (str "Cache auto-refreshes stale items older than " cache/default-max-age-hours
                " h (UPDATES_MAX_AGE_HOURS) or after pins change; --cached is strictly offline; --impact runs guix time-machine for channel diffs."))
  (System/exit exit-code))

(def known-flags
  #{"--refresh" "--cached" "--impact" "--dry-run" "--edn" "--json" "--no-build" "--no-prebuild" "-h" "--help"})

(def known-commands #{"status" "list" "refresh" "diff" "apply" "prune"})

(defn parse-args [args]
  (let [flags (set (filter #(str/starts-with? % "-") args))
        pos (remove flags args)
        [command & raw-sels] pos
        command (or command "status")
        unknown-flags (remove known-flags flags)]
    (cond
      (or (flags "-h") (flags "--help")) {:help true}
      (seq unknown-flags) (throw (ex-info (str "unknown flag(s): " (str/join ", " unknown-flags)) {:usage true}))
      (and (flags "--refresh") (flags "--cached")) (throw (ex-info "cannot combine --refresh and --cached" {:usage true}))
      (and (flags "--edn") (flags "--json")) (throw (ex-info "cannot combine --edn and --json" {:usage true}))
      (not (known-commands command)) (throw (ex-info (str "unknown command: " command) {:usage true}))
      :else
      (let [parsed-sels (mapv normalize-selector raw-sels)]
        (validate-selectors! parsed-sels)
        {:command command
         :flags flags
         :selectors parsed-sels
         :mode (cond (or (flags "--refresh") (= command "refresh")) :all
                     (flags "--cached") :none
                     :else :stale)}))))

(defn- structured-output [items format-kind]
  (let [clean (mapv #(select-keys % [:source :name :current :latest :build :latest-build
                                     :changelog :apply :error :impact :prunable])
                    items)]
    (case format-kind
      :edn (prn {:items clean})
      :json (println (json/generate-string {:items clean} {:pretty true})))))

(defn -main [repo args]
  (let [{:keys [help command flags selectors mode]}
        (try (parse-args args)
             (catch Exception e
               (warn! (ex-message e))
               (if (:usage (ex-data e))
                 (usage 1)
                 (System/exit 1))))]
    (when help (usage 0))
    (let [structured (cond (flags "--edn") :edn (flags "--json") :json :else nil)
          ctx (make-context repo {:quiet? (boolean structured)
                                  :impact? (boolean (flags "--impact"))
                                  :no-build? (boolean (flags "--no-build"))
                                  :no-prebuild? (boolean (flags "--no-prebuild"))})]
      (when-not structured (println (revision repo)))
      (case command
        ("status" "refresh")
        (let [builder-fut (when (and (not structured) (not= mode :none))
                            (future (ap/read-builder-status)))
              {:keys [items]} (resolve-latest! ctx selectors mode)]
          (if structured
            (structured-output items structured)
            (let [has-errors (print-status items)
                  builder-err (when builder-fut
                                (let [st @builder-fut]
                                  (println (ap/format-builder-status st))
                                  (not (:ok? st))))]
              (when (or has-errors builder-err) (System/exit 1)))))

        "list"
        (let [{:keys [items]} (resolve-latest! ctx selectors mode)]
          (if structured
            (structured-output items structured)
            (print-table items)))

        "diff"
        (let [{:keys [items]} (resolve-latest! ctx selectors mode)]
          (if structured
            (structured-output (plan-apply items selectors) structured)
            (print-diff items selectors)))

        "apply"
        (if (flags "--dry-run")
          (let [{:keys [items]} (resolve-latest! ctx selectors mode)]
            (print-diff items selectors))
          (when (run-apply! ctx selectors mode)
            (System/exit 1)))

        "prune"
        (let [prunable (ap/prune-overrides! ctx {:dry-run? (boolean (flags "--dry-run"))})]
          (if (empty? prunable)
            (println "No overrides to prune (all overrides are ahead of Guix).")
            (do (println (str (if (flags "--dry-run") "Would prune " "Pruned ")
                              (count prunable) " override(s) from pins.lock:"))
                (doseq [{:keys [name override guix]} prunable]
                  (println (str "  " name " (" override " <= Guix " guix ")"))))))))))
