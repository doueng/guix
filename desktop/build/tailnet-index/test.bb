;; The tailnet index (T481): build the page and the probe from
;; modules/engstrand/features/tailnet-index.scm, check the page carries every
;; site, then run the probe into a temp dir and check it wrote a code for
;; each site's URL. Needs the tailnet up for the codes to be 200s, but only
;; checks that each URL got an answer slot.
(require '[babashka.process :refer [shell]]
         '[babashka.fs :as fs]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(defn fail [& msg] (binding [*out* *err*] (apply println "FAIL" msg)) (System/exit 1))

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))

(let [[page probe] (-> (shell {:dir root :out :string}
                              "guix" "build" "-L" "modules"
                              "-e" "(@@ (engstrand features tailnet-index) %index-html)"
                              "-e" "(@@ (engstrand features tailnet-index) %probe)")
                       :out str/split-lines)
      html (slurp page)
      [_ embedded] (re-find #"(?s)id=\"site-list\" type=\"application/json\">(.*?)</script>" html)
      sites (some-> embedded (json/parse-string true))]
  (when-not (seq sites) (fail "no site list in" page))
  (when (str/includes? html "@SITES@") (fail "placeholder left in" page))
  (doseq [{:keys [name url description backend] :as s} sites]
    (when-not (and (seq name) (seq description) (seq backend)
                   (re-matches #"https://[a-z0-9-]+\.tailbf68ad\.ts\.net(:\d+)?/" url))
      (fail "bad site" s)))
  (when-not (apply distinct? (map :url sites)) (fail "duplicate URL"))
  (let [dir (str (fs/create-temp-dir {:prefix "tailnet-index"}))
        started (quot (System/currentTimeMillis) 1000)]
    (try
      (shell "guile" "--no-auto-compile" probe dir)
      (let [{:keys [checked codes]} (json/parse-string (slurp (str dir "/status.json")) true)
            codes (update-keys codes (comp str symbol))]
        (when-not (<= started checked (+ started 60)) (fail "checked" checked "not now"))
        (doseq [{:keys [url]} sites]
          (when-not (int? (get codes url)) (fail "no code for" url codes)))
        (println "ok:" (count sites) "sites;" (str/join ", " (map (fn [[u c]] (str u " " c)) codes))))
      (finally (fs/delete-tree dir)))))
