(ns vimium-cljs.config)

(def key-mappings
  [["i" "focusInput"]
   ["w" "previousTab"]
   ["e" "nextTab"]
   ["J" nil]
   ["K" nil]
   ["h" "goBack"]
   ["l" "goForward"]
   ["p" "Vomnibar.activateTabSelection"]
   ["O" "editCurrentUrl"]
   ["<c-o>" "visitPreviousTab"]
   ["N" nil]])

(def link-hint-characters "sadfjklewcmpgh")

(def exclusions
  [{:pattern "https?://go.dev/*" :pass-keys ""}
   {:pattern "https?://www.typelit.io/*" :pass-keys ""}
   {:pattern "https://asahi-guix.*.ts.net:8443/*" :pass-keys "jk?12gbcr"}
   {:pattern "http://(127.0.0.1|localhost):8766/*" :pass-keys "jk?12gbcr"}])

(def search-url "https://www.google.com/search?q=")

(def search-engines
  {"w" {:url "https://www.wikipedia.org/w/index.php?title=Special:Search&search=%s" :name "Wikipedia"}})

(def scroll-step 60)
(def smooth-scroll true)
(def hide-hud false)
(def grab-back-focus true)
(def regex-find-mode false)
(def ignore-keyboard-layout false)
(def new-tab-url nil)
(def link-hint-css "")

(def previous-patterns "prev,previous,back,older,<,\u2039,\u2190,\u00ab,\u226a,<<")
(def next-patterns "next,more,newer,>,\u203a,\u2192,\u00bb,\u226b,>>")
