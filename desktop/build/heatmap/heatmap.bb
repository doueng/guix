#!/usr/bin/env snabb
;; heatmap: a hotspot heatmap of a perf recording, as one self-contained HTML
;; page. Functions are ranked by self and total cycles; source lines are
;; coloured by the cycles sampled on them, per file, with a strip of the whole
;; file beside the hot regions. (T412, docs/zig-hotspots.html)
;;
;;   heatmap.bb [--title T] [--out heat.html] [--json heat.json] [--top N] [--comm C] [--fragment] perf.data
;;
;; --fragment writes the heatmap as a div to embed in another page.
;; --comm keeps the samples of the processes named C (perf's comm), such as
;; the compositor without its test clients.
;;
;; Record on a pinned P-core with frame pointers, as virke's profile step does:
;;   taskset -c 7 perf record -e apple_firestorm_pmu/cycles/u -F 4000 \
;;     --call-graph fp --user-callchains -o perf.data -- ./prog
;; perf and llvm-symbolizer must be on PATH (manifests/zig-perf.scm).
(ns heatmap
  (:require [babashka.process :as p]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- parse-block
  "One sample's lines -> {:period n :frames [{:ip :sym :dso}]}, leaf first."
  [lines]
  (let [[head & frames] lines
                     period (some->> head (re-find #"(\d+)\s*$") second parse-long)
                     fr (keep #(when-let [[_ ip sym dso] (re-find #"^\s*([0-9a-f]+) (.*?) \((.*)\)\s*$" %)]
                                 {:ip (Long/parseLong ip 16)
                                  :sym (if (= sym "[unknown]") (str "0x" ip) sym)
                                  :dso (if (str/starts-with? dso "[JIT]") "[JIT]" dso)})
                              frames)]
    (when (and period (seq fr)) {:period period :frames (vec fr)})))

(defn- blocks
  "Lines -> lazy seq of each sample's non-blank lines."
  [lines]
  (->> lines (partition-by str/blank?) (remove #(str/blank? (first %)))))

(defn parse-samples
  "perf script text -> samples, as parse-block gives them."
  [text]
  (keep parse-block (blocks (str/split-lines text))))

(defn- perf-script
  "perf script's samples of data, identical stacks summed by awk on the way
  (a long recording's text passes 1 GB): \"period<TAB>frame<US>frame...\" lines."
  [data comm]
  (:out (apply p/sh "sh" "-c"
               (str "perf script \"$@\" 2>/dev/null | awk 'BEGIN { RS = \"\"; FS = \"\\n\" }"
                    " { k = $2; for (i = 3; i <= NF; i++) k = k \"\\037\" $i; s[k] += $1 }"
                    " END { for (k in s) print s[k] \"\\t\" k }'")
               "_" "-i" data "-F" "period,ip,sym,dso" "--no-inline" (when comm ["--comms" comm]))))

(defn collapsed-samples
  "perf-script's lines -> samples, as parse-block gives them."
  [text]
  (keep (fn [l] (let [[period stack] (str/split l #"\t" 2)]
                  (when stack (parse-block (cons period (str/split stack #"\u001f"))))))
        (str/split-lines text)))

(defn- symbolize
  "ips in an ELF dso -> {ip [file line]} via llvm-symbolizer."
  [dso ips]
  (if (or (empty? ips) (not (fs/regular-file? dso)) (re-find #"\.so(\.|$)" dso))
    {}
    (let [ips (vec ips)
          out (:out (p/sh {:in (str/join "\n" (map #(str "0x" (Long/toHexString %)) ips))}
                          "llvm-symbolizer" (str "--obj=" dso) "--no-inlines"))
          recs (str/split (str/trim out) #"\n\n")]
      (into {} (keep (fn [[ip rec]]
                       (when-let [[_ f l] (re-find #"\n(.+):(\d+):\d+$" (str/trim rec))]
                         (when (and (not= f "??") (pos? (parse-long l))) [ip [f (parse-long l)]])))
                     (map vector ips recs))))))

(defn analyse
  "Samples -> {:total :funcs [{:sym :dso :self :total}] :lines {file {line cycles}}},
  in one pass, so a recording larger than memory streams through."
  [samples]
  (let [{:keys [total self incl leaf-ips]}
        (reduce (fn [acc {:keys [period frames]}]
                  (let [{:keys [sym dso ip]} (first frames)]
                    (-> acc
                        (update :total + period)
                        (update-in [:self [sym dso]] (fnil + 0) period)
                        (update :incl #(reduce (fn [m k] (update m k (fnil + 0) period)) % (distinct (map (juxt :sym :dso) frames))))
                        (update-in [:leaf-ips dso ip] (fnil + 0) period))))
                {:total 0 :self {} :incl {} :leaf-ips {}} samples)
        lines (reduce-kv (fn [acc dso ipc]
                           (let [where (symbolize dso (keys ipc))]
                             (reduce-kv (fn [a ip c] (if-let [[f l] (where ip)] (update-in a [f l] (fnil + 0) c) a))
                                        acc ipc)))
                         {} leaf-ips)]
    {:total total
     :funcs (->> incl
                 (map (fn [[[sym dso] t]] {:sym sym :dso (fs/file-name dso) :self (get self [sym dso] 0) :total t}))
                 (sort-by (juxt (comp - :self) (comp - :total)))
                 vec)
     :lines lines}))

;; HTML

(defn- esc [s] (-> (str s) (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))
(defn- pct [n total] (if (pos? total) (* 100.0 (/ n total)) 0.0))
(defn- fmt [x] (format "%.1f" (double x)))
(defn- heat
  "A background for a share of the hottest value: cold paper to hot red, sqrt-scaled."
  [frac]
  (if (<= frac 0) "transparent"
      (let [t (Math/sqrt (min 1.0 frac))]
        (format "hsla(%d,90%%,55%%,%.2f)" (int (- 50 (* 50 t))) (+ 0.12 (* 0.78 t))))))

(defn- short-file [f]
  (-> f (str/replace #"^/gnu/store/[^/]+/lib/zig/lib/" "zig:")
      (str/replace #"^.*/\.cache/zig/p/[^/]+/" "dep:")
      (str/replace #"^/home/[^/]+/" "~/")))

(defn- file-lines [f] (when (fs/readable? f) (str/split-lines (slurp f))))

(defn- regions
  "Hot lines -> merged [from to] windows of +-ctx lines, at most max-lines in total."
  [hot ctx]
  (->> (sort hot)
       (reduce (fn [acc l] (let [[a b] (peek acc)]
                             (if (and b (<= (- l ctx) (inc b))) (conj (pop acc) [a (+ l ctx)]) (conj acc [(max 1 (- l ctx)) (+ l ctx)]))))
               [])))

(defn- file-section [f lmap total hottest top-lines]
  (let [src (file-lines f)
        n (max (count src) (apply max (keys lmap)))
        fsum (reduce + (vals lmap))
        hot (->> lmap (sort-by (comp - val)) (take top-lines) (map key))
        strip-rows 120
        per (max 1 (long (Math/ceil (/ n strip-rows))))
        buckets (reduce-kv (fn [m l c] (update m (quot (dec l) per) (fnil + 0) c)) {} lmap)
        bmax (if (seq buckets) (apply max (vals buckets)) 1)]
    (str "<section class=file><h3>" (esc (short-file f)) " <span class=dim>" (fmt (pct fsum total)) "% of cycles</span></h3>"
         "<div class=fwrap><div class=strip title='the whole file, top to bottom'>"
         (str/join (for [b (range (min strip-rows (long (Math/ceil (/ n per)))))]
                     (str "<i style='background:" (heat (/ (get buckets b 0) bmax)) "' title='lines " (inc (* b per)) "-" (* (inc b) per) "'></i>")))
         "</div><table class=src>"
         (str/join
          (for [[a b] (regions hot 3)]
            (str "<tbody>"
                 (str/join (for [l (range a (inc (min b n)))
                                 :let [c (get lmap l 0)]]
                             (str "<tr style='background:" (heat (/ c hottest)) "'><td class=ln>" l "</td><td class=pc>"
                                  (when (pos? c) (fmt (pct c total))) "</td><td><code>" (esc (get src (dec l) "")) "</code></td></tr>")))
                 "</tbody><tbody class=gap><tr><td colspan=3>⋯</td></tr></tbody>")))
         "</table></div></section>")))

(def css "
.heatmap{font:14px/1.45 system-ui,sans-serif;color:#222}
.heatmap h2{font-size:1.25em;margin:1.2em 0 .3em}.heatmap h3{font-size:1em;margin:1em 0 .3em;font-family:ui-monospace,monospace}
.heatmap .dim{color:#555;font-weight:normal}
.heatmap table{border-collapse:collapse}.heatmap td,.heatmap th{padding:1px 8px;text-align:left;vertical-align:middle}
.heatmap .funcs td.n{text-align:right;font-variant-numeric:tabular-nums}
.heatmap .funcs td.sym{font-family:ui-monospace,monospace;font-size:13px;max-width:70ch;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.heatmap .bar{display:inline-block;height:9px;background:#d33;vertical-align:middle}
.heatmap .bar.t{background:#fff;border:1px solid #d33;box-sizing:border-box}
.heatmap .fwrap{display:flex;gap:10px;align-items:flex-start}
.heatmap .strip{display:flex;flex-direction:column;width:14px;border:1px solid #ccc;flex:none}
.heatmap .strip i{display:block;height:4px}
.heatmap .src{font-size:12px;width:100%}.heatmap .src code{white-space:pre;font-family:ui-monospace,monospace}
.heatmap .src .ln{color:#888;text-align:right;width:4em}.heatmap .src .pc{text-align:right;color:#000;min-width:3em}
.heatmap .gap td{color:#aaa}
")

(defn fragment
  "The heatmap as an HTML fragment (a div with its own style), for embedding."
  [{:keys [total funcs lines]} {:keys [title top top-files top-lines] :or {top-files 6 top-lines 12}}]
  (let [hottest (apply max 1 (mapcat vals (vals lines)))
        files (->> lines (sort-by (comp - #(reduce + (vals %)) val)) (take top-files))
        top (or top 30)
        fmax (apply max 1 (map :total funcs))]
    (str "<div class=heatmap><style>" css "</style>"
         (when title (str "<h2>" (esc title) "</h2>"))
         "<table class=funcs><tr><th>self %</th><th>total %</th><th>self ■ + callees □</th><th>function</th><th>object</th></tr>"
         (str/join (for [{:keys [sym dso self] ftotal :total} (take top funcs)]
                     (str "<tr style='background:" (heat (/ self (max 1 (:self (first funcs))))) "'><td class=n>" (fmt (pct self total)) "</td><td class=n>"
                          (fmt (pct ftotal total)) "</td><td><span class=bar style='width:" (int (* 220 (/ self fmax))) "px'></span><span class='bar t' style='width:"
                          (int (* 220 (/ (- ftotal self) fmax))) "px'></span></td><td class=sym title='" (esc sym) "'>" (esc sym) "</td><td class=dim>" (esc dso) "</td></tr>")))
         "</table>"
         (str/join (for [[f lmap] files] (file-section f lmap total hottest top-lines)))
         "</div>")))

(defn page [a {:keys [title] :as opts}]
  (str "<!doctype html><html><head><meta charset=utf-8><title>" (esc title) "</title></head><body style='margin:2em auto;max-width:1100px'>"
       (fragment a opts) "</body></html>"))

(defn summary
  "The hottest functions and lines, as data."
  [{:keys [total funcs lines]} n]
  {:total-cycles total
   :functions (vec (for [{:keys [sym dso self] ftotal :total} (take n funcs)]
                     {:sym sym :dso dso :self-pct (pct self total) :total-pct (pct ftotal total)}))
   :lines (->> (for [[f lm] lines [l c] lm] {:file (short-file f) :line l :pct (pct c total)})
               (sort-by (comp - :pct)) (take n) vec)})

(defn -main [& args]
  (let [[opts [data]] (loop [o {} [a b & more :as as] args]
                        (case a
                          "--title" (recur (assoc o :title b) more)
                          "--out" (recur (assoc o :out b) more)
                          "--json" (recur (assoc o :json b) more)
                          "--top" (recur (assoc o :top (parse-long b)) more)
                          "--comm" (recur (assoc o :comm b) more)
                          "--files" (recur (assoc o :top-files (parse-long b)) more)
                          "--fragment" (recur (assoc o :fragment true) (cons b more))
                          [o as]))]
    (when-not (and data (fs/exists? data))
      (binding [*out* *err*] (println "usage: heatmap.bb [--title T] [--out heat.html] [--json heat.json] [--top N] [--comm C] [--fragment] perf.data"))
      (System/exit 2))
    (let [a (analyse (collapsed-samples (perf-script data (:comm opts))))
            out (or (:out opts) (str (fs/strip-ext data) "-heatmap.html"))
          opts (update opts :title #(or % (str "Hotspots: " (fs/file-name data))))]
      (spit out (if (:fragment opts) (fragment a opts) (page a opts)))
      (when-let [j (:json opts)] (spit j (json/generate-string (summary a 40) {:pretty true})))
      (println out))))

(when (= *file* (System/getProperty "babashka.file")) (apply -main *command-line-args*))
