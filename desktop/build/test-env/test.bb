#!/usr/bin/env snabb
;; desktop/lib/test_env.clj: whatever env a test inherits, isolate leaves no
;; variable naming a live socket, dir or display, and flatpak-env keeps the
;; session runtime dir while pinning the test display absolutely. The socket
;; check binds real unix sockets, since sun_path's limit only shows at bind.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[test-env :as te])
(import '[java.net UnixDomainSocketAddress StandardProtocolFamily] '[java.nio.channels ServerSocketChannel])

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 200))
(defn check [name p]
  (let [r (tc/quick-check trials p :seed seed)]
    (when-not (:pass? r) (println name "seed" seed (pr-str (:shrunk r))))
    (:pass? r)))

(def live-values ["/run/roder.sock" "/run/user/1000" "/run/user/1000/segel-wayland-2.sock" "wayland-2" ":0" "3"])
(def managed (concat (keys te/socket-vars) (keys te/dir-vars) te/display-vars ["XDG_RUNTIME_DIR"]))
(def other-var (gen/such-that #(not (some #{%} managed)) (gen/fmap #(str "V_" %) gen/string-alpha-numeric)))
(def base-env-gen
  (gen/let [live (gen/map (gen/elements managed) (gen/elements live-values))
            other (gen/map other-var gen/string-ascii {:max-elements 6})]
    (merge other live)))

(def t (te/scratch! "test-env-test"))

(deftest isolate-points-every-managed-variable-into-scratch
  (is (check "isolate"
             (prop/for-all [base base-env-gen]
               (let [env (te/isolate base t)
                     rt (:runtime t)]
                 (and (= rt (env "XDG_RUNTIME_DIR"))
                      (not-any? #(contains? env %) te/display-vars)
                      (every? #(str/starts-with? (env %) (str rt "/")) (concat (keys te/socket-vars) (keys te/dir-vars)))
                      (= (apply dissoc base managed) (apply dissoc env managed))))))))

;; The scratch dir as XDG_RUNTIME_DIR would hide the document portal from
;; Chrome, so flatpak-env refuses it however it is spelled.
(deftest flatpak-env-is-session-dir-plus-absolute-test-display
  (is (check "flatpak-env"
             (prop/for-all [name (gen/fmap #(str "wayland-" %) gen/nat)
                            absolute? gen/boolean
                            session (gen/elements ["/run/user/1000" (:runtime t) (str (:runtime t) "/")
                                                   (str (:runtime t) "/../run") (str (:root t) "/other")])]
               (let [display (if absolute? (str (:runtime t) "/" name) name)
                     scratch? (= (str (fs/normalize session)) (:runtime t))
                     env (try (te/flatpak-env t session display) (catch clojure.lang.ExceptionInfo _ :refused))]
                 (if scratch?
                   (= :refused env)
                   (and (= session (env "XDG_RUNTIME_DIR"))
                        (= (str (:runtime t) "/" name) (env "WAYLAND_DISPLAY")))))))))

(deftest scratch-sockets-bind-and-runtime-is-private
  (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions (:runtime t)))))
  (doseq [v (keys te/socket-vars) :let [p (te/path t v)]]
    (fs/create-dirs (fs/parent p))
    (with-open [ch (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
      (.bind ch (UnixDomainSocketAddress/of ^String p))
      (is (fs/exists? p) v)))
  (is (thrown? clojure.lang.ExceptionInfo (te/scratch! (apply str (repeat 120 "x"))))
      "a socket path past sun_path is refused at scratch!, not at the daemon's bind"))

;; eventually returns F's own first truthy value and stops there; a bound that
;; runs out still tries F once, however late the process is scheduled.
(deftest eventually-returns-the-first-truthy-value
  (is (let [r (tc/quick-check 30
                (prop/for-all [late (gen/choose 0 4) v gen/nat]
                  (let [calls (atom 0)
                        got (te/eventually #(when (> (swap! calls inc) late) [v]))]
                    (and (= [v] got) (= (inc late) @calls))))
                :seed seed)]
        (when-not (:pass? r) (println "eventually seed" seed (pr-str (:shrunk r))))
        (:pass? r)))
  (is (nil? (te/eventually (constantly nil) 0)))
  (is (= :now (te/eventually (constantly :now) 0))))

;; isPresent alone also holds for a killed process that init has yet to reap.
(defn running? [pid]
  (let [h (java.lang.ProcessHandle/of pid)]
    (and (.isPresent h) (.isAlive (.get h)))))

;; A tree whose members write until killed: once stop! returns none of them is
;; left, so the dir can be deleted at any size of the tree. The
;; writers do end after a minute or so, in case stop! is broken.
(deftest stop-ends-the-whole-tree-before-it-returns
  (is (let [r (tc/quick-check 8
                (prop/for-all [writers (gen/choose 1 6) deaf? gen/boolean]
                  (let [d (str (fs/create-dirs (str (:root t) "/w" (random-uuid))))
                        w (str (when deaf? "trap '' TERM; ") "i=0; while [ $i -lt 3000000 ]; do i=$((i+1)); echo > " d "/$1-$$-$((i%9)); done")
                        proc (p/process {:out :discard :err :discard} "sh" "-c"
                                        (str (str/join " " (for [n (range writers)] (str "sh -c \"$0\" w " n " &"))) " wait") w)]
                    (te/eventually #(= writers (count (distinct (map (fn [f] (first (str/split (str (fs/file-name f)) #"-"))) (fs/list-dir d))))))
                    (te/stop! proc 200)
                    (let [pids (distinct (map (fn [f] (parse-long (second (str/split (str (fs/file-name f)) #"-")))) (fs/list-dir d)))]
                      (fs/delete-tree d)
                      (and (= writers (count pids))
                           (not-any? running? pids)))))
                :seed seed)]
        (when-not (:pass? r) (println "stop! seed" seed (pr-str (:shrunk r)) (:result r)))
        (:pass? r))))

(deftest free-ports-bind-and-listening-tells-listen-from-bind
  (dotimes [_ 50]
    (with-open [s (java.net.ServerSocket. (te/free-port) 1 (java.net.InetAddress/getLoopbackAddress))]
      (is (.isBound s))))
  (let [p (str (:runtime t) "/listen.sock")]
    (is (not (te/listening? p)) "no file")
    (with-open [ch (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
      (.bind ch (UnixDomainSocketAddress/of ^String p))
      (is (te/listening? p)))
    (is (fs/exists? p))
    (is (not (te/listening? p)) "a socket file whose daemon is gone")))

(deftest portal-free-dbus-config-excludes-document-portal
  (let [d1 (str (:root t) "/dbus-none")
        d2 (str (:root t) "/dbus-flatpak")
        c1 (te/write-portal-free-dbus-config! d1)
        c2 (te/write-portal-free-dbus-config! d2 {:flatpak-portal? true})
        s1 (set (map #(str (fs/file-name %)) (fs/list-dir (str d1 "/dbus/services"))))
        s2 (set (map #(str (fs/file-name %)) (fs/list-dir (str d2 "/dbus/services"))))]
    (is (fs/exists? c1))
    (is (fs/exists? c2))
    (is (not (contains? s1 "org.freedesktop.portal.Documents.service")))
    (is (not (contains? s2 "org.freedesktop.portal.Documents.service")))
    (is (not (contains? s1 "org.freedesktop.portal.Flatpak.service")))
    (is (not-any? te/portal-service? s1))))

(println "test-env PBT seed" seed)
(let [{:keys [fail error]} (try (run-tests) (finally (te/cleanup! t)))]
  (System/exit (if (pos? (+ fail error)) 1 0)))
