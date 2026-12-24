(ns varv.heavy-e2e
  "The phone's Heavy tab: headless Chrome with iPhone emulation opens it from
  More while real heavy commands (varv.heavy/wrap) hold and wait for throwaway
  laptop and builder locks in a hermetic root. It moves a waiter first, cancels
  one, stops the running one, and the commands themselves show what happened:
  who ran next and who never did. `snabb test:heavy-e2e` runs it; VARV_E2E_SHOTS
  names where its screenshots go."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.laptop-e2e :as laptop]))

(defn- walk
  "The tab's jobs through D; [[check passed? detail] ...]."
  [d shots]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-heavy-e2e"}))
        lock (heavy/lock-file)
        ran #(fs/exists? (fs/path dir (str "ran-" %)))
        start! (fn [lock who]
                 (let [proc (p/process {:out :discard :err :string :extra-env {"OBS_DIR" dir "VARV_PORT_FILE" (str (fs/path dir (str "super-" who) "repl.port")) "VARV_JOB" ""}}
                                       "bash" "-c" (heavy/wrap (str ": > " dir "/ran-" who "; cat # make test for " who) :who who :lock lock :timeout-s 600
                                                               :meminfo "/nonexistent" :requests (str dir "/none")))]
                   (hermetic/wait-for #(some (fn [e] (str/includes? (str (:who e) (:text e)) who)) (concat (heavy/running lock) (heavy/waiting lock))))
                   proc))
        port (+ 20000 (rand-int 20000))
        results (atom [])
        wait! (fn [js] (#'laptop/wait! d js))
        check! (fn [what v] (swap! results conj [what (boolean v) v]) v)
        shot! (fn [n] (try ((:shot d) (str (fs/path shots n))) (catch Exception _ nil)))
        ;; The queue as the page lists it: each place's Worker ids, top down.
        shows (fn [place & whos]
                (wait! (str "[...document.querySelectorAll('.heavy-place')][" place "] && [...[...document.querySelectorAll('.heavy-place')][" place "].querySelectorAll('.heavy-what b')].map(e => e.textContent).join() === '" (str/join "," whos) "'")))
        row (fn [who] (str "[...document.querySelectorAll('.heavy-item')].find(e => e.querySelector('b').textContent === '" who "')"))
        press! (fn [who label]
                 (wait! (str "!!" (row who)))
                 ((:eval d) (str (row who) ".querySelector('.heavy-row').click()"))
                 (wait! (str "!!" (row who) ".querySelector('.heavy-actions')"))
                 (shot! (str (str/lower-case (first (str/split label #" "))) "-" who ".png"))
                 ((:eval d) (str "[..." (row who) ".querySelectorAll('.heavy-act')].find(e => e.textContent === '" label "').click()")))
        exit-of #(let [r (deref % 20000 nil)] [(:exit r) (str/includes? (str (:err r)) heavy/cancelled-line)])
        stop (atom nil)
        procs (atom {})]
    (try
      (doseq [w ["W1" "W2" "W3" "W4"]] (swap! procs assoc w (start! lock w)))
      (doseq [w ["W5" "W6"]] (swap! procs assoc w (start! (heavy/builder-lock-file lock) w)))
      (reset! stop (#'laptop/serve! port))
      ((:go d) (str "http://127.0.0.1:" port "/"))
      (wait! "!!document.querySelector('.dock')")
      ((:eval d) "[...document.querySelectorAll('.dock-tab')].find(e => e.textContent.trim() === 'More').click()")
      (check! "More lists Heavy" (wait! "!!document.querySelector('.sheet-row[href=\"#heavy\"]')"))
      (shot! "0-more.png")
      ((:eval d) "document.querySelector('.sheet-row[href=\"#heavy\"]').click()")
      (check! "the laptop's queue, in order" (shows 0 "W1" "W2" "W3" "W4"))
      (check! "the builder's queue" (shows 1 "W5" "W6"))
      (check! "no row runs off the page" (wait! "document.querySelector('.heavy .thread').scrollWidth <= innerWidth"))
      (shot! "1-heavy.png")
      (press! "W4" "First")
      (check! "W4 moved first" (shows 0 "W1" "W4" "W2" "W3"))
      (press! "W2" "Down")
      (check! "W2 moved down" (shows 0 "W1" "W4" "W3" "W2"))
      (press! "W2" "Up")
      (check! "and up again" (shows 0 "W1" "W4" "W2" "W3"))
      (press! "W2" "Cancel")
      (check! "W2 is gone" (shows 0 "W1" "W4" "W3"))
      (check! "its command gave up, saying the person cancelled it" (= [75 true] (exit-of (@procs "W2"))))
      (press! "W1" "Stop this job")
      (check! "W1 stopped and W4, moved first, runs" (shows 0 "W4" "W3"))
      (check! "W1's command says the person stopped it" (= [75 true] (exit-of (@procs "W1"))))
      (check! "W4 runs, not W3 or the cancelled W2" (= [true false false] (mapv ran ["W4" "W3" "W2"])))
      (press! "W6" "Cancel")
      (check! "the builder's waiter is cancelled too" (shows 1 "W5"))
      (check! "with its command" (= [75 true] (exit-of (@procs "W6"))))
      ;; The page is a moment old when W3 ends under it.
      (wait! (str "!!" (row "W3")))
      ((:eval d) (str (row "W3") ".querySelector('.heavy-row').click()"))
      (wait! (str "!!" (row "W3") ".querySelector('.heavy-actions')"))
      ((:eval d) "(fetch('/api/heavy').then(r => r.json()).then(h => { window.stale = h.places[0].waiting[0] }), true)")
      (check! "W3 waits, by its id" (wait! "window.stale?.who === 'W3' && !!window.stale.id"))
      (p/destroy-tree (@procs "W3"))
      @(@procs "W3")
      ((:eval d) (str "[...(" (row "W3") ")?.querySelectorAll('.heavy-act') || []].find(e => e.textContent === 'Cancel')?.click()"))
      (check! "a job that is gone leaves the page, whatever was pressed" (shows 0 "W4"))
      ((:eval d) "(fetch('/api/heavy/cancel', {method: 'POST', headers: {'Content-Type': 'application/json'}, body: JSON.stringify({place: 'laptop', id: window.stale.id})}).then(async r => { window.refused = [r.status, (await r.json()).error] }), true)")
      (check! "cancelling it is refused, in words" (wait! "window.refused?.[0] === 409 && window.refused[1].startsWith('It no longer waits')"))
      (shot! "2-after.png")
      @results
      (finally
        (when @stop (@stop))
        (run! p/destroy-tree (vals @procs))
        (fs/delete-tree dir)))))

(defn- walk-all! []
  (let [shots (or (System/getenv "VARV_E2E_SHOTS") (str (fs/create-temp-dir {:prefix "varv-heavy-e2e-shots"})))
        d (#'laptop/chrome)
        failed (atom 0)]
    (fs/create-dirs shots)
    (try
      (println "Chrome (iPhone emulation)")
      (doseq [[what ok v] (walk d shots)]
        (when-not ok (swap! failed inc))
        (println (if ok "  ok  " "  FAIL") what (if ok "" (pr-str v))))
      (catch Exception e
        (swap! failed inc)
        (println "  FAIL stopped:" (pr-str e)))
      (finally ((:close d))))
    (println "screenshots:" shots)
    @failed))

(defn -main [& _]
  (let [failed (promise)]
    (hermetic/fixture #(deliver failed (walk-all!)))
    (System/exit (if (zero? @failed) 0 1))))
