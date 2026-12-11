#!/usr/bin/env snabb
(ns keybindings-usage
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(load-file (str repo "/desktop/bin/keyleader"))
(require '[keylog])

(def k-seconds 0.28)
(def m-seconds 1.35)

(defn presses
  "Physical key presses in KEYS, such as 3 for \"Alt+Space w\"."
  [keys]
  (reduce + 0 (for [step (str/split (str/trim keys) #" +") :when (seq step)]
                (count (str/split step #"\+")))))

(defn klm-seconds [n] (+ m-seconds (* k-seconds n)))

(def leaders [["Cmd+Space" (constantly :desktop)]
              ["Alt+Space" (constantly :desktop)]
              ;; Doom and Neovim, which older usage rows record.
              ["Space" {"emacs" :doom "neovim" :nvim}]])

(defn leader-binding
  "[context keys] when ROW ran a leader binding by its keys, such as
  [:doom [\"w\" \"h\"]] for Emacs's Space w h."
  [row]
  (some (fn [[prefix context-of]]
          (when (str/starts-with? (:keys row) (str prefix " "))
            (let [ks (mapv #(get {"Space" "SPC"} % %) (str/split (subs (:keys row) (inc (count prefix))) #" "))
                  context (context-of (:program row))]
              (when (and context (not= ["SPC"] ks)) [context ks]))))
        leaders))

(defn read-rows
  "The current keylog rows in PATH (keylog/read-log) from SINCE until UNTIL,
  dates as YYYY-MM-DD, with the counts of older rows skipped and of
  unreadable lines."
  [path since until]
  (let [{:keys [rows old unreadable]} (keylog/read-log path)
        in? #(and (or (nil? since) (>= (compare (:time %) since) 0))
                  (or (nil? until) (neg? (compare (subs (:time %) 0 10) until))))]
    {:rows (filter in? rows) :old old :unreadable unreadable}))

(defn- mean [xs] (when (seq xs) (/ (reduce + xs) (double (count xs)))))

(defn- cost [actions]
  (let [ps (map (comp presses :keys) actions)]
    {:actions (count actions) :presses-per-action (mean ps) :klm-seconds (some-> (mean ps) klm-seconds)}))

(defn binding-uses
  "How often each leader.edn binding ran, by keys, per context."
  [rows]
  (frequencies (keep #(when (= "action" (:kind %)) (leader-binding %)) rows)))

(defn report
  "The usage report for ROWS against GRAMMAR, as data. TOP limits lists."
  [rows grammar {:keys [top] :or {top 15}}]
  (let [actions (filter #(= "action" (:kind %)) rows)
        uses (binding-uses rows)
        bindings (:bindings grammar)
        total #(reduce + 0 (for [[[_ ks] n] uses :when (= ks (:keys %))] n))
        logged-contexts (set (map first (keys uses)))
        singles (sort-by second (for [b bindings :when (= 1 (count (:keys b)))] [b (total b)]))
        [least least-uses] (first singles)]
    {:rows (count rows)
     :from (some-> (first rows) :time) :to (some-> (last rows) :time)
     :kinds (frequencies (map :kind rows))
     :cost (cost actions)
     :by-program (sort-by (comp - :actions)
                          (for [[p as] (group-by :program actions)] (assoc (cost as) :program p)))
     :costliest (take top (sort-by (comp - :total)
                                   (for [[[p k e] as] (group-by (juxt :program :keys :effect) actions)
                                         :let [n (count as)]]
                                     {:program p :keys k :effect e :count n :presses (presses k)
                                      :total (* n (presses k))})))
     :single-keys (for [[b n] singles] {:keys (:keys b) :label (:label b) :uses n})
     :promote (when least
                (take top (sort-by (comp - :uses)
                                   (for [b bindings :let [n (total b)]
                                         :when (and (< 1 (count (:keys b))) (> n least-uses))]
                                     {:keys (:keys b) :label (:label b) :uses n :nav (:nav b)}))))
     :least-single (when least {:keys (:keys least) :uses least-uses})
     :unused (into (sorted-map)
                   (for [ctx [:rex :desktop] :when (logged-contexts ctx)]
                     [ctx (vec (for [b (keyleader/in-context grammar ctx)
                                     :when (zero? (get uses [ctx (:keys b)] 0))]
                                 (:keys b)))]))
     :leaders (for [[program prefix] [["desktop" "Cmd+Space"] ["desktop" "Alt+Space"]]
                    :let [mine #(and (= program (:program %)) (= prefix (:keys %)))
                          under #(str/starts-with? (:keys %) prefix)
                          opens (count (filter #(and (= "leader" (:kind %)) (mine %)) rows))
                          cancels (count (filter #(and (= "cancel" (:kind %)) (under %)) rows))]
                    :when (pos? opens)]
                {:program program :keys prefix :opens opens
                 :actions (count (filter #(and (= "action" (:kind %)) (under %) (str/starts-with? (:keys %) (str prefix " "))) rows))
                 :cancels cancels
                 :cancel-rate (when (pos? opens) (/ cancels (double opens)))})
     :forwards (sort-by (comp - val) (frequencies (for [r rows :when (= "forward" (:kind r))]
                                                    [(:program r) (str/replace (:effect r) #"^Forwarded to " "")])))}))

(defn- fmt [x] (if (number? x) (format "%.2f" (double x)) "-"))
(defn- ks [keys] (str/join " " keys))

(defn render [{:keys [cost] :as r} {:keys [old unreadable]}]
  (str/join
   "\n"
   (concat
    [(str "Keybinding usage, " (:rows r) " rows from " (:from r) " to " (:to r))
     (str "Kinds " (pr-str (:kinds r))
          (when (pos? (or old 0)) (str "  older rows skipped " old))
          (when (pos? (or unreadable 0)) (str "  unreadable lines " unreadable)))
     ""
     (str "Weighted cost: " (fmt (:presses-per-action cost)) " presses per action, KLM estimate "
          (fmt (:klm-seconds cost)) " s, over " (:actions cost) " actions. Lower is better.")
     ""
     "By program            actions  presses  KLM s"]
    (for [p (:by-program r)]
      (format "  %-18s %8d %8s %6s" (:program p) (:actions p) (fmt (:presses-per-action p)) (fmt (:klm-seconds p))))
    ["" "Costliest bindings (uses x presses)"]
    (for [c (:costliest r)]
      (format "  %5d  %3d x %d  %-10s %-22s %s" (:total c) (:count c) (:presses c) (:program c) (:keys c) (:effect c)))
    ["" "One-key leader bindings, least used first"]
    (for [s (:single-keys r)] (format "  %4d  %-6s %s" (:uses s) (ks (:keys s)) (:label s)))
    ["" (str "Promotion candidates: longer leader bindings used more than the least used one-key binding"
              (when-let [l (:least-single r)] (str " (" (pr-str (ks (:keys l))) ", " (:uses l) " uses)")))]
    (if (seq (:promote r))
      (for [p (:promote r)]
        (format "  %4d  %-6s %s%s" (:uses p) (ks (:keys p)) (:label p)
                (if-let [d (:nav p)] (str ", also Ctrl+" ({"left" "h" "down" "j" "up" "k" "right" "l"} d)) "")))
      ["  none"])
    ["" "Leader bindings never used, per context with logged use"]
    (for [[ctx unused] (:unused r)] (str "  " (name ctx) ": " (if (seq unused) (str/join ", " (map ks unused)) "none")))
    ["" "Leader outcomes"]
    (for [l (:leaders r)]
      (format "  %-9s %-13s opened %d, acted %d, cancelled %d, cancel rate %s"
              (:program l) (:keys l) (:opens l) (:actions l) (:cancels l) (fmt (:cancel-rate l))))
    ["" (str "Keys forwarded: "
              (if (seq (:forwards r)) (str/join ", " (for [[[from to] n] (:forwards r)] (str from " to " to " " n))) "none"))
     ""])))

(defn main [args]
  (let [opts (into {} (map vec (partition 2 args)))
        path (get opts "--log" (keylog/path))
        grammar (keyleader/validate! (edn/read-string (slurp (get opts "--leader" (str repo "/desktop/configs/keybindings/leader.edn")))))
        {:keys [rows] :as read} (read-rows path (opts "--since") (opts "--until"))]
    (print (render (report rows grammar {:top (parse-long (get opts "--top" "15"))}) read))
    (flush)))

(when (= *file* (System/getProperty "babashka.file"))
  (main *command-line-args*))
