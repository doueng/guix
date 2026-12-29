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

;; Regression: overview rows must not soft-wrap, otherwise `j` stays trapped on
;; wrapped sub-rows of a long first mission title while doc.zig clips `.row` to
;; one line, leaving only the first row highlighted.
(let [long-title (apply str (repeat 260 "x"))
      st {:seq 1
          :counts {:total 3 :needs-you 0 :stuck 0 :working 0 :quiet 3 :archived 0}
          :policy {:accept-mode :auto :default-provider :auto}
          :providers []
          :desk []
          :missions [{:id "M1" :title long-title :phase :done :attention :quiet :runs [{:id "R1" :provider :varv}]}
                     {:id "M2" :title "second mission" :phase :done :attention :quiet :runs [{:id "R2" :provider :varv}]}
                     {:id "M3" :title long-title :phase :done :attention :quiet :runs [{:id "R3" :provider :claude}]}]}]
  (swap! u/desk assoc :state st :loaded? false :mission nil :filter nil :query nil :error nil)
  (u/draw-overview!)
  (tern.core/show-buffer! (u/handle-of u/overview-buf))
  (let [start (first (tern.core/line-col))
        step (fn [k]
               (doseq [code (t/parse-keys k)] (tern.main/handle-key code))
               (first (tern.core/line-col)))
        after-j1 (step "j")
        after-j2 (step "j")
        after-k1 (step "k")]
    (check "overview buffer disables wrap so j/k step 1-for-1 across mission rows"
           (not (:wrap (t/buffer)))
           (:wrap (t/buffer)))
    (check "j moves from long first mission row to second and third rows"
           (= [(inc start) (+ start 2) (inc start)] [after-j1 after-j2 after-k1])
           {:start start :after-j1 after-j1 :after-j2 after-j2 :after-k1 after-k1})))

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "utkik inbox bindings:" @passes "checks pass") (System/exit 0)))
