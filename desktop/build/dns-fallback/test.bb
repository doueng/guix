(require '[babashka.fs :as fs] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(load-file (str root "/desktop/bin/dns-fallback"))

(defn run-probes [probes]
  (reductions step {} probes))

(def results
  [["Cloudflare answering keeps Cloudflare"
    (= :cloudflare (:mode (last (run-probes [:ok :ok]))))]
   ["one miss does not fall back"
    (= :cloudflare (:mode (last (run-probes [:ok :silent]))))]
   ["two misses in a row fall back to the network"
    (= [:cloudflare :cloudflare :network] (map :mode (rest (run-probes [:ok :silent :silent]))))]
   ["an interceptor counts as a miss and is named"
    (= {:mode :network :why :refused} (select-keys (last (run-probes [:refused :refused])) [:mode :why]))]
   ["one answer restores Cloudflare"
    (= :cloudflare (:mode (last (run-probes [:silent :silent :ok]))))]
   ["a hold keeps the network's resolver even when Cloudflare answers"
    (= :network (:mode (step {:mode :cloudflare :hold? true} :ok)))]
   ["the fall-back notification says why and where lookups go"
    (let [[title body] (message :network {:why :silent :network "IBMGuest" :servers ["9.0.208.104"]})]
      (and (str/includes? title "network's resolver")
           (str/includes? body "do not answer") (str/includes? body "on IBMGuest")
           (str/includes? body "9.0.208.104")))]
   ["the return notification names Cloudflare"
    (= "DNS: back on Cloudflare" (first (message :cloudflare {})))]
   ["the query asks whoami.cloudflare in class CH, length-prefixed"
    (let [b (vec (map #(bit-and % 0xff) (query-bytes "whoami.cloudflare" 16 3)))]
      (and (= (- (count b) 2) (+ (* 256 (b 0)) (b 1))) (= [0 16 0 3] (subvec b (- (count b) 4)))))]
   ["a reply's code and answer count are read from its header"
    (= {:rcode 5 :answers 0} (reply-header (byte-array (map unchecked-byte [0x42 0x42 0x81 0x85 0 1 0 0 0 0 0 0]))))]
   ["notify-replace falls back to an executable sibling binary when absent from PATH"
    (let [b (notify-replace-bin {:paths []})]
      (and (str/ends-with? b "/notify-replace") (fs/executable? b)))]
   ["notify-replace prefers a PATH override when present"
    (let [tmp (fs/create-temp-dir {:prefix "dns-fallback-test-"})
          stub (str tmp "/notify-replace")]
      (try
        (spit stub "#!/bin/sh\n")
        (fs/set-posix-file-permissions stub "rwxr-xr-x")
        (= stub (notify-replace-bin {:paths [(str tmp)]}))
        (finally (fs/delete-tree tmp))))]])

(doseq [[label ok] results] (println (if ok "ok  " "FAIL") label))
(System/exit (if (every? second results) 0 1))
