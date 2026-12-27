(require '[clojure.java.io :as io]
         '[tern.api :as t]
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

(let [dir (str (java.nio.file.Files/createTempDirectory "utkik-return" (make-array java.nio.file.attribute.FileAttribute 0)))
      conv-dir (io/file dir "super-W1")
      orig-conv varv/conversations-dir
      orig-refresh u/refresh!
      orig-listen u/listen!]
  (.mkdirs conv-dir)
  (spit (io/file conv-dir "messages.jsonl") "{\"role\":\"assistant\",\"content\":\"hello from W1\"}\n")
  (try
    (alter-var-root #'varv/conversations-dir (constantly (fn [] dir)))
    (alter-var-root #'u/refresh! (constantly (fn [] nil)))
    (alter-var-root #'u/listen! (constantly (fn [] nil)))
    (u/layout-split!)
    (check "utkik split inbox is open before jumping to a varv worker"
           (and (u/window-of u/thread-buf) (u/window-of u/list-buf)))
    (let [tr (varv/open-transcript! "super-W1" "T99 W1" "T99" {:workers [] :worker "W1" :return :utkik})]
      (check "worker transcript opens in the top pane with varv compose below"
             (and (varv/current? tr) (varv/window-of varv/compose-buf))
             [(:name (t/buffer)) (tern.core/windows)])
      (t/run-command "varv-transcript-quit")
      (check "q in a varv worker opened from utkik restores utkik-inbox"
             (and (u/window-of u/thread-buf) (u/window-of u/list-buf))
             (mapv :name (tern.core/buffers)))
      (check "q kills the varv transcript and composer without opening varv-inbox"
             (and (nil? (varv/handle-of tr))
                  (nil? (varv/handle-of varv/compose-buf))
                  (nil? (varv/handle-of varv/thread-buf))
                  (nil? (varv/handle-of varv/list-buf)))
             (mapv :name (tern.core/buffers))))
    (finally
      (alter-var-root #'varv/conversations-dir (constantly orig-conv))
      (alter-var-root #'u/refresh! (constantly orig-refresh))
      (alter-var-root #'u/listen! (constantly orig-listen))
      (io/delete-file (io/file conv-dir "messages.jsonl") true)
      (io/delete-file conv-dir true)
      (io/delete-file (io/file dir) true))))

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "utkik inbox bindings:" @passes "checks pass") (System/exit 0)))
