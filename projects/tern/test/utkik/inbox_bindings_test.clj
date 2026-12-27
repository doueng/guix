(require '[tern.api :as t]
         '[tern.main]
         '[tern.default :as default]
         '[tern.mod.utkik :as u]
         '[tern.mod.varv :as varv])

(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info])))

(defn binding-of [mode ks]
  (get-in @t/keymaps [mode (t/parse-keys ks)]))

(default/init!)

(check "without leader.edn, SPC i opens utkik-inbox, not varv-inbox"
       (= "utkik-inbox" (binding-of :normal "SPC i"))
       (binding-of :normal "SPC i"))
(check "without leader.edn, SPC V opens varv-inbox"
       (= "varv-inbox" (binding-of :normal "SPC V"))
       (binding-of :normal "SPC V"))
(check "SPC o u still opens utkik-inbox"
       (= "utkik-inbox" (binding-of :normal "SPC o u"))
       (binding-of :normal "SPC o u"))

(let [tmp (java.io.File/createTempFile "tern-leader" ".edn")]
  (try
    (spit tmp (pr-str {:groups []
                       :bindings [{:keys ["i"] :label "Utkik inbox" :kaj :utkik/inbox}
                                  {:keys ["V"] :label "varv inbox" :kaj :varv/inbox}
                                  {:keys ["a"] :label "Agents" :kaj :agent/pick}]}))
    (reset! t/keymaps {})
    (let [orig default/leader-file]
      (try
        (alter-var-root #'default/leader-file (constantly (fn [] (.getPath tmp))))
        (default/load-leader!)
        (check "load-leader! maps :kaj :utkik/inbox to utkik-inbox"
               (= "utkik-inbox" (binding-of :normal "SPC i"))
               (binding-of :normal "SPC i"))
        (check "load-leader! maps :kaj :varv/inbox to varv-inbox"
               (= "varv-inbox" (binding-of :normal "SPC V"))
               (binding-of :normal "SPC V"))
        (check "load-leader! maps :kaj :agent/pick to utkik-inbox"
               (= "utkik-inbox" (binding-of :normal "SPC a"))
               (binding-of :normal "SPC a"))
        (finally
          (alter-var-root #'default/leader-file (constantly orig)))))
    (finally
      (.delete tmp))))

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "utkik inbox bindings:" @passes "checks pass") (System/exit 0)))
