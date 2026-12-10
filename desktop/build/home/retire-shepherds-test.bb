#!/usr/bin/env snabb
;; desktop/build/home/retire-shepherds.scm against real Shepherds, as at a
;; quick re-login (T312): the previous login's Shepherd still runs a service
;; that unlinks its socket file when it stops, as pipewire does, when the new
;; login's Shepherd starts the same service on the same XDG_RUNTIME_DIR.
;;
;;   bb desktop/build/home/retire-shepherds-test.bb [HOME]
;;
;; TODO(T315): elogind linger (Guix bug 76998, PR 12720) makes this
;; unnecessary; see docs/shepherd-multi-login.html, then remove with
;; retire-shepherds.scm and its checks.edn commands.
;;
;; Without HOME the new Shepherd loads a retire service written here the way
;; modules/engstrand/features/shepherd.scm writes it; with HOME, a built Home
;; such as ~/.guix-home or make build NAME=home's output, it loads that Home's
;; own retire-stale-shepherds service file.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(import '[java.net UnixDomainSocketAddress StandardProtocolFamily]
        '[java.nio.channels SocketChannel])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def retire-scm (str root "/desktop/build/home/retire-shepherds.scm"))
(def home (some-> (first *command-line-args*) fs/canonicalize str))
(def dir (str (fs/create-temp-dir {:prefix "retire-shepherds-test-"})))
(def failures (atom 0))
(def started (atom []))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn shepherd-bin []
  (or (when home
        (re-find #"/gnu/store/[^\s\"]+/bin/shepherd" (slurp (str home "/on-first-login"))))
      (str (fs/which "shepherd"))))

;; Binds a Unix socket at its argument and, on SIGTERM, deletes that path and
;; exits, as pipewire does with pipewire-0.
(def holder-scm (str dir "/holder.scm"))
(spit holder-scm "
(define path (cadr (command-line)))
(define s (socket PF_UNIX SOCK_STREAM 0))
(false-if-exception (delete-file path))
(bind s AF_UNIX path)
(listen s 5)
(sigaction SIGTERM (lambda _ (usleep 200000) (false-if-exception (delete-file path)) (primitive-exit 0)))
(let loop () (sleep 1) (loop))
")

(defn holder-service [path]
  (format "(service '(holder) #:start (make-forkexec-constructor (list %s \"--no-auto-compile\" %s %s)) #:stop (make-kill-destructor))"
          (pr-str (str (fs/which "guile"))) (pr-str holder-scm) (pr-str path)))

;; The retire service as modules/engstrand/features/shepherd.scm defines it.
(defn local-retire-file []
  (let [f (str dir "/retire-service.scm")]
    (spit f (str "(use-modules (ice-9 textual-ports) (srfi srfi-1))
(service '(retire-stale-shepherds)
  #:one-shot? #t
  #:start (begin
            (when (and (getenv \"XDG_RUNTIME_DIR\")
                       (any (lambda (arg) (string-suffix? \"/bin/shepherd\" arg))
                            (string-split (call-with-input-file \"/proc/self/cmdline\" get-string-all) #\\nul)))
              ((primitive-load " (pr-str retire-scm) ") (getenv \"XDG_RUNTIME_DIR\")))
            (const #t)))
"))
    f))

(defn home-retire-file []
  (let [conf (re-find #"/gnu/store/[^\s\"]+-shepherd\.conf" (slurp (str home "/on-first-login")))]
    (re-find #"/gnu/store/[^\s\"']+-shepherd-retire-stale-shepherds\.scm" (slurp conf))))

(defn shepherd! [run conf-text]
  (let [conf (str run "/conf-" (count @started) ".scm")]
    (spit conf conf-text)
    (let [proc (p/process [(shepherd-bin) "--socket" (str run "/herd-" (count @started))
                           "--config" conf "--logfile" (str run "/shepherd-" (count @started) ".log")]
                          {:extra-env {"XDG_RUNTIME_DIR" run "XDG_STATE_HOME" run}
                           :out :discard :err :discard})]
      (swap! started conj proc)
      proc)))

(defn alive? [proc] (.isAlive (:proc proc)))

(defn wait-until [f ms]
  (loop [n (quot ms 100)]
    (cond (f) true
          (pos? n) (do (Thread/sleep 100) (recur (dec n)))
          :else false)))

(defn connectable? [path]
  (try (with-open [_ (SocketChannel/open (UnixDomainSocketAddress/of path))] true)
       (catch Exception _ false)))

(defn run-dir []
  (let [run (str (fs/create-temp-dir {:path dir :prefix "run-"}))]
    (fs/set-posix-file-permissions run "rwx------")
    run))

(try
  (let [run (run-dir)
        other (run-dir)
        sock (str run "/pipewire-0")
        start-holder (fn [retire]
                       (str "(register-services (list "
                            (when retire (str "(primitive-load " (pr-str retire) ") "))
                            (holder-service sock) "))\n"
                            "(start-in-the-background '(" (when retire "retire-stale-shepherds ") "holder))\n"))
        old (shepherd! run (start-holder nil))
        _ (check "the previous login's Shepherd holds the socket" (wait-until #(connectable? sock) 10000))
        bystander (shepherd! other (start-holder nil))
        retire (if home (home-retire-file) (local-retire-file))
        _ (check (str "retire service file " retire) (and retire (fs/exists? retire)))
        new (shepherd! run (start-holder retire))]
    (check "the previous login's Shepherd exits" (wait-until #(not (alive? old)) 15000))
    (check "the new login's service owns the socket after the old one stopped"
           (wait-until #(connectable? sock) 10000))
    (Thread/sleep 1000)
    (check "and still does a second later" (and (fs/exists? sock) (connectable? sock)))
    (check "the new login's Shepherd runs on" (alive? new))
    (check "a Shepherd on another XDG_RUNTIME_DIR is left alone" (alive? bystander)))
  (finally
    (doseq [proc (reverse @started)]
      (when (alive? proc)
        (p/sh "kill" "-TERM" (str (.pid (:proc proc))))
        (deref proc 10000 nil)))
    (fs/delete-tree dir)))

(println (if (zero? @failures) "retire-shepherds-test: all passed"
             (str "retire-shepherds-test: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
