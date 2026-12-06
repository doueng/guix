;; A teardown that reaches the person's own vela (T263, T341): uenv names
;; their session, so vela ctl closes whichever of their windows has focus.
;; lint.bb --hazards must flag it; make lint skips this directory.
(defn- stop! [proc uenv]
  (p/destroy-tree proc)
  (p/sh {:extra-env uenv} "vela" "ctl" "(vela.main/close-focused!)"))
