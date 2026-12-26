(ns checks.live-paths
  "lint step live-paths: Zig and Clojure code may not spell a live system path,
  a string literal starting /run/ or /sys/fs/bpf/, outside `allow`. Such a literal
  is how tests and Workers kept reaching the live session: a default socket
  nobody overrode. Code asks the owner instead, session/runtime-dir
  or an env override set by test-env/isolate, and new owners join `allow` with
  their reason. The immutable Guix profile paths in `system-prefixes` are not
  live state and stay allowed."
  (:require [clojure.string :as str]))

(def literal #"\"(/run/|/sys/fs/bpf/)[^\"]*\"")
(def varv-state-literal #"\"[^\"]*\.local/(?:share|state)/(?:varv|bbh)(?:/[^\"]*)?\"")

(def system-prefixes
  "Read-only Guix system paths: a test reading them cannot disturb the session."
  ["/run/current-system" "/run/booted-system" "/run/setuid-programs" "/run/privileged"])

(def allow
  "Files that may spell a live path, by tracked path or a dir ending in /, and why."
  {"desktop/lib/session.clj" "the one place that names logind's /run/user/<uid>"
   "desktop/build/root-helper/src/" "root-helper's own run dir and BPF pins; its Shepherd service runs it with them"
   "desktop/build/biogate/src/" "biogate's and cap-execd's own sockets, each overridable by flag"
   "desktop/build/beatdrop/pw/src/main.zig" "beatdropd's own socket default"
   "desktop/build/roder/src/daemon.zig" "roder's own socket, and the owner's ring it opens as root"
   "desktop/build/roder/src/client.zig" "the client default behind RODER_SOCKET"
   "desktop/build/j313-sched/src/abi.zig" "j313-sched's pin dir, the ABI every reader shares"
   "desktop/build/obs-sampler/src/sched_policy.zig" "reads j313's policy map at its pinned path"
   "desktop/bin/dmabuf-snapshot" "root-helper's request dir, overridable by ROOT_HELPER_RUN"
   "desktop/bin/system-hud" "root-helper's request dir, overridable by SYSTEM_HUD_REQUESTS"
   "desktop/bin/touchid-prep" "reads biogate's pubkey and the firmware calibration, never writes"
   "desktop/build/switch/switch.bb" "checks biogate and cap-execd sockets exist before a switch"
   "desktop/build/j313-sched/bench.bb" "asks root-helper, the live service under benchmark"
   "desktop/build/keybindings/cmd-w-e2e.bb" "mounts a stand-in over /run/roder.sock in its own namespace"
   "desktop/build/root-helper/test.bb" "joins every path onto a scratch root"
   "desktop/build/biogate/test.bb" "joins every path onto a scratch root"
   "desktop/build/greeter/greetd-start-test.bb" "joins every path onto a scratch root"
   "desktop/lib/disk_prune.clj" "prunes zig caches in both legacy bbh and migrated varv workspace trees"
   "desktop/build/disk-prune/test.bb" "fixture paths for disk-prune tests, never live state"
   "desktop/build/stale/test.bb" "fixture data, never opened"
   "desktop/build/switch/test.bb" "fixture data, never opened"
   "desktop/build/yt-play/test.clj" "fixture data, never opened"
   "desktop/build/test-env/test.bb" "live values fed to isolate, which must replace them"
   "desktop/build/checks/live-paths-test.bb" "plants literals for this step to find"})

(defn code-file?
  "Whether F, with FIRST-LINE, is Zig or Clojure code this step reads."
  [f first-line]
  (boolean (or (re-find #"\.(zig|clj|cljs|cljc|bb)$" f)
               (re-find #"^#!.*\b(bb|snabb)\b" (str first-line)))))

(defn- allowed-file? [f]
  (some (fn [[k _]] (if (str/ends-with? k "/") (str/starts-with? f k) (= f k))) allow))

(defn- system-path? [lit]
  (some #(or (= lit %) (str/starts-with? lit (str % "/"))) system-prefixes))

(defn hits
  "[line literal] for each live-path literal in TEXT. A literal of the bare run
  segment joins it onto another root, which is not a live path."
  [text]
  (for [[i line] (map-indexed vector (str/split-lines text))
        :when (not (re-find #"^\s*(;|//)" line))
        [m] (re-seq literal line)
        :let [lit (subs m 1 (dec (count m)))]
        :when (not (or (= "/run/" lit) (system-path? lit)))]
    [(inc i) lit]))

(defn state-hits
  "[line literal] for each hardcoded .local/(share|state)/(varv|bbh) literal in TEXT."
  [text]
  (for [[i line] (map-indexed vector (str/split-lines text))
        :when (not (re-find #"^\s*(;|//)" line))
        m (re-seq varv-state-literal line)]
    [(inc i) (subs m 1 (dec (count m)))]))

(defn problems
  "Lint lines for FILES, a map of tracked path to [first-line text-fn]."
  [files]
  (concat
   (for [[f [first-line text]] (sort-by key files)
         :when (and (code-file? f first-line) (not (allowed-file? f)))
         :let [body (text)]
         [_ msg] (sort-by first
                          (concat
                           (for [[n lit] (hits body)]
                             [n (str f ":" n ": live path " (pr-str lit)
                                     "; take it from session/runtime-dir or an env override (desktop/lib/test_env.clj),"
                                     " or list the file in checks.live-paths/allow with why it owns the path")])
                           (for [[n lit] (state-hits body)]
                             [n (str f ":" n ": hardcoded varv/bbh state path " (pr-str lit)
                                     "; resolve through varv.sysenv/app-dir (or VARV_SUPER_DIR / XDG_*),"
                                     " or list the file in checks.live-paths/allow with why it owns the path")])))]
     msg)
   (for [k (sort (keys allow))
         :when (not-any? #(if (str/ends-with? k "/") (str/starts-with? % k) (= % k)) (keys files))]
     (str "checks.live-paths/allow names " k ", which no tracked file matches; remove it"))))
