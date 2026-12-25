(ns skal.prompt
  (:require [clojure.string :as str]
            [skal.state :as st]
            [skal.width :as width]))

(defn- git-root [dir]
  (loop [f (java.io.File. ^String dir)]
    (when f
      (if (.exists (java.io.File. f ".git")) (str f) (recur (.getParentFile f))))))

(defn prompt-cwd
  ([] (let [cwd @st/cwd] (prompt-cwd cwd (st/home) (git-root cwd))))
  ([cwd home root]
   (if root
     (str/lower-case (str (.getName (java.io.File. ^String root)) (subs cwd (count root))))
     (let [h (str/replace (or home "") #"/+$" "")]
       (cond (empty? h) cwd
             (= cwd h) "~"
             (str/starts-with? cwd (str h "/")) (str "~" (subs cwd (count h)))
             :else cwd)))))

(defn default-prompt
  []
  (str @st/prompt-symbol "\u00a0\u001b[1;95m" (prompt-cwd) "\u001b[0m" "\n\u00a0  "))

(defn prompt-str []
  (or (when-let [f @st/prompt-fn] (try (f) (catch Throwable _ nil))) (default-prompt)))

(defonce early (atom nil))

(defn print-early!
  []
  (let [p (default-prompt)]
    (reset! early p)
    (print (str "\u001b[?25l" p))
    (flush)))

(defn erase-code
  "The escape codes that move from the end of printed prompt p back to its
  first column, on a terminal width columns wide. Nothing is erased: the
  editor's first frame draws over it in place and clears what is left."
  [p width]
  (let [width (max 1 width)
        rows (reduce + (for [line (str/split p #"\n" -1)]
                         (max 1 (quot (+ (width/display-width line) (dec width)) width))))
        up (dec rows)]
    (str "\r" (when (pos? up) (str "\u001b[" up "A")))))

(defonce restore-tty (atom nil))

(defn restore-tty! [] (when-let [f @restore-tty] (f)))

(defn take-early!
  "The codes back over the instant prompt, once, after turning the
  terminal's echo back on; nil when none was printed."
  [width]
  (restore-tty!)
  (when-let [p @early]
    (reset! early nil)
    (erase-code p width)))
