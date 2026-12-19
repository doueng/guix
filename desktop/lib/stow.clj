(ns stow
  (:require [babashka.fs :as fs]))

(def config-apps
  ["varv" "skal" "ghostty" "git" "jj" "jjui"
   "keybindings" "sway" "segel" "vimium" "design"])

(def claude-skills ["explain" "kaj" "obs" "test-eval"])
(def agy-skills ["obs" "test-eval"])

(defn packages [repo-desktop home varv-checkout]
  (vec
   (concat
    (for [app config-apps]
      {:dir (str repo-desktop "/configs") :target (str home "/.config/" app) :package app :ignores []})
    [{:dir repo-desktop :target (str home "/.local/bin") :package "bin" :ignores []}
     {:dir (str repo-desktop "/pi") :target (str home "/.pi/agent") :package "agent" :ignores []}
     {:dir (str repo-desktop "/configs") :target (str home "/.gemini/config") :package "antigravity" :ignores []}]
    (for [skill claude-skills]
      {:dir (str repo-desktop "/pi/agent/skills") :target (str home "/.claude/skills/" skill) :package skill :ignores []})
    (for [skill agy-skills]
      {:dir (str repo-desktop "/pi/agent/skills") :target (str home "/.gemini/config/skills/" skill) :package skill :ignores []})
    (when varv-checkout
      [{:dir varv-checkout :target (str home "/.local/bin") :package "bin" :ignores [] :external? true}
       {:dir varv-checkout :target (str home "/.config/varv") :package "config" :ignores [] :external? true}]))))

(defn link-pairs [repo varv-checkout]
  (let [desktop (str repo "/desktop")]
    (vec
     (concat
      (for [app config-apps]
        [(str desktop "/configs/" app) (str ".config/" app) (str "desktop/configs/" app)])
      [[(str desktop "/bin") ".local/bin" "desktop/bin"]
       [(str desktop "/pi/agent") ".pi/agent" "desktop/pi/agent"]
       [(str desktop "/configs/antigravity") ".gemini/config" "desktop/configs/antigravity"]]
      (for [skill claude-skills]
        [(str desktop "/pi/agent/skills/" skill) (str ".claude/skills/" skill) (str "desktop/pi/agent/skills/" skill)])
      (for [skill agy-skills]
        [(str desktop "/pi/agent/skills/" skill) (str ".gemini/config/skills/" skill) (str "desktop/pi/agent/skills/" skill)])
      (when (and varv-checkout (fs/directory? varv-checkout))
        [[(str varv-checkout "/bin") ".local/bin" (str varv-checkout "/bin")]
         [(str varv-checkout "/config") ".config/varv" (str varv-checkout "/config")]])))))
