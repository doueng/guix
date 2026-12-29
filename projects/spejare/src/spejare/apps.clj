(ns spejare.apps
  "Which windows are private, and which an agent may not control. One policy
  for everything that the person did not type or say: the planner of `do` and
  the tools of the MCP server."
  (:require [clojure.string :as str]))

(def off-limits
  {:terminal ["kaj" "varvpopup" "foot" "ghostty" "alacritty" "kitty" "wezterm" "xterm" "tmux"]
   :password-manager ["keepass" "keepassxc" "1password" "bitwarden" "pass" "gopass"]
   :system-prompt ["polkit" "pinentry" "biogate" "greetd"]})

(def editors ["code" "cursor" "emacs" "nvim" "vim" "zed" "intellij" "idea"])

(defn- whole-word? [s word]
  (boolean (re-find (re-pattern (str "(?<![\\p{L}\\p{N}])" word "(?![\\p{L}\\p{N}])")) s)))

(defn off-limits-kind
  [{:keys [class label hidden]}]
  (let [class (str/lower-case (str class))
        title (str/lower-case (str label))]
    (or (some (fn [[kind names]]
                (when (some #(or (str/includes? class %) (whole-word? title %)) names) kind))
              off-limits)
        (when hidden :private-window))))

(defn editor? [{:keys [class]}]
  (let [class (str/lower-case (str class))]
    (boolean (some #(whole-word? class %) editors))))

(defn private?
  "Whether W shows what no model and no agent may read: a password manager or
  a system prompt."
  [w]
  (boolean (or (:hidden w) (contains? #{:password-manager :system-prompt} (off-limits-kind w)))))

(defn mask [w] (if (private? w) (assoc w :label "[hidden]" :hidden true) w))

(defn mask-all [obs] (update obs :elements #(mapv mask %)))

(defn private-in?
  "Whether a private window shows in REGION of OBS, or anywhere when REGION is
  nil."
  [{:keys [elements]} region]
  (if-not region
    (boolean (some private? elements))
    (let [{:keys [x y w h]} region]
      (boolean (some #(and (private? %)
                           (< (:x %) (+ x w)) (< x (+ (:x %) (:w %)))
                           (< (:y %) (+ y h)) (< y (+ (:y %) (:h %))))
                     elements)))))

(defn policy
  "What an agent may do to WINDOWS, those one action touches: {:verdict :allow},
  {:verdict :confirm} when each step needs its own biogate approval, or
  {:verdict :refuse :refusal :reason}. A window nobody can name is nil and
  refused, since it may be anything."
  [windows]
  (if-let [[id kind] (some #(when-let [k (off-limits-kind %)] [(:id %) k]) windows)]
    {:verdict :refuse :refusal :off-limits-app
     :reason (str id " is a " (str/replace (name kind) "-" " ") ", which agents may not control")}
    (cond
      (or (empty? windows) (some nil? windows))
      {:verdict :refuse :refusal :unknown-window :reason "no known window is there"}
      (some editor? windows) {:verdict :confirm}
      :else {:verdict :allow})))
