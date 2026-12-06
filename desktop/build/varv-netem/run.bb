#!/usr/bin/env bb
;; varv super under netem, driven by Hegel properties. See README.md.
;;   bb run.bb [--cases N] [-k EXPR] [--out DIR]
;;   bb run.bb repro CASE.json [--times N] [--keep]
;;   bb run.bb self-test        quick: 2 cases of test_smoke
;; Everything runs in a fresh user and network namespace (unshare -rn) with a
;; throwaway controller in a scratch dir and HOME, so the person's varv super,
;; its loopback port, Emacs and sessions are out of reach. The shaper, venv and
;; case format are segel-netem's and rex-netem's.
(require '[babashka.fs :as fs]
         '[babashka.process :as p])

(def here (str (fs/parent (fs/absolutize *file*))))
(def segel-netem (str (fs/path here ".." "segel-netem")))
(def rex-netem (str (fs/path here ".." "rex-netem")))
(def venv (str (fs/expand-home "~/.cache/segel-netem/venv")))
(def py (str venv "/bin/python"))

(defn ensure-venv! []
  (when-not (fs/exists? py)
    (fs/create-dirs (fs/parent venv))
    (p/shell "uv" "venv" "-q" "--python" (str (fs/which "python3")) venv)
    (p/shell {:extra-env {"VIRTUAL_ENV" venv}} "uv" "pip" "install" "-q" "hegeltest" "pytest")))

(defn opt [args k default]
  (or (second (drop-while #(not= k %) args)) default))

(defn in-netns! [env & cmd]
  (let [r @(p/process (into ["unshare" "-rn" "sh" "-c" "ip link set lo up && exec \"$@\"" "sh" "env"
                              (str "PYTHONPATH=" here ":" segel-netem ":" rex-netem)]
                            (concat (map (fn [[k v]] (str k "=" v)) env) cmd))
                      {:dir here :inherit true})]
    (System/exit (:exit r))))

(let [args *command-line-args*
      env {"VARV_NETEM_OUT" (opt args "--out" "/tmp/varv-netem-out")
           "VARV_NETEM_CASES" (opt args "--cases" "20")
           "VARV_NETEM_KEEP" (if (some #{"--keep"} args) "1" "0")
           "PYTHONDONTWRITEBYTECODE" "1"
           "HEGEL_DATABASE" (str (fs/expand-home "~/.cache/varv-netem/hegel-db"))}]
  (ensure-venv!)
  (fs/create-dirs (fs/expand-home "~/.cache/varv-netem"))
  (case (first args)
    "repro" (apply in-netns! env py "-m" "varv_netem.repro" (remove #{"--keep"} (rest args)))
    "self-test" (in-netns! (assoc env "VARV_NETEM_CASES" "2" "HEGEL_DATABASE" "disabled")
                           py "-m" "pytest" "-x" "-q" "-p" "no:cacheprovider" "test_varv_netem.py" "-k" "smoke")
    (apply in-netns! env py "-m" "pytest" "-q" "-p" "no:cacheprovider" "test_varv_netem.py"
           (if-let [k (opt args "-k" nil)] ["-k" k] []))))
