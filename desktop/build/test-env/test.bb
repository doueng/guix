#!/usr/bin/env snabb
;; desktop/lib/test_env.clj: whatever env a test inherits, isolate leaves no
;; variable naming a live socket, dir or display, and flatpak-env keeps the
;; session runtime dir while pinning the test display absolutely. The socket
;; check binds real unix sockets, since sun_path's limit only shows at bind.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[clojure.string :as str]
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

(println "test-env PBT seed" seed)
(let [{:keys [fail error]} (try (run-tests) (finally (te/cleanup! t)))]
  (System/exit (if (pos? (+ fail error)) 1 0)))
