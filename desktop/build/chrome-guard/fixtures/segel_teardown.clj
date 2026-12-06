;; A teardown that reaches the person's own segel (T263, T341): uenv names
;; their session, so segel ctl closes whichever of their windows has focus.
;; lint.bb --hazards must flag it; make lint skips this directory.
(defn- stop! [proc uenv]
  (p/destroy-tree proc)
  (p/sh {:extra-env uenv} "segel" "ctl" "(segel.main/close-focused!)"))
