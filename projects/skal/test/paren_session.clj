#!/usr/bin/env snabb
(ns paren-session
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def root (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(load-file (str root "/bench/pty.clj"))
(load-file (str root "/test/vt.clj"))

(def mark "\u00a0  ")
(def paste-brackets ["\u001b[200~" "\u001b[201~"])
(defn- b [s] (String. (.getBytes ^String s "UTF-8") "ISO-8859-1"))
(defn- sleep [s] (Thread/sleep (long (* s 1000))))

(defn -main []
  (let [home (str (fs/create-temp-dir))
        fails (atom [])]
    (try
      (fs/create-dirs (str home "/data")) (fs/create-dirs (str home "/config"))
      (let [env {"XDG_DATA_HOME" (str home "/data") "XDG_CONFIG_HOME" (str home "/config")}
            s (pty/session [(or (System/getenv "SKAL_BB") "snabb") "-cp" "src" "-m" "skal.main"]
                       {:extra-env env :dir root})]
        (try
          (pty/wait-for s (b mark)) (sleep 1.5) (pty/pump s 0.2)
          (let [screen (fn []
                         (try (pty/pump s 0.3)
                              (while (pty/pump s 0.1))
                              (catch Exception e (when-not (::pty/eof (ex-data e)) (throw e))))
                         (vt/feed (vt/screen 40 120)
                                  (String. (.getBytes (str (:buf s)) "ISO-8859-1") "UTF-8")))
                keys (fn [text]
                       (doseq [ch (re-seq #"[\s\S]" text)]
                         (pty/send! s (b ch)) (sleep 0.05)))
                paste (fn [text] (pty/send! s (b (str (first paste-brackets) text (second paste-brackets)))) (sleep 0.2))
                start (fn [] (:r (screen)))
                rows (fn [top]
                       (let [out (map-indexed (fn [i l]
                                                (let [l (vt/rstrip l)]
                                                  (cond (zero? i) (let [k (str/index-of l mark)]
                                                                    (if k (subs l (+ k (count mark))) l))
                                                        (str/starts-with? l "\u00a0. ") (subs l 3)
                                                        :else l)))
                                              (drop top (vt/lines (screen))))]
                         (loop [v (vec out)] (if (and (seq v) (= "" (peek v))) (recur (pop v)) v))))
                check (fn [what top want]
                        (let [got (rows top)]
                          (when (not= got want)
                            (swap! fails conj (format "%s: input %s, wanted %s" what (pr-str got) (pr-str want))))))
                run (fn [what want]
                      (pty/send! s "\r")
                      (try (pty/wait-for s (b want) 10 0)
                           (catch Exception _ (swap! fails conj (format "%s: no %s after Enter" what (pr-str want)))))
                      (sleep 0.4))]
            (let [top (start)] (keys "(str \"<\" (count \"a(b[c{\") \">\")")
              (check "typing" top ["(str \"<\" (count \"a(b[c{\") \">\")"])
              (run "typing" "<6>\r\n"))
            (let [top (start)] (keys "(str \"<d\" (")
              (check "pair typed" top ["(str \"<d\" ())"])
              (keys "\u007f")
              (check "pair deleted" top ["(str \"<d\" )"])
              (keys "\">\")") (run "backspace" "<d>\r\n"))
            (let [top (start)] (keys "(str \"<c\" ; (")
              (check "comment" top ["(str \"<c\" ; ()"])
              (keys "\r")
              (check "enter before closers" top ["(str \"<c\" ; (" "     )"])
              (keys "\">\")") (run "comment" "<c>\r\n"))
            (let [top (start)] (paste "(str \"<q\" \"([\"")
              (check "paste" top ["(str \"<q\" \"([\""])
              (keys " \">\")") (run "paste" "<q([>\r\n"))
            (let [top (start)] (paste "(let [x 1]\n        (str \"<f\"\nx \">\")\n)")
              (keys "\u001b") (sleep 0.5) (keys "==")
              (check "==" top ["(let [x 1]" "  (str \"<f\"" "       x \">\"))"])
              (run "==" "<f1>\r\n"))
            (pty/send! s "\u0004") (sleep 0.3)
            (when (seq @fails)
              (println (str/join "\n" (vt/lines (screen))))
              (binding [*out* *err*] (println (str "paren session: " (str/join "; " @fails))))
              (System/exit 1)))
          (finally (pty/close! s))))
      (println "paren session ok")
      (finally (fs/delete-tree home)))))

(-main)
