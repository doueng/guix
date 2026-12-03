(define-module (engstrand packages babashka)
  #:use-module (engstrand packages release-binary)
  #:use-module ((guix licenses) #:prefix license:))

(define babashka-version "1.13.229")

(define-public babashka
  (let ((version babashka-version))
    (release-binary
     #:name "babashka"
     #:version version
     #:uri (string-append "https://github.com/babashka/babashka/releases/download/v"
                          version "/babashka-" version "-linux-aarch64-static.tar.gz")
     #:hash "15lhszid6nhhfd3h8r2q3kx30gwfjjadbwrlnp9qyvgy1qhrannq"
     #:install-plan '(("bb" "bin/bb"))
     #:dynamic '("bin/bb")
     #:synopsis "Native Clojure scripting runtime"
     #:home-page "https://babashka.org/"
     #:license license:epl1.0)))
