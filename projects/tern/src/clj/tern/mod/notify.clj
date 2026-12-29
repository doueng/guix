(ns tern.mod.notify
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]))

(def buffer-name "*notifications*")

(defn newest-first
  [items]
  (if (every? :at items) (vec (sort-by :at > items)) (vec items)))

(defn- clock [at]
  (when at
    (.format (java.time.format.DateTimeFormatter/ofPattern "MM-dd HH:mm")
             (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli at) (java.time.ZoneId/systemDefault)))))

(defn- one-line [s]
  (str/trim (str/replace (str s) #"\s*\n\s*" " · ")))

(defn item-line
  [{:keys [summary body urgency app at action-cmd action-label]}]
  (str (if (= 2 urgency) "! " "  ")
       (str/join "  " (remove str/blank? [(clock at)
                                          (when-not (str/blank? app) (str "[" app "]"))
                                          (one-line summary)
                                          (when-not (str/blank? body) (str "— " (one-line body)))
                                          (when-not (str/blank? action-cmd)
                                            (str "[▸ " (if-not (str/blank? action-label) action-label "Open") "]"))]))))

(def help "RET act  v view  d dismiss  c clear all  r refresh  q quit")

(defn render
  [items]
  (let [items (newest-first items)
        head [(str "Notifications (" (count items) ")") help ""]]
    {:text (str (str/join "\n" (concat head (if (seq items) (map item-line items) ["  Nothing to show."]))) "\n")
     :rows (into {} (map-indexed (fn [i it] [(+ (count head) i) it]) items))}))

(defn- detail-text [{:keys [summary body app action-label action-cmd]}]
  (str (when-not (str/blank? app) (str "[" app "] "))
       summary "\n\n" body
       (when-not (str/blank? action-cmd)
         (str "\n\nAction" (when-not (str/blank? action-label) (str " (" action-label ")")) ":\n  " action-cmd))
       "\n"))

(defn action
  [{:keys [summary body app action-cmd action-label] :as it}]
  (cond
    (not (str/blank? action-cmd))
    [:run action-cmd (if-not (str/blank? action-label) action-label "action")]

    :else
    (if-let [[_ thread] (and (or (nil? app) (= "varv" app)) (re-find #"^(T\d+)\b" (str summary)))]
      [:goto thread]
      [:show (detail-text it)])))

(defn segel-sockets
  ([] (segel-sockets (System/getenv "SEGEL_SOCKET") (System/getenv "WAYLAND_DISPLAY")
                     (or (System/getenv "XDG_RUNTIME_DIR") "/run/user/1000")))
  ([env-sock display rt]
   (let [found (->> (.listFiles (java.io.File. rt))
                    (keep #(when (re-matches #"segel-.*\.sock" (.getName %)) (str %)))
                    sort)]
     (if env-sock
       [env-sock]
       (vec (distinct (concat (when display [(str rt "/segel-" display ".sock")]) found)))))))

(defn- segel-ctl
  [form]
  (some (fn [sock]
          (let [r (try ((requiring-resolve 'babashka.process/shell)
                        {:out :string :err :string :continue true :extra-env {"SEGEL_SOCKET" sock}}
                        "segel" "ctl" (pr-str form))
                       (catch Exception _ nil))]
            (when (and r (zero? (:exit r)) (not (str/blank? (:out r))))
              (try (edn/read-string (:out r)) (catch Exception _ nil)))))
        (segel-sockets)))

(def segel-source
  {:list #(let [r (segel-ctl '(if-let [f (resolve 'notification-history)]
                                (f)
                                (mapv (fn [n] (dissoc n :expires-at)) (:notifications @ui-state))))]
            (when (sequential? r) r))
   :dismiss (fn [{:keys [id at]}] (segel-ctl (list 'if-let '[f (resolve 'forget-notification!)] (list 'f id at) (list 'dismiss-notification! id))))
   :clear #(segel-ctl '(if-let [f (resolve 'clear-notification-history!)]
                         (f)
                         (doseq [n (:notifications @ui-state)] (dismiss-notification! (:id n)))))
   :run (fn [cmd]
          (or (segel-ctl (list 'segel.default/spawn! "sh" "-c" cmd))
              ((requiring-resolve 'babashka.process/process) ["sh" "-c" cmd] {:out :discard :err :discard})))})

(defonce source (atom segel-source))

(defonce rows (atom {}))

(defn- draw! []
  (let [{:keys [text] rs :rows} (render (or ((:list @source)) []))]
    (reset! rows rs)
    (t/show-text! buffer-name text)))

(defn- here []
  (get @rows (first (tern.core/line-col))))

(defcommand notifications "SPC n: desktop notifications, newest first, in *notifications*." []
  (draw!)
  (when (seq @rows) (t/keys! "4G")))

(defcommand notifications-refresh "In *notifications*, read the list again." []
  (let [[l _] (tern.core/line-col)]
    (draw!)
    (t/keys! (str (inc l) "G"))))

(defcommand notifications-open "In *notifications*, act on the item here: run its action, open a varv thread, else show it whole." []
  (when-let [it (here)]
    (let [[kind x label] (action it)]
      (case kind
        :goto ((requiring-resolve 'tern.mod.varv/open-view!) (str "goto " x))
        :run (do (when-let [run! (:run @source)] (run! x))
                 (t/message "Running:" label))
        :show (t/show-text! "*notification*" x)))))

(defcommand notifications-view "In *notifications*, show the full notification text and action command." []
  (when-let [it (here)]
    (t/show-text! "*notification*" (detail-text it))))

(defcommand notifications-dismiss "In *notifications*, dismiss the item here." []
  (when-let [it (here)]
    ((:dismiss @source) it)
    (t/run-command "notifications-refresh")
    (t/message "Dismissed:" (one-line (:summary it)))))

(defcommand notifications-clear "In *notifications*, dismiss every notification." []
  (when (seq @rows)
    ((:clear @source))
    (draw!)
    (t/message "Notifications cleared")))

(defn init! []
  (t/bind! [:normal :visual] "SPC n" "notifications" "Notifications")
  (doseq [[k cmd] [["RET" "notifications-open"] ["v" "notifications-view"] ["d" "notifications-dismiss"]
                   ["c" "notifications-clear"] ["r" "notifications-refresh"]]]
    (t/bind! [:buffer buffer-name] k cmd)))

(t/module! :notify "Desktop notifications from segel under SPC n." init!)
