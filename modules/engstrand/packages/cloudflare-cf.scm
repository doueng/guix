(define-module (engstrand packages cloudflare-cf)
  #:use-module (engstrand packages cloudflare-cf-modules)
  #:use-module (gnu packages base)
  #:use-module (gnu packages bash)
  #:use-module (gnu packages compression)
  #:use-module (gnu packages elf)
  #:use-module (gnu packages gcc)
  #:use-module (gnu packages node)
  #:use-module (guix base32)
  #:use-module (guix build-system trivial)
  #:use-module (guix download)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module ((guix licenses) #:prefix license:))

(define-public cloudflare-cf
  (package
    (name "cloudflare-cf")
    (version cloudflare-cf-version)
    (source #f)
    (build-system trivial-build-system)
    (native-inputs (list coreutils gzip patchelf tar))
    (inputs (list bash-minimal `(,gcc "lib") glibc node))
    (supported-systems '("aarch64-linux"))
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils))
          (let* ((lib (string-append #$output "/lib"))
                 (bin (string-append #$output "/bin"))
                 (modules (string-append lib "/node_modules"))
                 (patchelf #$(file-append (this-package-native-input "patchelf") "/bin/patchelf")))
            (setenv "PATH" (string-append #$(this-package-native-input "gzip") "/bin:"
                                           #$(this-package-native-input "coreutils") "/bin"))
            (for-each (lambda (entry)
                        (let ((dir (string-append lib "/" (car entry))))
                          (mkdir-p dir)
                          (invoke #$(file-append (this-package-native-input "tar") "/bin/tar")
                                  "xzf" (cdr entry) "-C" dir "--strip-components=1")))
                      (list #$@(map (lambda (module)
                                      (let ((path (car module)) (url (cadr module)) (hash (caddr module)))
                                        #~(cons #$path
                                                #$(origin
                                                    (method url-fetch)
                                                    (uri url)
                                                    (hash (content-hash (nix-base32-string->bytevector hash)
                                                                        sha512))))))
                                    cloudflare-cf-modules)))
            (invoke "chmod" "-R" "u+rwX,go+rX" lib)
            (invoke patchelf "--set-interpreter"
                    #$(file-append glibc "/lib/ld-linux-aarch64.so.1")
                    "--set-rpath" #$(file-append glibc "/lib")
                    (string-append modules "/@cloudflare/workerd-linux-arm64/bin/workerd"))
            (for-each (lambda (file)
                        (invoke patchelf "--add-rpath"
                                (string-append #$(this-package-input "gcc") "/lib") file))
                      (append (find-files (string-append modules "/@img/sharp-linux-arm64") "\\.node$")
                              (find-files (string-append modules "/@img/sharp-libvips-linux-arm64")
                                          "\\.so")))
            (mkdir-p bin)
            (for-each (lambda (name)
                        (let ((wrapper (string-append bin "/" name)))
                          (call-with-output-file wrapper
                            (lambda (port)
                              (format port "#!~a~%exec ~a ~a \"$@\"~%"
                                      #$(file-append bash-minimal "/bin/sh")
                                      #$(file-append node "/bin/node")
                                      (string-append modules "/cf/bin/cf"))))
                          (chmod wrapper #o555)))
                      '("cf" "cloudflare"))))))
    (synopsis "Command line for the Cloudflare API")
    (description "cf manages Cloudflare resources such as Workers, R2 buckets
and DNS from the command line, with one command per API operation.  This package
installs the npm release with its dependencies, each pinned by the hash npm
records, and patches the prebuilt workerd runtime to run on Guix System.")
    (home-page "https://developers.cloudflare.com")
    (license (list license:expat license:asl2.0))))
