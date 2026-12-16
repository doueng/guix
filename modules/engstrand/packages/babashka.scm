(define-module (engstrand packages babashka)
  #:use-module (engstrand packages pins)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define babashka-version (pin 'babashka 'version))

(define-public babashka
  (let ((version babashka-version))
    (release-binary
     #:name "babashka"
     #:version version
     #:uri (string-append "https://github.com/babashka/babashka/releases/download/v"
                          version "/babashka-" version "-linux-aarch64-static.tar.gz")
     #:hash (pin 'babashka 'hash)
     #:install-plan '(("bb" "bin/bb"))
     #:dynamic '("bin/bb")
     #:synopsis "Native Clojure scripting runtime"
     #:home-page "https://babashka.org/"
     #:license license:epl1.0)))
