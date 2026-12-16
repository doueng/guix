#!/usr/bin/env snabb
;; The SCI codemode shim in desktop/pi/agent/extensions/sci-codemode loads the
;; pi-sci checkout (T355): run one program through the installed pi with only
;; that shim and pi-sci's fixture provider, in a throwaway agent directory.
;; pi-sci's own ./check.sh covers the extension itself.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def checkout (or (System/getenv "PI_SCI_DIR") (str (fs/home) "/projects/pi-sci")))
(def shim (str repo "/desktop/pi/agent/extensions/sci-codemode/index.ts"))

(when-not (fs/exists? (str checkout "/dist/sci.js"))
  (binding [*out* *err*] (println "pi-sci-shim: no built checkout at" checkout "; run make build NAME=pi-sci"))
  (System/exit 1))

(let [dir (str (fs/create-temp-dir {:prefix "pi-sci-shim"}))]
  (try
    (spit (str dir "/settings.json")
          (json/generate-string {:defaultTools ["+codemode"] :extensions ["-builtin:codemode"]
                                 :codemode {:mode "only"}}))
    (let [{:keys [exit out err]}
          (p/shell {:dir dir :out :string :err :string :continue true
                    :extra-env {"PI_CODING_AGENT_DIR" dir "PI_SCI_DIR" checkout
                                "PI_SCI_TEST_SCRIPTS" "[\"(text (+ 20 22))\"]"}}
                   "timeout" "60" "pi" "--offline" "--no-extensions" "--no-skills" "--no-prompt-templates"
                   "--no-context-files" "--no-session" "--mode" "json" "--print"
                   "--tools" "read,bash,edit,write,codemode" "--provider" "sci-fixture" "--model" "chat"
                   "--extension" shim "--extension" (str checkout "/test/provider.ts")
                   "Run the fixture program.")]
      (if (and (zero? exit) (str/includes? out "\"text\":\"42\"")
               (str/includes? out "Run restricted Clojure with SCI"))
        (println "pi-sci-shim: pi ran SCI through the shim")
        (do (binding [*out* *err*]
              (println "pi-sci-shim: pi did not run SCI through the shim, exit" exit)
              (println (subs err (max 0 (- (count err) 2000))))
              (println (subs out (max 0 (- (count out) 2000)))))
            (System/exit 1))))
    (finally (fs/delete-tree dir))))
