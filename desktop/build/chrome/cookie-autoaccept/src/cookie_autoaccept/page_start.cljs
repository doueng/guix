(ns cookie-autoaccept.page-start)

(defn init []
  (-> (js/chrome.runtime.sendMessage #js {:type "pageStart"}) (.catch (fn [_]))))
