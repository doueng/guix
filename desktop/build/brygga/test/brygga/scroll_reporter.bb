#!/usr/bin/env snabb
;; verify:scroll's program in a terminal: asks for SGR mouse reports and
;; appends each wheel report (button 64 up, 65 down, then column and row) to
;; the file in argv, one a line: a report is a line scrolled.
(require '[babashka.process :as p])
(def out (first *command-line-args*))
(p/shell {:in (java.io.File. "/dev/tty")} "stty" "raw" "-echo")
(spit out "")
(print "\u001b[?1000h\u001b[?1006hscroll-reporter ready") (flush)
(let [in System/in sb (StringBuilder.)]
  (loop []
    (let [b (.read in)]
      (when (>= b 0)
        (.append sb (char b))
        (when-let [[_ btn col row] (re-find #"\u001b\[<(\d+);(\d+);(\d+)[Mm]" (str sb))]
          (when (#{"64" "65"} btn) (spit out (str btn " " col " " row "\n") :append true))
          (.setLength sb 0))
        (recur)))))
