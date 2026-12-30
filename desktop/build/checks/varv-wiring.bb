#!/usr/bin/env snabb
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

(defn checkout-of [link]
  (some-> (real link) fs/parent fs/parent (#(when (fs/exists? (fs/path % "bb.edn")) (str %)))))

(def bin (str home "/.local/bin"))
(def varv (checkout-of (str bin "/varv")))

(check "stow-home lists only package directories that exist"
       (zero? (:exit (p/shell {:continue true :out :string :err :string} "snabb" (str repo "/desktop/stow-home") "--check"))))
(check "~/.local/bin/varv resolves into a varv checkout" varv (real (str bin "/varv")))
(check "~/.local/bin/wf runs from the same checkout" (and varv (= varv (checkout-of (str bin "/wf")))) (real (str bin "/wf")))
(check "varv lives under projects/varv (or legacy ~/projects/varv before re-stow)"
       (and varv (or (= varv (real (str home "/guix/projects/varv")))
                     (= varv (real (str home "/projects/varv")))))
       varv)
(check "~/.config/varv/init.clj is the checkout's config/init.clj"
       (and varv (= (real (str home "/.config/varv/init.clj")) (real (str varv "/config/init.clj"))))
       (real (str home "/.config/varv/init.clj")))
(check "~/.config/varv/policy.edn is guix's"
       (= (real (str home "/.config/varv/policy.edn")) (real (str home "/guix/desktop/configs/varv/policy.edn")))
       (real (str home "/.config/varv/policy.edn")))
(check "Tern finds varv's source beside the varv it runs"
       (let [p2 (some-> (real (str bin "/varv")) fs/parent fs/parent)]
         (boolean (some #(when p2 (fs/exists? (apply fs/path p2 %)))
                        [["src" "varv" "main.clj"] ["build" "varv" "src" "varv" "main.clj"]]))))
(let [env (apply dissoc (into {} (System/getenv)) ["WF_RUN" "VARV_SUPER_TOKEN" "VARV_ROLE"])
      run (fn [& argv] (apply p/shell {:continue true :out :string :err :string :env env} argv))]
  (check "varv starts" (str/includes? (:out (run (str bin "/varv") "super" "help")) "varv super serve"))
  (check "wf starts" (str/includes? (:out (run (str bin "/wf") "--help")) "wf start")))
(let [policy (edn/read-string (slurp (str repo "/desktop/configs/varv/policy.edn")))
      repo-of #(some-> (get-in policy [:projects % :repo]) (str/replace-first #"^~" home))
      dir-of #(let [p (get-in policy [:projects %])
                    r (some-> (:repo p) (str/replace-first #"^~" home))]
                (if (and r (:subdir p)) (str r "/" (:subdir p)) r))]
  (check "the policy's varv project resolves to the monorepo projects/varv dir"
         (let [d (dir-of "varv")]
           (and d (or (= (real d) varv)
                      (= d (str home "/guix/projects/varv")))))
         (dir-of "varv"))
  (check "the policy's guix project is this repo's main checkout" (fs/directory? (repo-of "guix")))
  (let [missing (->> (fs/list-dir (str repo "/projects"))
                     (filter fs/directory?)
                     (map #(str (fs/file-name %)))
                     sort
                     (remove (fn [name]
                               (let [p (get-in policy [:projects name])]
                                 (and (= (some-> (:repo p) (str/replace-first #"^~" home)) (str home "/guix"))
                                      (= (:subdir p) (str "projects/" name)))))))]
    (check "every monorepo projects/<name> is in policy.edn pointing at ~/guix"
           (empty? missing)
           (str/join ", " missing))))

(System/exit (if (zero? @failures) 0 1))
