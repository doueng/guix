;; guix-builder's status page (site/): build.clj compiles builder.malm to
;; wasm32 inside one index.html; that page, run by node as a browser would run
;; it, takes the builder's facts (status.json) and says what they mean. Each
;; fixture is a builder in one state; the page's verdicts must be malm's.
;; Needs MALM_ZIG (or zig) and node; without node the page is built, not read.
(ns malm.site-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(defn sh! [dir & cmd]
  (let [r (apply p/shell {:dir (str dir) :out :string :err :string :continue true} cmd)]
    (when-not (zero? (:exit r)) (throw (ex-info (str cmd " failed: " (:err r) (:out r)) r)))
    (:out r)))

(def calm
  "A builder with nothing to report."
  {:host "guix-builder" :now 1797500000 :uptime_s 864000 :cores 4 :load [0.2 0.4 0.5]
   :mem_mb {:total 7740 :available 6000} :store_mb {:free 41000 :size 76000}
   :services {"guix-daemon" true "guix-publish" true "tailscaled" true}
   :sessions {:offload 0 :prebuild 0 :other 1} :builders 0
   :recent [{:name "segel-0.1.0" :age_s 4000}]
   :prebuild {:state "ok" :rev "13a75068e81849880099b3deaf6fed2f63698578" :finished "2026-12-17T03:30:00Z"}
   :projects [{:name "segel" :commit "bef3ea63c03b" :log_age_s 4000 :named_in_error false}]})

(def fixtures
  "[name status lines-the-page-must-show]"
  [["calm" calm
    ["ok All good: the daemon is up, the store has room and the last prebuild passed."
     "Store ok 40.0 GB free of 74.2 GB"
     "Last prebuild ok passed at 13a75068e818 , 2026-12-17T03:30:00Z"
     "segel bef3ea63c03b built 67 min ago"]]
   ["working" (assoc calm :builders 2 :sessions {:offload 1 :prebuild 0 :other 1} :load [5.1 3.0 2.0]
                     :projects [{:name "segel" :commit "bef3ea63c03b" :log_age_s 30 :named_in_error false}])
    ["busy Working: builds are running."
     "Builds busy 2 running; daemon sessions: 1 offload from the laptop, 0 prebuild, 1 other"
     "Load busy 5.10 / 3.00 / 2.00 on 4 cores"
     "segel bef3ea63c03b building 30 s ago"]]
   ["failing" (assoc calm :store_mb {:free 20000 :size 76000}
                     :prebuild {:state "failed" :rev "13a75068e81849880099b3deaf6fed2f63698578"
                                :error "build of `/gnu/store/2vjc6b1xzzcpr5np3ay2fc20j07fslil-tern-0.1.0.drv' failed"}
                     :projects [{:name "tern" :commit "9d5877c16f0c" :log_age_s 30 :named_in_error true}
                                {:name "eko" :commit "f5e4747c7781" :log_age_s 3000 :named_in_error false}
                                {:name "snabb" :commit "485daf755cbf" :log_age_s -1 :named_in_error false}])
    ["attention Needs a look: the last prebuild failed or the store is filling up."
     "Store attention 19.5 GB free of 74.2 GB"
     "tern 9d5877c16f0c failed 30 s ago"
     "eko f5e4747c7781 built 50 min ago"
     "snabb 485daf755cbf not built here none"]]
   ["down" (assoc calm :services {"guix-daemon" false "guix-publish" true "tailscaled" true}
                  :prebuild {:state "running"})
    ["down Down: the build daemon is not running or the store is full."
     "Build daemon down guix-daemon is not running"
     "Last prebuild busy running"]]])

(def render-js
  "const fs = require('fs'), vm = require('vm');
const js = fs.readFileSync(process.argv[1], 'utf8').match(/<script>([\\s\\S]*)<\\/script>/)[1];
const status = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
const ctx = { TextDecoder, WebAssembly, Uint8Array, atob, status };
vm.createContext(ctx);
vm.runInContext(js + ';globalThis.out = builderPage(Uint8Array.from(atob(WASM), (c) => c.charCodeAt(0)), status);', ctx);
ctx.out.then((h) => process.stdout.write(h), (e) => { console.error(e); process.exit(1); });")

(defn text
  "The page's words, one table row or block per line."
  [html]
  (-> html
      (str/replace #"</(tr|p|h2|div)>" "\n")
      (str/replace #"<[^>]+>" " ")
      (str/replace #"[ \t]+" " ")
      str/split-lines
      (->> (map str/trim) (remove str/blank?) vec)))

(defn -main []
  (let [d (str (fs/create-temp-dir {:prefix "malm-site-test-"}))
        page (str d "/index.html")]
    (try
      (sh! root "snabb" "site/build.clj" "-o" page)
      (let [html (slurp page)
            node (some-> (fs/which "node") str)
            built (and (str/includes? html "WebAssembly.instantiate") (not (str/includes? html "__WASM_BASE64__")))
            fails (when node
                    (vec (for [[nm st want] fixtures
                               :let [f (str d "/" nm ".json")
                                     _ (spit f (json/generate-string st))
                                     lines (text (sh! d node "-e" render-js page f))
                                     missing (remove (set lines) want)]
                               :when (seq missing)]
                           [nm missing lines])))
            ok (and built (empty? fails))]
        (cond (not built) (println "FAIL site: the page holds no wasm")
              (seq fails) (doseq [[nm missing lines] fails]
                            (println "FAIL site:" nm "missing" (pr-str missing))
                            (run! println lines))
              node (println "site: the wasm page judges" (count fixtures) "builder states as builder.malm says")
              :else (println "site: page built; SKIPPED reading it (no node)"))
        ok)
      (finally (fs/delete-tree d)))))
