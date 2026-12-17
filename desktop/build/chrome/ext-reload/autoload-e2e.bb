#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[chrome-devtools :as devtools])

(def pid (.pid (java.lang.ProcessHandle/current)))
(def home (System/getProperty "user.home"))
(def tmp (str home "/.var/app/com.google.Chrome/autoload-e2e-" pid))
(def profile (str tmp "/profile"))
(def pipe (str (fs/create-temp-dir {:prefix "autoload-e2e-"})))
(def port (+ 17357 1000 (rand-int 1000)))
(def bin (str root "/desktop/bin"))
(def failures (atom 0))
(def headful? (some #{"--headful"} *command-line-args*))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn wait-for [pred ms]
  (loop [left ms]
    (let [v (pred)]
      (cond v v
            (pos? left) (do (Thread/sleep 250) (recur (- left 250)))
            :else nil))))

(def stand-in
  "A Chrome stand-in: answers each command on fd 3 with {:echo true} on fd 4, after an answer to id 7."
  "while IFS= read -r -d '' m <&3; do [[ $m =~ \\\"id\\\":([0-9]+) ]] && id=${BASH_REMATCH[1]}; printf '%s\\0' '{\"id\":7}' >&4; printf '%s\\0' \"{\\\"id\\\":$id,\\\"result\\\":{\\\"echo\\\":true}}\" >&4; done")

(load-file (str root "/desktop/bin/chrome-unified"))
(let [on (command [] {:plan :ok :devtools? true}) off (command [] {:plan :ok})]
  (check "a Chrome with the pipe gets --remote-debugging-pipe, --enable-unsafe-extension-debugging and AutomationControlled off"
         (every? (set on) devtools/flags) (pr-str on))
  (check "a Chrome without it gets neither" (not-any? (set off) devtools/flags) (pr-str off)))
(when-not (System/getenv "CHROME_DEVTOOLS_DIR")
  (check "a test's Chrome (its own --user-data-dir) gets no pipe without CHROME_DEVTOOLS_DIR" (nil? (pipe-dir ["--user-data-dir=/tmp/x"]))))
(check "your Chrome (the default data dir) gets no pipe" (nil? (pipe-dir ["--no-first-run"])))
(load-file (str root "/desktop/bin/ext-reload"))
(let [reg {"a" {} "q" {:profiles ["youtube"]}}]
  (check "a Chrome of no profile gets the lines without :profiles" (= ["a"] (keys (ext-reload/for-profile reg nil))))
  (check "the youtube browser gets those and its own" (= ["a" "q"] (keys (ext-reload/for-profile reg "youtube"))))
  (check "another profile's Chrome does not get the youtube line" (= ["a"] (keys (ext-reload/for-profile reg "other")))))
(check "the youtube browser gets every extension of yours, as your Chrome does"
       (= (keys (ext-reload/registry)) (keys (ext-reload/for-profile (ext-reload/registry) "youtube"))))
(let [d (str (fs/create-temp-dir {:prefix "autoload-unit-"}))
      _ (devtools/prepare! d)
      fake (p/process (devtools/wrap ["bash" "-c" stand-in] d))]
  (try
    (check "the stand-in holds the FIFOs" (wait-for #(devtools/held? d) 5000))
    (check "call! returns the answer to its own id" (= {:echo true} (:result (devtools/call! d "X.y" {} :timeout-ms 5000))))
    (check "a second caller is answered too (the first one's close is no EOF)" (= {:echo true} (:result (devtools/call! d "X.y" {} :timeout-ms 5000))))
    (p/destroy-tree fake)
    (check "with the stand-in gone, held? says so" (wait-for #(not (devtools/held? d)) 5000))
    (check "and call! gives up after its timeout" (nil? (devtools/call! d "X.y" {} :timeout-ms 1000)))
    (finally (p/destroy-tree fake) (fs/delete-tree d))))
(let [udd (str (fs/create-temp-dir {:prefix "autoload-profile-"}))
      dir (str (fs/create-temp-dir {:prefix "autoload-ext-"}))]
  (try
    (spit (str dir "/bg.js") "x")
    (check "an extension autoload never installed fresh in this profile is stale (T532)" (ext-reload/stale? udd "a" dir))
    (ext-reload/note-install! udd "a" dir)
    (check "once installed fresh, it is not" (not (ext-reload/stale? udd "a" dir)))
    (check "the record is per extension" (ext-reload/stale? udd "b" dir))
    (fs/set-last-modified-time (str dir "/bg.js") (java.nio.file.attribute.FileTime/fromMillis (+ 5000 (System/currentTimeMillis))))
    (check "a file of it changed since: stale again" (ext-reload/stale? udd "a" dir))
    (check "nothing is stale without a known profile" (not (ext-reload/stale? nil "a" dir)))
    (finally (fs/delete-tree udd) (fs/delete-tree dir))))
(when (some #{"--unit"} *command-line-args*)
  (println (if (zero? @failures) "autoload-e2e --unit: all passed" (str "autoload-e2e --unit: " @failures " failed")))
  (System/exit (if (zero? @failures) 0 1)))

(def registry (edn/read-string (slurp (str root "/desktop/build/chrome/extensions.edn"))))
(defn ext-src [{:keys [dir ext]}] (str (fs/normalize (fs/path root "desktop/build/chrome" dir (or ext "ext")))))
(fs/create-dirs (str tmp "/ext"))
(fs/create-dirs profile)
(doseq [[nm e] registry]
  (when-not (fs/exists? (fs/path (ext-src e) "manifest.json"))
    (throw (ex-info (str nm " is not built: " (ext-src e)) {})))
  (fs/copy-tree (ext-src e) (str tmp "/ext/" nm)))
(spit (str tmp "/extensions.edn") (pr-str (into {} (for [[nm e] registry] [nm (assoc (select-keys e []) :dir (str "ext/" nm) :ext ".")]))))
(def helper-src (str tmp "/helper-src"))
(fs/copy-tree (str root "/desktop/build/chrome/ext-reload/reloader") helper-src)
(let [bg (str helper-src "/bg.js")] (spit bg (str/replace (slurp bg) "127.0.0.1:7357" (str "127.0.0.1:" port))))

(def env {"CHROME_DEVTOOLS_DIR" pipe
          "EXT_RELOAD_CONFIG" (str tmp "/extensions.edn")
          "EXT_RELOAD_HELPER_SRC" helper-src
          "EXT_RELOAD_HELPER_DIR" (str tmp "/helper")
          "EXT_RELOAD_PORT" (str port)
          "EXT_RELOAD_CHROME_PREFS" (str profile "/Default/Preferences")
          "XDG_STATE_HOME" (str tmp "/state")
          "CHROME_NO_HWDEC" "1"
          "CHROME_UNIFIED_ARGS" (str (when-not headful? "--headless=new ") "--user-data-dir=" profile
                                     " --no-first-run --no-default-browser-check --disable-sync")})
(defn run [& args] (apply p/sh {:extra-env env :in "" :continue true} args))
;; Redirect output to file: launched Chrome inherits and holds stdout/stderr pipes.
(defn launch [& args]
  (let [out (str tmp "/launch.log")
        r @(apply p/process {:extra-env env :in "" :out :append :out-file (fs/file out) :err :append :err-file (fs/file out)} args)]
    {:exit (:exit r) :err (slurp out)}))

(defn manifest-id [dir]
  (let [k (:key (json/parse-string (slurp (str dir "/manifest.json")) true))
        d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.decode (java.util.Base64/getDecoder) ^String k))]
    (apply str (for [b (take 16 d) n [(bit-and (bit-shift-right b 4) 15) (bit-and b 15)]] (char (+ 97 n))))))
(def helper-id "hhphiidacaejhbolcnboolfapncammkf")

(defn call [method params & opts] (apply devtools/call! pipe method params opts))
(defn installed
  "chrome.management.getAll() as the helper's service worker sees it: {id {:name :enabled :installType}}."
  []
  (when-let [t (some #(when (and (= "service_worker" (:type %)) (str/starts-with? (:url %) (str "chrome-extension://" helper-id)))
                        (:targetId %))
                     (get-in (call "Target.getTargets" {}) [:result :targetInfos]))]
    (let [s (get-in (call "Target.attachToTarget" {:targetId t :flatten true}) [:result :sessionId])
          r (call "Runtime.evaluate" {:expression "chrome.management.getAll().then(xs => JSON.stringify(xs.map(x => [x.id, x.name, x.enabled, x.installType])))"
                                      :awaitPromise true :returnByValue true} :session s)]
      (call "Target.detachFromTarget" {:sessionId s})
      (some->> (get-in r [:result :result :value]) json/parse-string (into {} (map (fn [[id n e t]] [id {:name n :enabled e :installType t}])))))))

(defn chrome-pids []
  (keep #(let [f (fs/path % "cmdline")]
           (when (try (str/includes? (slurp (str f)) (str "--user-data-dir=" profile)) (catch Exception _ false))
             (parse-long (str (fs/file-name %)))))
        (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc"))))

(def hub (p/process [(str bin "/ext-reload") "serve"] {:extra-env env :out :discard :err :discard}))
(try
  (let [r (launch (str bin "/chrome-unified"))]
    (check "chrome-unified starts Chrome" (zero? (:exit r)) (:err r)))
  (check "Chrome holds the pipe's FIFOs" (wait-for #(devtools/held? pipe) 20000))
  (let [log (str tmp "/state/chrome-unified/autoload.log")
        done? #(and (fs/exists? log) (= (inc (count registry)) (count (re-seq #"loaded \(|Chrome loaded" (slurp log)))))]
    (check "ext-reload autoload loads the helper and every extension" (wait-for done? 60000)
           (when (fs/exists? log) (slurp log))))
  (let [xs (wait-for #(let [xs (installed)] (when (>= (count (filter (comp #{"development"} :installType) (vals xs))) (inc (count registry))) xs)) 20000)]
    (doseq [[nm _] registry
            :let [id (manifest-id (str tmp "/ext/" nm)) x (get xs id)]]
      (check (str nm " is loaded and enabled, id " id) (and x (:enabled x)) (pr-str xs))))
  (let [t (get-in (call "Target.createTarget" {:url "about:blank" :background true}) [:result :targetId])
        s (get-in (call "Target.attachToTarget" {:targetId t :flatten true}) [:result :sessionId])
        r (call "Runtime.evaluate" {:expression "navigator.webdriver" :returnByValue true} :session s)]
    (call "Target.closeTarget" {:targetId t})
    (check "a page in it has navigator.webdriver false" (false? (get-in r [:result :result :value])) (pr-str r)))
  (let [r (launch (str bin "/chrome-unified"))]
    (check "a second chrome-unified hands off" (zero? (:exit r)) (:err r))
    (check "the pipe still answers after the hand-off" (some? (call "Browser.getVersion" {} :timeout-ms 5000))))
  (check "the helper reaches this test's hub"
         (wait-for #(str/includes? (str (:body (try (http/get (str "http://127.0.0.1:" port "/status") {:headers {"x-ext-reload" "1"}}) (catch Exception _ nil)))) "\"helpers\":1") 30000))
  (let [r (run (str bin "/ext-reload") "cookie-autoaccept" "--no-build")]
    (check "ext-reload cookie-autoaccept reloads it" (and (zero? (:exit r)) (str/includes? (:out r) "reloaded Cookie autoaccept")) (str (:out r) (:err r))))
  (let [r (run (str bin "/ext-reload") "load" "cookie-autoaccept" "--no-build")]
    (check "ext-reload load cookie-autoaccept loads it over the pipe, no click"
           (and (zero? (:exit r)) (str/includes? (:out r) "Chrome loaded Cookie autoaccept")) (str (:out r) (:err r))))
  ;; T532: the profile keeps an extension's service worker from its first install; after a rebuild
  ;; and a Chrome restart, autoload must leave the new code running, its storage kept.
  (let [id (manifest-id (str tmp "/ext/vimium-cljs"))
        sw-eval (fn [expr]
                  (when-let [t (some #(when (and (= "service_worker" (:type %)) (str/starts-with? (:url %) (str "chrome-extension://" id))) (:targetId %))
                                     (get-in (call "Target.getTargets" {}) [:result :targetInfos]))]
                    (let [s (get-in (call "Target.attachToTarget" {:targetId t :flatten true}) [:result :sessionId])
                          r (call "Runtime.evaluate" {:expression expr :awaitPromise true :returnByValue true} :session s)]
                      (call "Target.detachFromTarget" {:sessionId s})
                      (get-in r [:result :result :value]))))
        log (str tmp "/state/chrome-unified/autoload.log")]
    (check "vimium-cljs keeps a value in chrome.storage.local"
           (wait-for #(= "kept" (sw-eval "chrome.storage.local.set({t532: 'kept'}).then(() => chrome.storage.local.get('t532')).then(r => r.t532)")) 20000))
    (check "reinstall! loads it fresh with its chrome.storage.local kept"
           (let [r (ext-reload/reinstall! pipe id (str tmp "/ext/vimium-cljs"))]
             (and (= id (:id r))
                  (wait-for #(= "kept" (sw-eval "chrome.storage.local.get('t532').then(r => r.t532)")) 20000)))
           (pr-str (sw-eval "chrome.storage.local.get(null).then(r => JSON.stringify(r))")))
    (call "Browser.close" {} :timeout-ms 5000)
    (wait-for #(empty? (chrome-pids)) 5000)
    (doseq [x (chrome-pids)] (p/sh "kill" (str x)))
    (check "Chrome closes" (wait-for #(and (empty? (chrome-pids)) (not (devtools/held? pipe))) 20000) (pr-str (chrome-pids)))
    (Thread/sleep 1500)
    (spit (str tmp "/ext/vimium-cljs/js/bg.js") "\nself.__t532 = 'rebuilt';\n" :append true)
    (fs/delete-if-exists log)
    (let [r (launch (str bin "/chrome-unified"))]
      (check "chrome-unified starts Chrome again on the same profile" (zero? (:exit r)) (:err r)))
    (check "autoload reinstalls the changed vimium-cljs and only it"
           (wait-for #(when (fs/exists? log)
                        (let [l (slurp log)]
                          (and (= (inc (count registry)) (count (re-seq #"loaded \(|Chrome loaded" l)))
                               (= 1 (count (re-seq #"reinstalled" l))) (re-find #"vimium-cljs reinstalled fresh" l))))
                     60000)
           (when (fs/exists? log) (slurp log)))
    (check "vimium-cljs's service worker runs the rebuilt code"
           (wait-for #(= "rebuilt" (sw-eval "self.__t532")) 20000) (pr-str (sw-eval "typeof self.__t532"))))
  (finally
    (p/destroy-tree hub)
    (let [pids (chrome-pids)]
      (doseq [x pids] (p/sh "kill" (str x)))
      (wait-for #(empty? (chrome-pids)) 10000)
      (doseq [x (chrome-pids)] (p/sh "kill" "-9" (str x))))
    (when-not (some #{"--keep"} *command-line-args*)
      (fs/delete-tree tmp)
      (fs/delete-tree pipe))))

(println (if (zero? @failures) "autoload-e2e: all passed" (str "autoload-e2e: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
