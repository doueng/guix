#!/usr/bin/env snabb
;; varv's wiring in Home (T359): varv runs from its own checkout,
;; ~/projects/varv, which stow-home links in. Checks the links resolve into one
;; checkout, the commands start, Tern finds varv's source, and the policy names
;; both repos. Reads only; touches no varv state.
;;   snabb desktop/build/checks/varv-wiring.bb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def home (str (fs/home)))
(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def failures (atom 0))

(defn check [label ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (if ok "ok  " "FAIL") label (if ok "" (str "  " detail))))

(defn real [p] (try (str (fs/real-path p)) (catch Exception _ nil)))

(defn checkout-of
  "The varv checkout LINK's real bin/ sits in, when it has bb.edn."
  [link]
  (some-> (real link) fs/parent fs/parent (#(when (fs/exists? (fs/path % "bb.edn")) (str %)))))

(def bin (str home "/.local/bin"))
(def varv (checkout-of (str bin "/varv")))

(check "stow-home lists only package directories that exist"
       (zero? (:exit (p/shell {:continue true :out :string :err :string} "snabb" (str repo "/desktop/stow-home") "--check"))))
(check "~/.local/bin/varv resolves into a varv checkout" varv (real (str bin "/varv")))
(check "~/.local/bin/wf runs from the same checkout" (and varv (= varv (checkout-of (str bin "/wf")))) (real (str bin "/wf")))
(check "varv runs from its own repo, not this one" (and varv (not (str/starts-with? varv (str repo "/")))) varv)
(check "~/.config/varv/init.clj is the checkout's config/init.clj"
       (and varv (= (real (str home "/.config/varv/init.clj")) (real (str varv "/config/init.clj"))))
       (real (str home "/.config/varv/init.clj")))
;; The main checkout's, ~/guix, also when this runs in a Worker's workspace.
(check "~/.config/varv/policy.edn is guix's"
       (= (real (str home "/.config/varv/policy.edn")) (real (str home "/guix/desktop/configs/varv/policy.edn")))
       (real (str home "/.config/varv/policy.edn")))
;; Tern (tern.mod.varv/varv-src) looks for <real bin>/../../build/varv/src.
(check "Tern finds varv's source beside the varv it runs"
       (some-> (real (str bin "/varv")) fs/parent fs/parent (fs/path "build" "varv" "src" "varv" "main.clj") fs/exists?))
(let [env (apply dissoc (into {} (System/getenv)) ["WF_RUN" "VARV_SUPER_TOKEN" "VARV_ROLE"])
      run (fn [& argv] (apply p/shell {:continue true :out :string :err :string :env env} argv))]
  (check "varv starts" (str/includes? (:out (run (str bin "/varv") "super" "help")) "varv super serve"))
  (check "wf starts" (str/includes? (:out (run (str bin "/wf") "--help")) "wf start")))
(let [policy (edn/read-string (slurp (str repo "/desktop/configs/varv/policy.edn")))
      repo-of #(some-> (get-in policy [:projects % :repo]) (str/replace-first #"^~" home))]
  (check "the policy's varv project is the checkout varv runs from"
         (and varv (= (real (repo-of "varv")) varv)) (repo-of "varv"))
  (check "the policy's guix project is this repo's main checkout" (fs/directory? (repo-of "guix"))))

(System/exit (if (zero? @failures) 0 1))
