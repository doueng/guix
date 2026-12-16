(define-module (engstrand packages mpv)
  #:use-module (gnu packages video)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (mpv-unpropagated))

(define mpv-unpropagated
  (package
    (name "mpv-unpropagated")
    (version (package-version mpv))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list #:builder
           #~(begin
               (mkdir #$output)
               (mkdir (string-append #$output "/bin"))
               (symlink #$(file-append mpv "/bin/mpv")
                        (string-append #$output "/bin/mpv"))
               (symlink #$(file-append yt-dlp "/bin/yt-dlp")
                        (string-append #$output "/bin/yt-dlp")))))
    (synopsis "mpv and yt-dlp without mpv's propagated lua")
    (description "Links to the mpv and yt-dlp binaries, for a profile that
has its own lua.")
    (home-page "https://mpv.io")
    (license license:gpl2+)))
