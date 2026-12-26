(ns tern.design
  "Shared design-token face mapping for Tern UI modules (tern.mod.utkik,
  tern.mod.varv). Extracted so tern.mod.utkik has zero dependency on
  tern.mod.varv."
  (:require [clojure.edn :as edn]))

(def token-faces
  {"text" :text "message" :text "linenr_cur" :text
   "strong" :text "emph" :text "under" :text
   "comment" :text-faint "nontext" :text-faint "linenr" :text-faint
   "meta" :text-faint "tag" :text-faint "strike" :text-faint
   "h4" :text-dim "table" :text-dim
   "keyword" :current "heading" :current "link" :current "h3" :current
   "def" :accent "which_key" :accent "cursor" :accent "h2" :accent
   "string" :ok "added" :ok "done" :ok "verbatim" :ok
   "err" :danger "removed" :danger
   "warn" :warn "changed" :warn "todo" :warn "date" :warn "orgcode" :warn
   "bg" :bg "hide" :bg "cursorline" :raised "visual" :raised})

(defn token-face-values
  [colors]
  (for [[face role] (sort token-faces)
        :let [hex (get colors role)]
        :when (and (string? hex) (re-matches #"#[0-9a-fA-F]{6}" hex))]
    [face (Long/parseLong (subs hex 1) 16)]))

(defn design-faces!
  ([] (design-faces! (str (System/getenv "HOME") "/.config/design/tokens.edn")))
  ([file]
   (when (.exists (java.io.File. ^String file))
     (doseq [[face rgb] (token-face-values (:color (edn/read-string (slurp file))))]
       (tern.core/set-face! face rgb)))))
