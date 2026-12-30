(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org] '[tern.mod.varv :as varv])
(tern.default/init!)
(t/modules! :org)
(varv/bind-keys!)
(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info])))
(defn press [s] (doseq [k (t/parse-keys s)] (tern.main/handle-key k)))
(defn text [] (tern.core/text 0 (tern.core/buf-len)))
(def draft (java.io.File. (varv/popup-draft-file)))
(defn draft-text
  []
  (tern.core/flush-writes! 1000)
  (when (.exists draft) (slurp draft)))
(def kept-text draft-text)
(def quits (atom 0))
(def sent (atom []))
(def refuse (atom false))
(def ex0 t/ex!)
(def notes (atom []))
(alter-var-root #'tern.mod.varv/notify! (constantly (fn [summary body] (swap! notes conj [summary body]))))
(defn settle!
  []
  (Thread/sleep 300)
  (let [q @t/inbox]
    (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
    (doseq [f q] (f))))

(.delete draft)
(with-redefs [t/ex! (fn [s] (if (= "qa!" s) (swap! quits inc) (ex0 s)))
              varv/say! (fn [text to origin]
                         (when @refuse (throw (ex-info "no-router" {:error :no-router})))
                         (swap! sent conj [text to origin])
                         {:to :router})]
  (varv/open-popup!)
  (check "the popup box is current" (varv/current? varv/popup-buf))
  (check "the only window" (= 1 (count (tern.core/windows))) (tern.core/windows))
  (check "in insert" (= :insert (tern.core/mode)) (tern.core/mode))
  (check "long lines soft-wrap" (true? (:wrap (t/buffer))) (t/buffer))
  (press "h i RET t h e r e")
  (check "RET in insert breaks a line" (= "hi\nthere" (text)) (text))
  (press "ESC")
  (check "ESC in insert goes to normal" (= :normal (tern.core/mode)) (tern.core/mode))
  (check "and does not close" (zero? @quits))
  (press "ESC")
  (check "ESC in normal closes" (= 1 @quits) @quits)
  (check "and keeps the draft on disk" (= "hi\nthere" (kept-text)) (kept-text))
  (check "nothing was sent" (empty? @sent) @sent)

  (varv/open-popup!)
  (check "the next popup opens with the draft" (= "hi\nthere" (text)) (text))
  (check "in insert, at its end" (and (= :insert (tern.core/mode)) (= (tern.core/buf-len) (tern.core/cursor))))
  (press "C-n")
  (settle!)
  (check "C-n sends it to the Router as popup" (= [["hi\nthere" :router :popup]] @sent) @sent)
  (check "and closes" (= 2 @quits) @quits)
  (check "and removes the draft" (nil? (draft-text)) (draft-text))
  (check "a successful send raises no notification" (empty? @notes) @notes)

  (varv/open-popup!)
  (check "after a send the popup opens empty" (= "" (text)) (text))
  (press "o k ESC RET")
  (settle!)
  (check "RET in normal sends" (= ["ok" :router :popup] (last @sent)) @sent)
  (check "and closes" (= 3 @quits) @quits)

  (varv/open-popup!)
  (press "g o n e C-c C-k")
  (check "C-c C-k closes" (= 4 @quits) @quits)
  (check "without sending" (= 2 (count @sent)) @sent)
  (check "and leaves no draft" (nil? (draft-text)) (draft-text))

  (reset! refuse true)
  (varv/open-popup!)
  (press "k e p t C-n")
  (settle!)
  (check "a refused send keeps the popup open" (= 4 @quits) @quits)
  (check "with the text" (= "kept" (text)) (text))
  (check "and as the draft" (= "kept" (draft-text)) (draft-text))
  (check "a refused send raises one notification, with the reason"
         (and (= 1 (count @notes)) (= "varv: not sent" (ffirst @notes)) (str/includes? (second (first @notes)) "no-router"))
         @notes)
  (reset! refuse false)
  (press "C-n")
  (settle!)
  (check "sending again works" (and (= 5 @quits) (= ["kept" :router :popup] (last @sent))) [@quits @sent])
  (check "and raises no further notification" (= 1 (count @notes)) @notes)

  (let [gate (promise)]
    (with-redefs [varv/say! (fn [text to origin]
                             @gate
                             (swap! sent conj [text to origin])
                             {:to :router})]
      (varv/open-popup!)
      (press "f i r s t C-n")
      (press " SPC m o r e")
      (deliver gate true)
      (settle!)
      (check "edits during send keep popup open" (= 5 @quits) @quits)
      (check "edits during send stay in buffer" (= "first more" (text)) (text))
      (check "edits during send saved as draft" (= "first more" (draft-text)) (draft-text)))))

(.delete draft)
(def shots (atom []))
(defn shot-file []
  (let [f (java.io.File/createTempFile "popup-shot" ".png")]
    (spit f "not really a png")
    (str f)))
(let [img (shot-file)
      quits0 @quits]
  (with-redefs [t/ex! (fn [s] (if (= "qa!" s) (swap! quits inc) (ex0 s)))
                varv/popup-image (constantly img)
                varv/say! (fn [text to origin & [images]]
                            (swap! shots conj [text to origin images])
                            {:to :router})]
    (varv/open-popup!)
    (check "with a shot, the box is current" (varv/current? varv/popup-buf))
    (check "under the shot's window" (and (= 2 (count (tern.core/windows))) (varv/window-of varv/popup-shot-buf)) (tern.core/windows))
    (check "in insert" (= :insert (tern.core/mode)) (tern.core/mode))
    (press "C-n")
    (settle!)
    (check "C-n with no words sends the shot" (= [["" :router :popup [img]]] @shots) @shots)
    (check "and closes" (= (inc quits0) @quits) @quits)
    (check "and keeps the file it sent" (.exists (java.io.File. img)))
    (check "a sent shot raises no notification" (= 1 (count @notes)) @notes))
  (let [img2 (shot-file)]
    (with-redefs [t/ex! (fn [s] (if (= "qa!" s) (swap! quits inc) (ex0 s)))
                  varv/popup-image (constantly img2)
                  varv/say! (fn [text to origin & [images]]
                              (swap! shots conj [text to origin images])
                              {:to :router})]
      (varv/open-popup!)
      (press "l o o k ESC ESC")
      (check "ESC closes the popup with a shot" (= (+ 2 quits0) @quits) @quits)
      (check "without sending" (= 1 (count @shots)) @shots)
      (check "and deletes the shot" (not (.exists (java.io.File. img2))))
      (check "but keeps the words on disk" (= "look" (kept-text)) (kept-text)))))

(.delete draft)
(let [dir (str (java.nio.file.Files/createTempDirectory "tern-utkik-popup" (make-array java.nio.file.attribute.FileAttribute 0)))
      ss (java.net.ServerSocket. 0 50 (java.net.InetAddress/getLoopbackAddress))
      seen (atom [])
      shot (shot-file)]
  (spit (str dir "/port") (str (.getLocalPort ss)))
  (spit (str dir "/token") "test-token")
  (future
    (try
      (loop []
        (when-let [s (try (.accept ss) (catch Exception _ nil))]
          (with-open [s s
                      in (java.io.BufferedReader. (clojure.java.io/reader (.getInputStream s)))
                      out (.getOutputStream s)]
            (let [_req-line (.readLine in)
                  cl (loop [len 0]
                       (let [h (.readLine in)]
                         (if (or (nil? h) (= "" h))
                           len
                           (let [low (clojure.string/lower-case h)]
                             (recur (if (clojure.string/starts-with? low "content-length:")
                                      (parse-long (clojure.string/trim (subs h 15)))
                                      len))))))
                  cbuf (char-array cl)
                  _ (loop [off 0]
                      (when (< off cl)
                        (let [n (.read in cbuf off (- cl off))]
                          (when (pos? n) (recur (+ off n))))))
                  req ((requiring-resolve 'cheshire.core/parse-string) (String. cbuf) true)
                  req' (-> req
                           (update :command keyword)
                           (update-in [:args :source] keyword)
                           (update-in [:args :actor] keyword)
                           (update-in [:args :kind] keyword))
                  resp-body ((requiring-resolve 'cheshire.core/generate-string)
                             {:ok {:verdict "admit-explicit" :ticket "U42"}})
                  bs (.getBytes ^String resp-body "UTF-8")
                  hdr (str "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " (alength bs) "\r\nConnection: close\r\n\r\n")]
              (swap! seen conj req')
              (.write out (.getBytes hdr "UTF-8"))
              (.write out bs)
              (.flush out)))
          (recur)))
      (catch Exception _ nil)))
  (try
    (binding [tern.utkik.client/*data-dir* dir]
      (let [r1 (varv/say! "check mouse glitch" :router :popup [shot])
            r2 (varv/say! "quick question" :router :tern)]
        (check "say! to :router routes popup with shot to utkik :ingest!"
               (= [{:to :utkik :verdict :admit-explicit :ticket "U42"}
                   :ingest!
                   {:source :popup :actor :owner :kind :explicit
                    :text "check mouse glitch" :attachments [shot] :async true}]
                  [r1 (:command (first @seen)) (:args (first @seen))])
               [r1 (first @seen)])
        (check "say! to :router routes tern to utkik :ingest!"
               (= [{:to :utkik :verdict :admit-explicit :ticket "U42"}
                   :ingest!
                   {:source :tern :actor :owner :kind :explicit
                    :text "quick question" :async true}]
                  [r2 (:command (second @seen)) (:args (second @seen))])
               [r2 (second @seen)])
        ;; Popup provider/model/design/mode/mission hotkeys send structured overrides
        (let [r3 (varv/say! "build feature" :router :popup nil
                            {:provider :agy :model "gemini-4-neon-high" :orchestrate true :mission "M7"})]
          (check "say! forwards popup provider/model/orchestrate/mission overrides to :ingest!"
                 (= [{:to :utkik :verdict :admit-explicit :ticket "U42"}
                     {:source :popup :actor :owner :kind :explicit
                      :text "build feature" :async true
                      :provider "agy" :model "gemini-4-neon-high"
                      :orchestrate true :mission "M7"}]
                    [r3 (:args (nth @seen 2))])
                 [r3 (nth @seen 2)])))
      ;; Hotkey cycling inside Cmd+i popup (works in Insert mode!)
      (varv/open-popup!)
      (swap! varv/popup assoc :missions ["M7" "M6"])
      (press "M-p M-p M-m M-d M-k M-t")
      (check "popup hotkeys cycle provider->agy, model->neon-high, design->true, kind->fast, mission->M7"
             (= {:provider :agy :model "gemini-4-neon-high" :orchestrate true :fast true :mission "M7"}
                (varv/popup-opts @varv/popup))
             (varv/popup-opts @varv/popup))
      (press "M-r")
      (check "M-r resets all popup overrides back to auto (nil)"
             (nil? (varv/popup-opts @varv/popup))
             (varv/popup-opts @varv/popup))
      (press "M-p M-m M-m M-m")
      (check "varv provider cycles through Claude and varv.agy models (agy/gemini-4-neon-high)"
             (= {:provider :varv :model "agy/gemini-4-neon-high"}
                (varv/popup-opts @varv/popup))
             (varv/popup-opts @varv/popup)))
    (finally
      (.close ss)
      (.delete (java.io.File. shot))
      (doseq [f ["port" "token"]] (.delete (java.io.File. (str dir "/" f))))
      (.delete (java.io.File. dir)))))
;; With no utkik daemon the request goes to the controller itself.
(let [dir (str (System/getProperty "java.io.tmpdir") "/tern-no-utkik-" (System/nanoTime))
      captured (atom [])]
  (.mkdirs (java.io.File. dir))
  (try
    (binding [tern.utkik.client/*data-dir* dir
              varv/*capture* (fn [text thread opts]
                               (swap! captured conj [text thread opts])
                               {:to :varv :thread (or thread "T77")})]
      (let [t0 (System/nanoTime)
            r (varv/say! "fix the deck" :router :popup)
            ms (/ (- (System/nanoTime) t0) 1e6)]
        (check "with utkik down, say! hands the request to the controller"
               (= [{:to :varv :thread "T77"} [["fix the deck" nil nil]]] [r @captured])
               [r @captured])
        (check "and does not wait for utkik to come back first" (< ms 1500) ms))
      (reset! captured [])
      (varv/say! "build it" :router :popup nil {:provider :varv :model "agy/gemini-4-neon-high"})
      (check "the popup's varv model override reaches the capture"
             (= [["build it" nil {:provider :varv :model "agy/gemini-4-neon-high"}]] @captured)
             @captured)
      (reset! captured [])
      (let [e (try (varv/say! "look at this" :router :popup ["/tmp/shot.png"]) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (check "attachments are refused, not dropped, when only utkik could take them"
               (and e (str/includes? (ex-message e) "attachments") (empty? @captured))
               [(some-> e ex-message) @captured])))
    (finally (.delete (java.io.File. dir)))))
(check "a message that names a thread is split into the thread and what is said to it"
       (= [["T12" "keep going"] ["T7" ""] nil nil]
          (mapv varv/thread-and-body ["t12: keep going" " T7 " "fix T12 later" "Tea time"]))
       (mapv varv/thread-and-body ["t12: keep going" " T7 " "fix T12 later" "Tea time"]))
(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (println "varv popup:" @passes "checks pass"))
