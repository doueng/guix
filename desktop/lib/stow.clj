(ns stow
  (:require [babashka.fs :as fs]))

(def config-apps
  ["varv" "utkik" "skal" "ghostty" "git" "jj" "jjui"
   "keybindings" "sway" "segel" "vimium" "design"])

(def claude-skills ["explain" "kaj" "obs" "test-eval"])
(def agy-skills ["kaj" "obs" "test-eval"])

;; Monorepo or sibling checkouts whose directories are stowed into Home. Each
;; maps a package directory in the checkout to the Home directory it lands in.
(def externals
  [{:name :varv :env "VARV_CHECKOUT" :default "guix/projects/varv" :fallback "projects/varv"
    :links [["bin" ".local/bin"] ["config" ".config/varv"]]}
   {:name :utkik :env "UTKIK_CHECKOUT" :default "guix/projects/utkik" :fallback "projects/utkik"
    :links [["bin" ".local/bin"]]}])

;; Projects of this repo whose bin/ is linked into ~/.local/bin.
(def project-bins ["spejare"])

(defn checkout
  "Where checkout `name` lives: its env var, else ~/<default> when present
  (the folded monorepo directory), else ~/<fallback>."
  [home name]
  (let [{:keys [env default fallback]} (first (filter #(= name (:name %)) externals))
        primary (str home "/" default)
        legacy (str home "/" fallback)]
    (or (System/getenv env)
        (if (fs/directory? primary) primary legacy))))

(defn- external-links [checkouts]
  (for [{:keys [name links]} externals
        :let [dir (get checkouts name)]
        :when dir
        [package dst] links]
    [dir package dst]))

(defn packages
  ([repo-desktop home varv-checkout] (packages repo-desktop home varv-checkout nil))
  ([repo-desktop home varv-checkout utkik-checkout]
   (vec
    (concat
     (for [app config-apps]
       {:dir (str repo-desktop "/configs") :target (str home "/.config/" app) :package app :ignores []})
     [{:dir repo-desktop :target (str home "/.local/bin") :package "bin" :ignores []}
      {:dir (str repo-desktop "/pi") :target (str home "/.pi/agent") :package "agent" :ignores []}
      {:dir (str repo-desktop "/configs") :target (str home "/.gemini/config") :package "antigravity" :ignores []}]
     (for [project project-bins]
       {:dir (str (fs/path (fs/parent repo-desktop) "projects" project)) :target (str home "/.local/bin") :package "bin" :ignores []})
     (for [skill claude-skills]
       {:dir (str repo-desktop "/pi/agent/skills") :target (str home "/.claude/skills/" skill) :package skill :ignores []})
     (for [skill agy-skills]
       {:dir (str repo-desktop "/pi/agent/skills") :target (str home "/.gemini/config/skills/" skill) :package skill :ignores []})
     (for [[dir package dst] (external-links {:varv varv-checkout :utkik utkik-checkout})]
       {:dir dir :target (str home "/" dst) :package package :ignores [] :external? true})))))

(defn link-pairs
  ([repo varv-checkout] (link-pairs repo varv-checkout nil))
  ([repo varv-checkout utkik-checkout]
   (let [desktop (str repo "/desktop")]
     (vec
      (concat
       (for [app config-apps]
         [(str desktop "/configs/" app) (str ".config/" app) (str "desktop/configs/" app)])
       [[(str desktop "/bin") ".local/bin" "desktop/bin"]
        [(str desktop "/pi/agent") ".pi/agent" "desktop/pi/agent"]
        [(str desktop "/configs/antigravity") ".gemini/config" "desktop/configs/antigravity"]]
       (for [project project-bins]
         [(str repo "/projects/" project "/bin") ".local/bin" (str "projects/" project "/bin")])
       (for [skill claude-skills]
         [(str desktop "/pi/agent/skills/" skill) (str ".claude/skills/" skill) (str "desktop/pi/agent/skills/" skill)])
       (for [skill agy-skills]
         [(str desktop "/pi/agent/skills/" skill) (str ".gemini/config/skills/" skill) (str "desktop/pi/agent/skills/" skill)])
       (for [[dir package dst] (external-links {:varv varv-checkout :utkik utkik-checkout})
             :when (fs/directory? dir)]
         [(str dir "/" package) dst (str dir "/" package)]))))))
