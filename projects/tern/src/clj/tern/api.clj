(ns tern.api
  "What config and modules use: commands, keymaps, hooks, modules, the
  minibuffer and which-key. Everything here is plain data in atoms, so
  describe-* can show it and a reload replaces it."
  (:require [clojure.string :as str]))

(defonce commands (atom (sorted-map)))

(defn command!
  "Defines the command name (a string) as f with doc."
  [name doc f & {:keys [module]}]
  (swap! commands assoc name {:fn f :doc doc :module module})
  name)

(defmacro defcommand
  "(defcommand save-all \"Save every buffer.\" [] body...)"
  [sym doc args & body]
  `(command! ~(str sym) ~doc (fn ~args ~@body) :module ~(str *ns*)))

(declare message error-message)

(def ^:dynamic *args*
  "The rest of an ex command line that ran a command (:Grep foo), or nil."
  nil)

(defn run-command
  "Runs the command named name; a message, not an exception, when it
  fails, so one bad command cannot stop the editor."
  [name]
  (if-let [{f :fn} (get @commands name)]
    (try (f)
         (catch Throwable e
           (tern.core/deadline! 0)
           (error-message (str name ": " (or (ex-message e) (str e))))))
    (error-message (str "no command " name))))

(defn parse-keys [s]
  (if (vector? s)
    s
    (mapv (fn [tok]
            (or (tern.core/parse-key tok)
                (throw (ex-info (str "bad key " tok " in " s) {}))))
          (remove str/blank? (str/split s #" ")))))

(defn key-names [ks] (str/join " " (map tern.core/key-name ks)))

(defonce keymaps (atom {}))
(defonce labels (atom {}))

(defn bind!
  ([modes ks target] (bind! modes ks target nil))
  ([modes ks target label]
   (let [modes (cond (keyword? modes) [modes]
                     (map? modes) (mapv (fn [m] (if (:buffer modes)
                                                  [:buffer-mode (:buffer modes) m]
                                                  [:lang-mode (:lang modes) m]))
                                        (let [m (:mode modes)] (if (keyword? m) [m] m)))
                     (#{:lang :buffer} (first modes)) [modes]
                     :else modes)
         ks (parse-keys ks)]
     (doseq [m modes]
       (swap! keymaps assoc-in [m ks] target)
       (when label (swap! labels assoc [m ks] label))))))

(defn unbind! [modes ks]
  (let [modes (if (keyword? modes) [modes] modes)]
    (doseq [m modes] (swap! keymaps update m dissoc (parse-keys ks)))))

(defn group!
  "Names a prefix for which-key: (group! \"SPC f\" \"Files\")."
  [ks label]
  (swap! labels assoc [:group (parse-keys ks)] label))

(defonce hooks (atom {}))
(def hook-ms 50)

(defn add-hook! [hook id f] (swap! hooks assoc-in [hook id] f))
(defn remove-hook! [hook id] (swap! hooks update hook dissoc id))

(defn run-hook [hook & args]
  (doseq [[id f] (get @hooks hook)]
    (try (tern.core/deadline! hook-ms)
         (apply f args)
         (catch Throwable e
           (error-message (str "hook " hook " " id ": " (or (ex-message e) (str e)))))
         (finally (tern.core/deadline! 0)))))

(defonce timers (atom {}))
(defn every! [id ms f] (swap! timers assoc id {:ms ms :f f :next 0}))
(defn cancel! [id] (swap! timers dissoc id))

(defonce inbox (atom clojure.lang.PersistentQueue/EMPTY))
(defn post! [f] (swap! inbox conj f) (tern.core/wake!))

(defonce module-table (atom (sorted-map)))
(defonce enabled (atom #{}))

(defn module! [kw doc init] (swap! module-table assoc kw {:doc doc :init init}))

(defn modules!
  "Turns on modules by keyword, each once."
  [& kws]
  (doseq [k kws]
    (when-let [{:keys [init]} (get @module-table k)]
      (when-not (@enabled k)
        (swap! enabled conj k)
        (try (init)
             (catch Throwable e (error-message (str "module " k ": " (ex-message e)))))))))

(def default-settings {:reload-on-save true})

(defonce settings (atom default-settings))

(defn reload-on-save!
  "Whether saving init.clj (or a file it lists in watch!) reloads the
  config in every running Tern; on by default. Off, SPC h r r does it."
  [on?]
  (swap! settings assoc :reload-on-save (boolean on?)))

(defonce watched (atom {}))
(defonce config-files (atom #{}))

(defn watch!
  "A file init.clj loads, as (load-file p): saving it reloads the config,
  as saving init.clj does."
  [p]
  (let [p (str p)]
    (swap! config-files conj p)
    (swap! watched update p #(or % (let [f (java.io.File. p)] (when (.exists f) (.lastModified f)))))
    p))

(defn message [& xs] (tern.core/message (str/join " " xs)))

(defonce ^{:doc "Every message shown, oldest first, at most message-log-max:
  {:at ms :text s :error bool}. :messages (SPC h e) lists them; the echo
  line itself forgets a message on the next key or after its time (T455)."}
  message-log (atom []))
(def message-log-max 200)

(defn log-message! [text error]
  (swap! message-log #(let [e {:at (System/currentTimeMillis) :text text :error (boolean error)}
                              v (if (= (select-keys (peek %) [:text :error]) (select-keys e [:text :error])) (conj (pop %) e) (conj % e))]
                        (if (> (count v) message-log-max) (subvec v (- (count v) message-log-max)) v))))
(defn error-message [& xs] (tern.core/error-message (str/join " " xs)))

(defn buffer [] (tern.core/current-buffer))
(defn buffer-path [] (:path (buffer)))
(defn lang [] (:lang (buffer)))
(defn ex! [s] (tern.core/ex s))
(defn keys! [s] (tern.core/feed-keys s))

(defonce writers (atom {}))

(defn on-write!
  "f runs when a buffer named name, with no file, is written."
  [name f]
  (swap! writers assoc name f))

(defn line-numbers!
  "Line numbers :absolute, :relative or :off, for every buffer (the
  default, off at start), or with :local for this buffer only. In init.clj,
  (t/line-numbers! :relative) turns them on everywhere."
  ([mode] (line-numbers! mode :global))
  ([mode scope]
   (let [v ({:absolute "number norelativenumber" :relative "number relativenumber" :off "nonumber norelativenumber"} mode)]
     (when-not v (throw (ex-info (str "line-numbers!: " (pr-str mode) " is not :absolute, :relative or :off") {:mode mode})))
     (ex! (str (if (= scope :local) "setlocal " "set ") v)))))

(defn wrap!
  "Soft wrap at the window's edge on word boundaries, display only, on or
  off for every buffer (the default, off at start), or with :local for
  this buffer only. With it on, j and k move by visual rows."
  ([on?] (wrap! on? :global))
  ([on? scope]
   (ex! (str (if (= scope :local) "setlocal " "set ") (if on? "wrap" "nowrap")))))

(defn project-root
  "The nearest directory at or above dir with .jj or .git."
  ([] (project-root (or (some-> (buffer-path) java.io.File. .getParent) (tern.core/cwd))))
  ([dir]
   (loop [d (java.io.File. (str dir))]
     (cond (nil? d) (tern.core/cwd)
           (or (.exists (java.io.File. d ".jj")) (.exists (java.io.File. d ".git"))) (.getPath d)
           :else (recur (.getParentFile d))))))

(defn- matches-lower? [words lower-s]
  (every? (fn [w] (if (str/starts-with? w "!")
                    (or (= w "!") (not (str/includes? lower-s (subs w 1))))
                    (str/includes? lower-s w)))
          words))

(defn matches? [words s]
  (matches-lower? words (str/lower-case s)))

(defn- filter-indexed [query indexed]
  (let [words (remove str/blank? (str/split (str/lower-case query) #" +"))]
    (if (empty? words)
      indexed
      (filterv #(matches-lower? words (nth % 2)) indexed))))

(defn- filter-cands [query cands display]
  (let [words (remove str/blank? (str/split (str/lower-case query) #" +"))]
    (if (empty? words) cands (filterv #(matches? words (display %)) cands))))

(def ^:private k-enter (tern.core/parse-key "RET"))
(def ^:private k-esc (tern.core/parse-key "ESC"))
(def ^:private k-del #{(tern.core/parse-key "DEL") (tern.core/parse-key "C-h")})
(def ^:private k-tab (tern.core/parse-key "TAB"))
(def ^:private nav-keys
  {(tern.core/parse-key "C-n") 1 (tern.core/parse-key "<down>") 1 (tern.core/parse-key "C-j") 1
   (tern.core/parse-key "C-p") -1 (tern.core/parse-key "<up>") -1 (tern.core/parse-key "C-k") -1
   (tern.core/parse-key "<next>") 10 (tern.core/parse-key "<prior>") -10})
(def ^:private k-cg (tern.core/parse-key "C-g"))
(def ^:private k-cw (tern.core/parse-key "C-w"))
(def ^:private k-cu (tern.core/parse-key "C-u"))
(def ^:private k-paste (tern.core/parse-key "<paste>"))

(defn- one-line
  [s]
  (str/replace (or s "") #"\r?\n" " "))

(defn- pasted
  []
  (one-line (tern.core/paste-text)))

(defn- char-key? [k] (and (>= k 32) (< k 0x110000) (not= k 127)))

(defn- key-char [k] (String. (Character/toChars k)))

(defn select
  "Asks to pick one of cands; the chosen one, or nil. display turns a
  candidate into its line; preview, when given, runs on the selected one
  as it changes. :initial is the starting query. :paint, when given,
  turns a candidate into its line's [colour bold?] (popup!), or nil; it
  runs once per candidate shown, as a file picker's runs stat."
  [prompt cands & {:keys [display preview initial paint] :or {display str initial ""}}]
  (let [indexed (mapv (fn [c] (let [s (display c)] [c s (str/lower-case s)])) cands)
        total (count indexed)
        paint (when paint (memoize paint))
        line (fn [[c s _]] (if-let [[color bold?] (some-> paint (apply [c]))] [s color bold?] s))
        init-shown (filter-indexed initial indexed)]
    (loop [query initial sel 0 last-sel nil last-q initial shown init-shown]
      (let [shown (if (= query last-q)
                    shown
                    (let [narrow? (and (str/starts-with? query last-q)
                                       (not (str/includes? query "!")))]
                      (filter-indexed query (if narrow? shown indexed))))
            n (count shown)
            sel (if (zero? n) 0 (max 0 (min sel (dec n))))
            cur-entry (when (pos? n) (nth shown sel))
            cur (when cur-entry (nth cur-entry 0))]
        (when (and preview (pos? n) (not= last-sel cur))
          (try (preview cur) (catch Throwable _ nil)))
        (tern.core/popup! (str prompt query "_   " n "/" total)
                          (mapv line (take 1000 shown)) (if (pos? n) sel nil) false)
        (tern.core/redraw)
        (let [k (tern.core/read-key -1)]
          (cond
            (nil? k) (recur query sel cur query shown)
            (= k k-enter) (do (tern.core/popup! nil [] nil false) cur)
            (or (= k k-esc) (= k k-cg)) (do (tern.core/popup! nil [] nil false) nil)
            (= k k-tab) (recur (if cur-entry (nth cur-entry 1) query) 0 cur query shown)
            (contains? nav-keys k) (recur query (+ sel (nav-keys k)) cur query shown)
            (k-del k) (recur (if (seq query) (subs query 0 (dec (count query))) query) 0 cur query shown)
            (= k k-cw) (recur (str/replace query #"\S*\s*$" "") 0 cur query shown)
            (= k k-cu) (recur "" 0 cur query shown)
            (= k k-paste) (recur (str query (pasted)) 0 cur query shown)
            (char-key? k) (recur (str query (key-char k)) 0 cur query shown)
            :else (recur query sel cur query shown)))))))

(defn read-line*
  "Reads a line of text in the popup; nil when cancelled. ON-CHANGE, when
  given, gets the text each time an edit changes it, before the redraw."
  ([prompt] (read-line* prompt ""))
  ([prompt initial] (read-line* prompt initial nil))
  ([prompt initial on-change]
   (loop [s initial seen initial]
     (when (and on-change (not= s seen)) (on-change s))
     (tern.core/popup! (str prompt s "_") [] nil false)
     (tern.core/redraw)
     (let [k (tern.core/read-key -1)]
       (cond
         (nil? k) (recur s s)
         (= k k-enter) (do (tern.core/popup! nil [] nil false) s)
         (or (= k k-esc) (= k k-cg)) (do (tern.core/popup! nil [] nil false) nil)
         (k-del k) (recur (if (seq s) (subs s 0 (dec (count s))) s) s)
         (= k k-cw) (recur (str/replace s #"\S*\s*$" "") s)
         (= k k-cu) (recur "" s)
         (= k k-paste) (recur (str s (pasted)) s)
         (= k (tern.core/parse-key "C-v")) (recur (str s (one-line (tern.core/register "+"))) s)
         (char-key? k) (recur (str s (key-char k)) s)
         :else (recur s s))))))

(defonce tip (atom false))

(defn tip!
  "Shows s at the cursor until the next key."
  [s]
  (tern.core/popup! "" (vec (take 10 (str/split-lines s))) nil true)
  (reset! tip true))

(defonce modal-popup
  (atom nil))

(defn close-popup!
  "Dismiss the active floating popup without touching any buffer or window."
  []
  (reset! modal-popup nil)
  (tern.core/popup! nil [] nil false))

(defn show-popup!
  "Show a non-blocking scrollable floating popup overlay. j/k/arrows/C-d/C-u
  scroll; Esc, q, ?, RET, SPC, C-g (or any other key) dismiss immediately
  without altering buffers or window layout."
  [title lines]
  (let [ls (vec lines)]
    (reset! modal-popup {:title title :lines ls :top 0})
    (tern.core/popup! title ls nil false)))

(defn yes? [prompt]
  (= "yes" (select (str prompt " ") ["yes" "no"])))

(defn show-text!
  "Shows s in the scratch buffer name, read-only; its handle."
  [name s]
  (let [h (tern.core/scratch! name s)]
    (tern.core/readonly! true)
    h))

(defn sh
  "Runs argv (strings) in dir; {:exit :out :err}. Waits on this fiber
  only, so the screen stays live. The terminal's resume token stays here
  (tern.resume reports for Tern; its commands do not report)."
  [dir & argv]
  (let [p (apply (requiring-resolve 'babashka.process/process)
                 {:dir dir :out :string :err :string :in ""
                  :env (dissoc (into {} (System/getenv)) "OSC7577_TOKEN")} argv)]
    @p))
