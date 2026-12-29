(ns skal.pick
  "In-process fuzzy picker using skal.fuzzy (backed by malm_fuzzy) and skal.term
  (replaces fzf for skal interactive helpers such as zi and jjws)."
  (:require [babashka.ffi :as ffi]
            [clojure.string :as str]
            [skal.fuzzy :as fuzzy]
            [skal.keys :as keys]
            [skal.state :as st]
            [skal.term :as term]))

(defn- env-filter []
  (or (get @st/env "SKAL_PICK_FILTER")
      (when-let [opts (get @st/env "FZF_DEFAULT_OPTS")]
        (when-let [[_ q] (re-find #"--filter=([^\s]*)" opts)]
          q))))

(defn- libc [sym args ret & xs] (apply (ffi/cfn sym args ret) xs))

(defn- raw-tty-start! []
  (let [arena (ffi/global-arena)
        saved (ffi/alloc arena 64)
        raw (ffi/alloc arena 64)]
    (when (and (= 1 (libc "isatty" [:int] :int 0))
               (zero? (libc "tcgetattr" [:int :pointer] :int 0 saved))
               (zero? (libc "tcgetattr" [:int :pointer] :int 0 raw)))
      ;; Disable ICANON (0x2) and ECHO (0x8) in c_lflag (offset 12); VMIN=1, VTIME=0.
      (let [lflag (ffi/read raw :int 12)]
        (ffi/write raw :int (bit-and-not lflag (bit-or 0x2 0x8)) 12)
        (ffi/write raw :byte (byte 1) (+ 17 6))
        (ffi/write raw :byte (byte 0) (+ 17 5))
        (libc "tcsetattr" [:int :int :pointer] :int 0 0 raw)
        (fn [] (libc "tcsetattr" [:int :int :pointer] :int 0 0 saved))))))

(defn- read-key! []
  (let [b (.read System/in)]
    (cond
      (neg? b) :eof
      (= b 3) :cancel
      (= b 4) :cancel
      (= b 27) (let [avail (.available System/in)]
                 (if (pos? avail)
                   (let [b2 (.read System/in)]
                     (if (and (= b2 91) (pos? (.available System/in)))
                       (case (.read System/in)
                         65 :up
                         66 :down
                         :noop)
                       :cancel))
                   :cancel))
      (or (= b 10) (= b 13)) :enter
      (= b 9) :tab
      (or (= b 127) (= b 8)) :backspace
      (= b 14) :down
      (= b 16) :up
      (= b 21) :clear
      (>= b 32) [:char (char b)]
      :else :noop)))

(defn- render-picker! [prompt header query hits sel marked multi? height]
  (let [shown (vec (take height hits))
        out (StringBuilder.)]
    (.append out "\r\033[J")
    (when (seq header)
      (.append out "\033[2m") (.append out header) (.append out "\033[0m\r\n"))
    (.append out prompt) (.append out query) (.append out " \033[2m(")
    (.append out (str (count hits))) (.append out ")\033[0m\r\n")
    (doseq [[i {:keys [line]}] (map-indexed vector shown)]
      (let [cur? (= i sel)
            mk? (contains? marked line)]
        (when cur? (.append out "\033[7m"))
        (.append out (cond (and multi? mk?) "* " cur? "> " :else "  "))
        (.append out (str line))
        (when cur? (.append out "\033[0m"))
        (.append out "\r\n")))
    (let [lines (+ (if (seq header) 2 1) (count shown))]
      (.append out (str "\033[" lines "A\r"))
      (.print System/err (str out))
      (.flush System/err))))

(defn pick
  "Interactive fuzzy picker over ITEMS (vector of strings or maps).
  Options:
    :multi?  - allow Tab to mark multiple items (returns vector of selected items)
    :display - fn item -> display string (default str)
    :header  - header line
    :prompt  - prompt prefix (default \"> \")
    :query   - initial filter query
    :height  - max visible rows (default 12)
    :filter  - non-interactive filter query (returns all matching items)"
  ([items] (pick items {}))
  ([items {:keys [multi? display header prompt query height filter]
           :or {display str prompt "> " query "" height 12}}]
   (let [items (vec items)
         disp (mapv display items)
         by-disp (into {} (map vector disp items))
         cands (mapv (fn [d] {:line d :lower (fuzzy/fold d)}) disp)
         noninteractive (or filter (env-filter))]
     (cond
       (empty? items) (if multi? [] nil)

       (some? noninteractive)
       (let [hits (fuzzy/search cands noninteractive)
             matched (mapv #(get by-disp (:line %)) hits)]
         (if multi? matched (first matched)))

       :else
       (if-let [restore (raw-tty-start!)]
         (try
           (loop [q (str query) sel 0 marked #{}]
             (let [hits (fuzzy/search cands q)
                   n (count hits)
                   sel (if (pos? n) (max 0 (min sel (dec n))) 0)]
               (render-picker! prompt header q hits sel marked multi? height)
               (let [k (read-key!)]
                 (cond
                   (or (= k :cancel) (= k :eof))
                   (do (.print System/err "\r\033[J") (.flush System/err)
                       (if multi? [] nil))

                   (= k :enter)
                   (do (.print System/err "\r\033[J") (.flush System/err)
                       (if multi?
                         (let [chosen (if (seq marked)
                                        (filterv #(contains? marked (display %)) items)
                                        (when (pos? n) [(get by-disp (:line (nth hits sel)))]))]
                           (vec chosen))
                         (when (pos? n) (get by-disp (:line (nth hits sel))))))

                   (= k :up) (recur q (max 0 (dec sel)) marked)
                   (= k :down) (recur q (min (max 0 (dec n)) (inc sel)) marked)
                   (= k :backspace) (recur (if (seq q) (subs q 0 (dec (count q))) "") 0 marked)
                   (= k :clear) (recur "" 0 marked)

                   (and (= k :tab) multi? (pos? n))
                   (let [line (:line (nth hits sel))
                         marked' (if (contains? marked line) (disj marked line) (conj marked line))]
                     (recur q (min (max 0 (dec n)) (inc sel)) marked'))

                   (and (vector? k) (= :char (first k)))
                   (recur (str q (second k)) 0 marked)

                   :else (recur q sel marked)))))
           (finally (restore)))
         ;; Non-TTY fallback without explicit filter: return all/first match for initial query.
         (let [hits (fuzzy/search cands (str query))
               matched (mapv #(get by-disp (:line %)) hits)]
           (if multi? matched (first matched))))))))
