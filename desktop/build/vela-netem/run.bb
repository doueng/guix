#!/usr/bin/env bb
;; vela under netem, driven by Hegel properties. See README.md.
;;   bb run.bb [--cases N] [-k EXPR] [--backend shaper|kernel|auto] [--out DIR]
;;   bb run.bb repro CASE.json [--times N] [--keep]
;;   bb run.bb self-test        quick: 3 cases of test_smoke, which vela passes today
;; Everything runs in a fresh user and network namespace (unshare -rn), with a
;; headless vela in a scratch directory; nothing reaches the session.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def venv (str (fs/expand-home "~/.cache/vela-netem/venv")))
(def py (str venv "/bin/python"))

(defn ensure-venv! []
  (when-not (fs/exists? py)
    (fs/create-dirs (fs/parent venv))
    (p/shell "uv" "venv" "-q" "--python" (str (fs/which "python3")) venv)
    (p/shell {:extra-env {"VIRTUAL_ENV" venv}} "uv" "pip" "install" "-q" "hegeltest" "pytest")))

(defn kernel-netem? []
  (zero? (:exit (p/sh "unshare" "-rn" "sh" "-c"
                      "ip link set lo up && tc qdisc add dev lo root netem delay 1ms"))))

(defn opt [args k default]
  (or (second (drop-while #(not= k %) args)) default))

(defn in-netns! [env & cmd]
  (let [r @(p/process (into ["unshare" "-rn" "env"
                              (str "PYTHONPATH=" here) (str "PYTHON=" py)]
                            (concat (map (fn [[k v]] (str k "=" v)) env) cmd))
                      {:dir here :inherit true})]
    (System/exit (:exit r))))

(let [args *command-line-args*
      backend (let [b (opt args "--backend" "auto")]
                (if (= b "auto") (if (kernel-netem?) "kernel" "shaper") b))
      env {"VELA_NETEM_BACKEND" backend
           "VELA_NETEM_OUT" (opt args "--out" "/tmp/vela-netem-out")
           "VELA_NETEM_CASES" (opt args "--cases" "30")
           "PYTHONDONTWRITEBYTECODE" "1"
           ;; Hegel keeps failing examples for replay; keep them out of the repo.
           "HEGEL_DATABASE" (str (fs/expand-home "~/.cache/vela-netem/hegel-db"))}]
  (ensure-venv!)
  (binding [*out* *err*] (println "vela-netem: backend" backend))
  (case (first args)
    "repro" (apply in-netns! env py "-m" "vela_netem.repro" (rest args))
    "self-test" (in-netns! (assoc env "VELA_NETEM_CASES" "3" "HEGEL_DATABASE" "disabled")
                           py "-m" "pytest" "-x" "-q" "-p" "no:cacheprovider" "test_vela_netem.py"
                           "-k" "smoke")
    (apply in-netns! env py "-m" "pytest" "-q" "-p" "no:cacheprovider" "test_vela_netem.py"
           (if-let [k (opt args "-k" nil)] ["-k" k] []))))
