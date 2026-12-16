#!/usr/bin/env snabb
(let [w 2048 h 3072
      px (byte-array (* w h 4))
      _ (java.util.Arrays/fill px (unchecked-byte 0x7f))
      b64 (.encodeToString (java.util.Base64/getEncoder) px)
      out (java.io.BufferedOutputStream. System/out 1048576)
      put (fn [^String s] (.write out (.getBytes s "ISO-8859-1")))]
  (loop [i 0 first? true]
    (when (< i (count b64))
      (let [j (min (count b64) (+ i 4096))]
        (put (str "\u001b_G" (when first? (str "a=T,f=32,s=" w ",v=" h ",c=40,r=10,"))
                  "m=" (if (< j (count b64)) 1 0) ";" (subs b64 i j) "\u001b\\"))
        (recur j false))))
  (put "\r\n")
  (.flush out)
  (println (apply str (repeat 20 (first (.getName (java.io.File. (System/getProperty "user.dir")))))))
  (Thread/sleep 100000000))
