(let [chunk (byte-array 65536 (byte 7))
      o (java.io.ByteArrayOutputStream.)]
  (dotimes [_ 64] (.write o chunk 0 65536))
  (let [in (java.io.DataInputStream. (java.io.ByteArrayInputStream. (.toByteArray o)))
        buf (byte-array 65536)]
    (dotimes [_ 64] (.readFully in buf))
    (println (.size o) (aget buf 65535))))
