#!/usr/bin/env bb
;; T289 demo: edit Tern's source and see the running editor change.
;;
;;   bb desktop/build/zig-radical/demo.bb clj    record it headless: Tern in a pty, five edits
;;                                               to tern/default.clj, each timed from the save
;;                                               to the new code running, screens before/after
;;   bb desktop/build/zig-radical/demo.bb live   Tern in this terminal with hot reload on: edit
;;                                               any file under ~/projects/editor/src/clj and
;;                                               the next key runs the new code
;;   bb desktop/build/zig-radical/demo.bb zig    the Zig tier on guix-builder: edit-to-binary under
;;                                               zig build --watch -fincremental, x86_64
;;                                               self-hosted backend vs aarch64 LLVM (bench.bb)
;;
;; Options: --tern PATH (default: tern on PATH), --src DIR (default ~/projects/editor).
;; The clj tier needs no build: tern-hot.clj, beside this file, is loaded from
;; a throwaway init.clj and polls the sources every 10 ms. Nothing here
;; edits the checkout: clj copies src/clj to a temp dir and edits the copy.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def args (vec *command-line-args*))
(defn opt [k d] (if-let [i (some #(when (= k (args %)) %) (range (count args)))] (args (inc i)) d))
(def tern (str (fs/canonicalize (or (opt "--tern" nil) (str (fs/which "tern"))))))
(def src (str (fs/absolutize (opt "--src" (str (fs/home) "/projects/editor")))))
(def hot (str here "/tern-hot.clj"))

;; Tern's own test/screen.py is the terminal: a pty and a small emulator.
(def driver "
import os, sys, time, shutil, tempfile, json, re
tern, checkout, hot, out = sys.argv[1:5]
sys.path.insert(0, os.path.join(checkout, 'test'))
from screen import Screen
d = tempfile.mkdtemp(prefix='tern-hot.')
src = os.path.join(d, 'editor')
shutil.copytree(os.path.join(checkout, 'src', 'clj'), os.path.join(src, 'src', 'clj'))
cfg = os.path.join(d, 'cfg', 'tern'); os.makedirs(cfg)
log = os.path.join(d, 'hot.log')
with open(os.path.join(cfg, 'init.clj'), 'w') as f:
    f.write('(ns user.config (:require [tern.api :as t]))\\n(load-file \"%s\")\\n' % hot)
with open(os.path.join(d, 'a.txt'), 'w') as f: f.write('hello from the hot-reload demo\\n')
env = {'HOME': d, 'TERN_LEADER': '/dev/null', 'XDG_RUNTIME_DIR': d, 'XDG_CONFIG_HOME': os.path.join(d, 'cfg'),
       'XDG_STATE_HOME': os.path.join(d, 'state'), 'TERN_SRC': src, 'TERN_HOT_LOG': log}
s = Screen([tern, 'a.txt'], 100, 8, env, cwd=d)
msg = lambda: s.text(s.rows - 1).rstrip()
res = {'tern': tern, 'runs': []}
try:
    s.pump(most=5)
    s.send(' w=')
    res['before'] = s.dump()
    f = os.path.join(src, 'src', 'clj', 'tern', 'default.clj')
    for i in range(1, 6):
        txt = re.sub(r'\\(t/message \"windows [^\"]*\"\\)', '(t/message \"windows balanced, hot edit %d\")' % i, open(f).read())
        t0 = time.time()
        with open(f, 'w') as fh: fh.write(txt)
        while time.time() - t0 < 5:
            if os.path.exists(log) and len(open(log).read().splitlines()) >= i: break
            s.pump(quiet=0.005, most=0.01)
        rec = open(log).read().splitlines()[-1]
        s.pump(quiet=0.05, most=0.3)
        s.send(' w=')
        at = int(re.search(r':at (\\d+)', rec).group(1))
        ms = float(re.search(r':ms ([0-9.]+)', rec).group(1))
        res['runs'].append({'edit': i, 'save_to_running_ms': round(at - t0 * 1000, 1), 'load_ms': round(ms, 1), 'screen_says': msg()})
    res['after'] = s.dump()
    s.send(':q\\r')
    t0 = time.time()
    while time.time() - t0 < 3:
        if os.waitpid(s.pid, os.WNOHANG)[0]: res['quit_ok'] = True; break
        s.pump(quiet=0.05, most=0.1)
finally:
    s.close()
    shutil.rmtree(d, ignore_errors=True)
json.dump(res, open(out, 'w'), indent=1)
")

(defn clj-demo []
  (let [out (str (fs/create-temp-file {:prefix "tern-hot-" :suffix ".json"}))
        r (p/shell {:continue true} "python3" "-I" "-c" driver tern src hot out)
        res (when (zero? (:exit r)) (cheshire.core/parse-string (slurp out) true))]
    (when-not res (println "the pty driver failed") (System/exit 1))
    (println "Tern:" (:tern res))
    (println "\nBefore (SPC w = in the running Tern):")
    (println (:before res))
    (println "\nEdit tern/default.clj (a copy), save, press SPC w = again:")
    (println (format "%-5s %-22s %-10s %s" "edit" "save -> running (ms)" "load (ms)" "the running Tern says"))
    (doseq [{:keys [edit save_to_running_ms load_ms screen_says]} (:runs res)]
      (println (format "%-5d %-22s %-10s %s" edit save_to_running_ms load_ms screen_says)))
    (println "\nAfter:")
    (println (:after res))
    (println (if (:quit_ok res) "\n:q quit cleanly with the reloader running." "\n:q did not quit within 3 s."))
    (println "Record:" out)))

(defn live []
  (let [d (str (fs/create-temp-dir {:prefix "tern-live-"}))
        user-init (str (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "/tern/init.clj")]
    (fs/create-dirs (str d "/tern"))
    (spit (str d "/tern/init.clj")
          (str "(ns user.config (:require [tern.api :as t]))\n"
               (when (fs/exists? user-init) (format "(load-file %s)\n" (pr-str user-init)))
               (format "(load-file %s)\n" (pr-str hot))))
    (println "Tern with hot reload of" (str src "/src/clj") "- edit a file there, then press a key here.")
    (Thread/sleep 1200)
    (p/exec {:extra-env {"XDG_CONFIG_HOME" d "TERN_SRC" src}} tern (str src "/src/clj/tern/default.clj"))))

(case (first args)
  "clj" (clj-demo)
  "live" (live)
  "zig" (p/exec "bb" (str here "/bench.bb"))
  (do (println "usage: bb desktop/build/zig-radical/demo.bb clj|live|zig [--tern PATH] [--src DIR]") (System/exit 2)))
