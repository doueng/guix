#!/usr/bin/env snabb
;; Unit tests for desktop/bin/touchid-prep UUID splitting and read-only status.
(require '[babashka.fs :as fs]
         '[clojure.string :as str])

(load-file (str (fs/canonicalize (str (fs/parent (fs/canonicalize *file*)) "/../../bin/touchid-prep"))))

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(let [res (touchid-prep/uuid->hi-lo "ea8adc5b-ec2d-4df1-913b-f0f05ff85367")]
  (check "uuid->hi-lo splits canonical UUID in big-endian halves"
         (and (= "0xea8adc5bec2d4df1" (:hi res))
              (= "0x913bf0f05ff85367" (:lo res))
              (= "apple_sep.os_uuid_hi=0xea8adc5bec2d4df1 apple_sep.os_uuid_lo=0x913bf0f05ff85367" (:cmdline res)))
         (pr-str res)))

(check "uuid->hi-lo normalizes uppercase"
       (= "0x0123456789abcdef" (:hi (touchid-prep/uuid->hi-lo "01234567-89AB-CDEF-0123-456789ABCDEF"))))

(check "uuid->hi-lo rejects malformed input"
       (and (nil? (touchid-prep/uuid->hi-lo "not-a-uuid"))
            (nil? (touchid-prep/uuid->hi-lo "ea8adc5b"))
            (nil? (touchid-prep/uuid->hi-lo nil))))

(let [st (touchid-prep/status-report)]
  (check "status-report returns kernel string"
         (and (string? (:kernel st)) (not (str/blank? (:kernel st))))))

(println (if (zero? @failures) "touchid-prep: all passed" (str "touchid-prep: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
