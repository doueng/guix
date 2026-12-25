(define-module (engstrand packages agents-gw)
  #:use-module (engstrand packages assets)
  #:use-module (engstrand packages snabb)
  #:use-module (engstrand packages zig)
  #:use-module (guix build-system gnu)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (agents-gw))

(define (agents-gw-source-dir)
  (checkout-dir "AGENTS_GW_DIR" "agents-gw"))

(define (virke-source-dir)
  (checkout-dir "VIRKE_DIR" "virke"))

(define (malm-source-dir)
  (checkout-dir "MALM_DIR" "malm"))

(define (path-has-dir? file dir)
  (or (string-contains file (string-append "/" dir "/"))
      (string-suffix? (string-append "/" dir) file)))

(define (keep-file? file _stat)
  (not (or (path-has-dir? file ".jj")
           (path-has-dir? file ".git")
           (path-has-dir? file ".zig-cache")
           (path-has-dir? file "zig-out"))))

(define agents-gw
  (package
    (name "agents-gw")
    (version "0.1.0")
    (source (local-file (agents-gw-source-dir) "agents-gw-src"
                        #:recursive? #t
                        #:select? keep-file?))
    (build-system gnu-build-system)
    (supported-systems '("aarch64-linux"))
    (native-inputs (list snabb zig-0.17))
    (arguments
     (list
      #:tests? #f
      #:phases
      #~(modify-phases %standard-phases
          (delete 'configure)
          ;; build.zig.zon names virke as ../virke.
          (add-after 'unpack 'add-siblings
            (lambda _
              (define (add from to)
                (copy-recursively from to #:log (%make-void-port "w")))
              (add #$(local-file (virke-source-dir) "virke-src"
                                 #:recursive? #t
                                 #:select? keep-file?)
                   "../virke")
              ;; Only the compiler, so malm's tests and docs do not rebuild this.
              (add #$(local-file (string-append (malm-source-dir) "/src") "malm-compiler-src"
                                 #:recursive? #t)
                   "../malm/src")
              (add #$(local-file (string-append (malm-source-dir) "/bin") "malm-compiler-bin"
                                 #:recursive? #t)
                   "../malm/bin")
              (patch-shebang "../malm/bin/malm")))
          (replace 'build
            (lambda _
              (setenv "ZIG_GLOBAL_CACHE_DIR" "/tmp/agents-gw-zig-cache")
              (setenv "ZIG_LOCAL_CACHE_DIR" "/tmp/agents-gw-zig-local")
              (invoke "zig" "build" "-Drelease=true"
                      (string-append "-Dmalm=" (canonicalize-path "../malm/bin/malm"))
                      "--prefix" #$output)))
          (delete 'install))))
    (home-page "https://github.com/doueng/guix")
    (synopsis "Gateway between the Agents iPhone app and this laptop")
    (description "agents-gw is a Zig daemon that speaks AMP/1 over UDP to the
Agents iPhone app.  It carries Kaj terminals itself.  The varv inbox, agent
sessions, jj and docs come from a snabb helper that it runs from the ~/guix
checkout, on varv's classpath.")
    (license license:expat)))
