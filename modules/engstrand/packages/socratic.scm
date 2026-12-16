;; Socratic (T266): a Socratic tutor with FSRS spaced repetition, served to
;; the phone. Built from the checkout, like second-brain and skal: the
;; server's Clojure, the subjects, and release/, the phone app and parameter
;; optimiser that `bb build` compiles there. The optimiser's npm runtime
;; (fsrs-rs as WebAssembly and its loader) comes from the npm registry by hash.
(define-module (engstrand packages socratic)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages node)
  #:use-module (gnu packages sqlite)
  #:use-module (guix build-system copy)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define %checkout (checkout-dir "SOCRATIC_DIR" "socratic"))

;; What the server needs, never ./data, where the store and sessions live.
(define (source-file? file stat)
  (let ((rel (if (string-prefix? %checkout file)
                 (string-drop file (string-length %checkout))
                 file)))
    (or (string=? rel "")
        (member rel '("/bb.edn" "/README.md" "/NOTICE.md"))
        (string-prefix? "/src" rel)
        (string-prefix? "/resources" rel)
        (string-prefix? "/subjects" rel)
        (string-prefix? "/release" rel)
        (string-prefix? "/test" rel))))

(define (npm name version file hash)
  (origin
    (method url-fetch)
    (uri (string-append "https://registry.npmjs.org/" name "/-/" file "-" version ".tgz"))
    (sha256 (base32 hash))))

;; The optimiser's runtime: @open-spaced-repetition/binding (fsrs-rs for
;; WASI, MIT) and what its loader requires, at package-lock.json's versions.
(define %optimiser-modules
  `(("@open-spaced-repetition/binding"
     ,(npm "@open-spaced-repetition/binding" "0.6.3" "binding"
           "1lfqdzrsyaa2yac98ljh5g1ihfv82ch0dyr9yibxjgrnwn0pwf5c"))
    ("@napi-rs/wasm-runtime"
     ,(npm "@napi-rs/wasm-runtime" "1.2.6" "wasm-runtime"
           "058qn3q5pyy8nwfcl4cs57dhn0497k7sryg35m2l6wvi0xzmkz29"))
    ("@emnapi/core"
     ,(npm "@emnapi/core" "1.11.3" "core"
           "1pinj41z4adw6vqb41hx2smqqkzr9b7vxnpxb8p74r6gjyhjm41g"))
    ("@emnapi/runtime"
     ,(npm "@emnapi/runtime" "1.11.3" "runtime"
           "0jaykdkjap399v92d0krwrc6y068vkxmr6jzsqv18mcbl09qksz6"))
    ("@emnapi/wasi-threads"
     ,(npm "@emnapi/wasi-threads" "1.2.3" "wasi-threads"
           "0cyymjb7zjf7ln2b7mlwqn8cc8hs3asgkzbazl9i7pngivfikz71"))
    ("@tybys/wasm-util"
     ,(npm "@tybys/wasm-util" "0.10.5" "wasm-util"
           "16alr54xhn2ivw88p1vh24sizfjn2j3bvdllqpsk69fx7y435pig"))
    ("tslib"
     ,(npm "tslib" "2.9.1" "tslib"
           "02k782x297dqwiilc0vmgdcf5gwlmsvc2g24hsq63hqjnm3ax4l0"))))

(define-public socratic
  (package
    (name "socratic")
    (version "0.1.0")
    (source (begin
              (unless (file-exists? (string-append %checkout "/release/optimise.mjs"))
                (error "socratic: missing release/optimise.mjs in checkout" %checkout))
              (local-file %checkout "socratic-checkout"
                          #:recursive? #t
                          #:select? source-file?)))
    (build-system copy-build-system)
    (arguments
     (list
      #:install-plan #~'(("bb.edn" "share/socratic/")
                         ("README.md" "share/socratic/")
                         ("NOTICE.md" "share/socratic/")
                         ("src" "share/socratic/src")
                         ("resources" "share/socratic/resources")
                         ("subjects" "share/socratic/subjects")
                         ("release" "share/socratic/release"))
      #:phases
      #~(modify-phases %standard-phases
          (add-before 'install 'run-tests
            (lambda* (#:key tests? #:allow-other-keys)
              ;; The pure tests; the server and e2e tests need curl, Claude's stand-in and a display.
              (when tests?
                (setenv "HOME" (getcwd))
                (setenv "SOCRATIC_SQLITE_LIB" #$(file-append sqlite "/lib/libsqlite3.so.0"))
                (invoke #$(file-append %bb "/bin/snabb") "-cp" "src:resources:test"
                        "-m" "socratic.test-runner" "socratic.refs-test" "socratic.tutor-test"
                        "socratic.sync-property-test" "socratic.deck-property-test"))))
          (add-after 'install 'optimiser-modules
            (lambda _
              (for-each
               (lambda (name tarball)
                 (let ((dir (string-append #$output "/share/socratic/release/node_modules/" name)))
                   (mkdir-p dir)
                   (invoke #$(file-append tar "/bin/tar") "xzf" tarball "-C" dir
                           "--strip-components=1" "--no-same-owner")))
               '#$(map car %optimiser-modules)
               (list #$@(map cadr %optimiser-modules)))))
          (add-after 'optimiser-modules 'wrap
            (lambda _
              (let ((bin (string-append #$output "/bin/socratic"))
                    (share (string-append #$output "/share/socratic")))
                (mkdir-p (dirname bin))
                (call-with-output-file bin
                  (lambda (port)
                    (format port "#!~a/bin/bash
export SOCRATIC_STATIC=${SOCRATIC_STATIC:-~a/release/public}
export SOCRATIC_SUBJECTS=${SOCRATIC_SUBJECTS:-~a/subjects}
export SOCRATIC_OPTIMISE=~a/release/optimise.mjs
export SOCRATIC_NODE=~a/bin/node
export SOCRATIC_SQLITE_LIB=~a/lib/libsqlite3.so.0
exec ~a/bin/bb -cp ~a/src:~a/resources -m socratic.server \"$@\"~%"
                            #$bash-minimal share share share #$node #$sqlite
                            #$%bb share share)))
                (chmod bin #o555)))))))
    (native-inputs (list sqlite tar gzip))
    (inputs (list %bb bash-minimal node sqlite))
    (supported-systems '("aarch64-linux"))
    (synopsis "Socratic tutor with FSRS spaced repetition, for the phone")
    (description "Socratic teaches a text by questioning, with Jane Street's
socratic-tutor method run by Claude Code, and turns what the learner grasps or
misses into flashcards scheduled by FSRS.  It serves a phone app on loopback.")
    (home-page "file:///home/engstrand/projects/socratic")
    (license #f)))
