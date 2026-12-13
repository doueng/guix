(ns varv.wake
  "A waker: a thread that has nothing to do sleeps in `wait!` until another
  pokes it or its timeout ends, instead of waking on a short fixed sleep to look
  for work. Pokes while it works are kept, so the next wait! returns at once;
  pokes while it sleeps coalesce into one wake-up.")

(defn waker [] (atom (promise)))

(defn poke!
  "Wake W's waiting thread now, or make its next wait! return at once."
  [w]
  (deliver @w true)
  nil)

(defn wait!
  "Block until W is poked or MS pass. Returns true when it was poked."
  [w ms]
  (let [p @w
        poked (deref p (long (max 0 ms)) false)]
    ;; A poke that lands after the deref is consumed here: the caller is about to look anyway.
    (compare-and-set! w p (promise))
    (boolean poked)))
