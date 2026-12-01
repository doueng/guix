;; Verbatim from W377's desktop/build/ghostty-rex/test/rexg/placement_e2e.clj
;; (T225, not landed), which killed the person's Chrome four times on
;; 2026-12-01 (T263): uenv names their own Hyprland, and hyprctl kill puts it in
;; kill mode, where the next window clicked dies. lint.bb --hazards must flag
;; it; make lint skips this directory.
(defn- hyprctl [env & args] (out (apply p/sh {:extra-env env} "hyprctl" args)))

(defn- stop! [proc uenv inst]
  (p/destroy-tree proc)
  (hyprctl uenv "kill")
  (p/sh {:extra-env uenv} "kill" (str (:pid inst))))
