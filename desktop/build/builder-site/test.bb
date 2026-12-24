#!/usr/bin/env snabb
;; The builder's status server: the facts it reads from a fake builder (a
;; /proc, passwd, build logs and prebuild state laid out in a temp dir) and
;; what it serves over HTTP.
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[cheshire.core :as json]
         '[clojure.test :refer [deftest is run-tests]])
(load-file (str (fs/parent *file*) "/status.bb"))
(alias 's 'builder-site)

(def now-ms 1797500000000)

(defn put! [dir rel text]
  (let [f (fs/path dir rel)] (fs/create-dirs (fs/parent f)) (spit (str f) text) (str f)))

(defn proc! [dir pid uid & argv]
  (put! dir (str "proc/" pid "/cmdline") (apply str (map #(str % "\u0000") argv)))
  (put! dir (str "proc/" pid "/status") (str "Name:\tx\nUid:\t" uid "\t" uid "\t" uid "\t" uid "\n")))

(defn log! [dir hash2 rest age-s]
  (let [f (put! dir (str "drvs/" hash2 "/" rest) "")]
    (fs/set-last-modified-time f (java.nio.file.attribute.FileTime/fromMillis (- now-ms (* 1000 age-s))))))

(def daemon "/gnu/store/4pvx9wbgq2lpc7c7lv9kdawiha3gwhbs-guix-1.5.0/bin/guix-daemon")

(defn fake-builder
  "A builder mid-afternoon: the daemon, one offload session and one from
  guix publish, two builds running, and a prebuild that failed on tern."
  [d]
  (put! d "passwd" "root:x:0:0::/root:/bin/sh\noffload:x:1000:998::/home/offload:/bin/sh\nguix-publish:x:980:980::/var/empty:/bin/nologin\nguixbuilder01:x:990:30000::/var/empty:/bin/nologin\nguixbuilder02:x:991:30000::/var/empty:/bin/nologin\n")
  (put! d "proc/loadavg" "5.10 3.00 2.00 3/240 999\n")
  (put! d "proc/uptime" "864000.55 100.0\n")
  (put! d "proc/meminfo" "MemTotal:        7925760 kB\nMemFree:  1 kB\nMemAvailable:    6144000 kB\n")
  (put! d "proc/sys/kernel/hostname" "guix-builder\n")
  (proc! d 1 0 "/gnu/store/x-shepherd/bin/shepherd")
  (proc! d 100 0 daemon "--build-users-group" "guixbuild" "--max-silent-time" "3600")
  ;; a session overwrites argv[1] with its client's pid and blanks the rest of it
  (proc! d 200 0 daemon "300" "" "guixbuild" "--max-silent-time" "3600")
  (proc! d 300 1000 "/gnu/store/x-guix/bin/guix" "repl" "-t" "machine")
  (proc! d 210 0 daemon "310" "" "guixbuild")
  (proc! d 310 980 "/gnu/store/x-guix/libexec/guix/guile" "/gnu/store/x-guix/bin/guix" "publish" "-p" "8080")
  (proc! d 400 990 "make" "-j4")
  (proc! d 401 990 "cc" "x.c")
  (proc! d 402 991 "zig" "build")
  (proc! d 500 0 "/gnu/store/x-tailscale/bin/tailscaled" "--state=/var/lib/tailscale.state")
  (fs/create-dirs (fs/path d "proc/self"))
  (log! d "2v" "jc6b1xzzcpr5np3ay2fc20j07fslil-tern-0.1.0.drv.gz" 600)
  (log! d "hr" "3z5mw7r8zj3x0wra1afpb61dyxjrhl-segel-0.1.0.drv.gz" 30)
  (log! d "gg" "dvhlq4xbmhyydqx7bn1bz286hfwyjc-segel-0.1.0.drv.gz" 9000)
  (log! d "20" "rpaa05ylsq4qwss13d4xjah9dl1x2p-segel-tools-1.0.drv.gz" 10)
  (log! d "20" "README" 5)
  (put! d "prebuild/status.edn"
        (pr-str {:state :failed :rev "13a75068e81849880099b3deaf6fed2f63698578" :started "s" :finished "f"
                 :error (str (apply str (repeat 400 "x"))
                             " guix repl: error: build of `/gnu/store/2vjc6b1xzzcpr5np3ay2fc20j07fslil-tern-0.1.0.drv' failed")}))
  (put! d "prebuild/live-checkouts.lock"
        (str ";; comment (checkout (name \"fake\"))\n"
             "(checkout (name \"segel\") (commit \"bef3ea63c03bb65a7f70843817c8e42940504701\") (sha256 \"06r\"))\n"
             "(checkout (name \"tern\") (commit \"9d5877c16f0c42d21152501c6c217ef59fca044e\") (sha256 \"0q9\"))\n"
             "(checkout (name \"snabb\") (commit \"485daf755cbf072b81229a1977972104b7e23210\") (sha256 \"1ij\"))\n"))
  (fs/create-dirs (fs/path d "store"))
  {:proc (str d "/proc") :passwd (str d "/passwd") :drvs (str d "/drvs")
   :prebuild (str d "/prebuild") :store (str d "/store")})

(defn with-builder [f]
  (let [d (str (fs/create-temp-dir {:prefix "builder-site-test-"}))]
    (try (f (s/status (fake-builder d) now-ms)) (finally (fs/delete-tree d)))))

(deftest reads-the-machine
  (with-builder
    (fn [st]
      (is (= "guix-builder" (:host st)))
      (is (= 1797500000 (:now st)))
      (is (= 864000 (:uptime_s st)))
      (is (= [5.1 3.0 2.0] (:load st)))
      (is (= {:total 7740 :available 6000} (:mem_mb st)))
      (is (pos? (:size (:store_mb st)))))))

(deftest reads-daemon-sessions-and-builds
  (with-builder
    (fn [st]
      (is (= {"guix-daemon" true "guix-publish" true "bazel-cache" false "tailscaled" true} (:services st)))
      (is (= {:offload 1 :prebuild 0 :other 1} (:sessions st)))
      (is (= 2 (:builders st)) "two build users, three processes"))))

(deftest reads-build-logs-newest-first
  (with-builder
    (fn [st]
      (is (= [{:name "segel-tools-1.0" :age_s 10} {:name "segel-0.1.0" :age_s 30}
              {:name "tern-0.1.0" :age_s 600} {:name "segel-0.1.0" :age_s 9000}]
             (:recent st))))))

(deftest reads-the-prebuild-and-its-projects
  (with-builder
    (fn [st]
      (is (= "failed" (get-in st [:prebuild :state])))
      (is (= 300 (count (get-in st [:prebuild :error]))) "the error's end, where the failed derivation is")
      (is (re-find #"tern-0.1.0.drv' failed$" (get-in st [:prebuild :error])))
      (is (= [{:name "segel" :commit "bef3ea63c03b" :log_age_s 30 :named_in_error false}
              {:name "tern" :commit "9d5877c16f0c" :log_age_s 600 :named_in_error true}
              {:name "snabb" :commit "485daf755cbf" :log_age_s -1 :named_in_error false}]
             (:projects st))
          "segel-tools is not segel; a comment pins nothing"))))

(deftest a-builder-with-no-prebuild
  (is (= {:state "none"} (s/prebuild-status nil)))
  (is (= {:state "none"} (s/prebuild-status "{:unclosed")))
  (is (= [] (s/pins nil))))

(deftest serves-the-page-and-the-facts
  (let [d (str (fs/create-temp-dir {:prefix "builder-site-test-"}))
        page (put! d "index.html" "<html>the page</html>")
        calls (atom 0)
        stop (s/serve! {:port 0 :page page :facts (fn [] (swap! calls inc) {:host "guix-builder" :n @calls})})
        port (:local-port (meta stop))
        url (fn [path] (str "http://127.0.0.1:" port path))
        fetch (fn [path] (http/get (url path) {:throw false}))]
    (try
      (is (= "<html>the page</html>" (:body (fetch "/"))))
      (let [r (fetch "/status.json")]
        (is (= 200 (:status r)))
        (is (= "no-store" (get-in r [:headers "cache-control"])))
        (is (= {"host" "guix-builder" "n" 1} (json/parse-string (:body r)))))
      (is (= 1 (get (json/parse-string (:body (fetch "/status.json"))) "n")) "cached within 5 s")
      (is (= 404 (:status (fetch "/etc/passwd"))))
      (is (= 405 (:status (http/post (url "/status.json") {:throw false}))))
      (finally (stop) (fs/delete-tree d)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
