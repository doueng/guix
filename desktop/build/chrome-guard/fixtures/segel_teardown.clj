(defn- stop! [proc uenv]
  (p/destroy-tree proc)
  (p/sh {:extra-env uenv} "segel" "ctl" "(segel.main/close-focused!)"))
