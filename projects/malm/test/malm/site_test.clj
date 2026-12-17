;; The builder's site (site/): snapshot.clj sorts a tree of projects'
;; modules into fresh, stale, unbuilt and broken; build.clj compiles
;; builder.malm with that snapshot to wasm32 inside one index.html; and that
;; page, run by node as a browser would run it, says what the tree holds.
;; Needs MALM_ZIG (or zig) and node; without node the page is built, not read.
(ns malm.site-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def root (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def malm-bin (str root "/bin/malm"))

(def good "(defn ^i32 twice [^i32 x] (* x 2))\n")

(defn sh! [dir & cmd]
  (let [r (apply p/shell {:dir (str dir) :out :string :err :string :continue true} cmd)]
    (when-not (zero? (:exit r)) (throw (ex-info (str cmd " failed: " (:err r) (:out r)) r)))
    (:out r)))

(defn put! [f text] (fs/create-dirs (fs/parent f)) (spit f text))

(defn fixture
  "alpha: one fresh module and one whose Zig was edited (stale); beta: one
  with no Zig (unbuilt) and one malm rejects (broken); gamma: one fresh; and
  what the snapshot must pass over: a malm checkout, a .zig-cache, a
  workspace, a directory with no .malm."
  [d]
  (doseq [[f zig] [["alpha/src/good.malm" "alpha/src/good_malm.zig"]
                   ["alpha/src/old.malm" "alpha/src/old_malm.zig"]
                   ["gamma/k.malm" "gamma/k.zig"]]]
    (put! (str d "/" f) good)
    (sh! (fs/parent (str d "/" f)) malm-bin "emit-module" (str d "/" f) "-o" (str d "/" zig)))
  (spit (str d "/alpha/src/old_malm.zig") "\n// edited by hand\n" :append true)
  (put! (str d "/beta/new.malm") good)
  (put! (str d "/beta/bad.malm") "(defn ^i32 nope [^i32 x] true)\n")
  (put! (str d "/alpha/.zig-cache/o/c.malm") good)
  (put! (str d "/alpha/.jj-workspaces/w/src/good.malm") good)
  (put! (str d "/othermalm/bin/malm") "")
  (put! (str d "/othermalm/x.malm") good)
  (put! (str d "/plain/README") "no malm here\n"))

(def render-js
  "const fs = require('fs'), vm = require('vm');
const js = fs.readFileSync(process.argv[1], 'utf8').match(/<script>([\\s\\S]*)<\\/script>/)[1];
const ctx = { TextDecoder, WebAssembly, Uint8Array, atob };
vm.createContext(ctx);
vm.runInContext(js + ';globalThis.out = builderPage(Uint8Array.from(atob(WASM), (c) => c.charCodeAt(0)));', ctx);
ctx.out.then((h) => process.stdout.write(h), (e) => { console.error(e); process.exit(1); });")

(defn text
  "The page's words, one table row or block per line."
  [html]
  (-> html
      (str/replace #"</(tr|p|h2|summary)>" "\n")
      (str/replace #"<[^>]+>" " ")
      (str/replace "&rarr;" "->")
      (str/replace #"[ \t]+" " ")
      str/split-lines
      (->> (map str/trim) (remove str/blank?) vec)))

(defn -main []
  (let [d (str (fs/create-temp-dir {:prefix "malm-site-test-"}))
        snap (str d "/snapshot.malm")
        page (str d "/index.html")]
    (try
      (fixture (str d "/projects"))
      (sh! root "snabb" "site/snapshot.clj" "--root" (str d "/projects") "-o" snap)
      (sh! root "snabb" "site/build.clj" "--from" snap "-o" page)
      (let [html (slurp page)
            node (fs/which "node")
            lines (when node (text (sh! d (str node) "-e" render-js page)))
            want ["broken Broken: malm rejects at least one source."
                  "5 Malm modules in 3 Zig projects: 2 up to date, 1 stale, 1 not built, 1 broken."
                  "alpha stale 1 / 2"
                  "beta broken 0 / 2"
                  "gamma up to date 1 / 1"
                  "src/good.malm up to date"
                  "src/old.malm stale"
                  "new.malm not built"
                  "k.malm up to date"]
            missing (remove (set lines) want)
            bad-note (some #(and (str/starts-with? % "bad.malm") (str/includes? % "E203") (str/ends-with? % "broken")) lines)
            leaked (filter #(re-find #"othermalm|zig-cache|jj-workspaces|plain" %) lines)
            ok (and (str/includes? html "WebAssembly.instantiate") (not (str/includes? html "__WASM_BASE64__"))
                    (or (nil? node) (and (empty? missing) bad-note (empty? leaked))))]
        (cond (not ok) (do (println "FAIL site: missing" (pr-str missing) "bad-note" (boolean bad-note) "leaked" (pr-str leaked))
                           (run! println lines))
              node (println "site: the wasm page reports a 4-state fixture tree as malm sees it")
              :else (println "site: page built; SKIPPED reading it (no node)"))
        ok)
      (finally (fs/delete-tree d)))))
