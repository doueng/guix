(define-module (engstrand packages mpv)
  #:use-module (gnu packages video)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (mpv-unpropagated))

;; mpv and yt-dlp for desktop/bin/yt-play (T489), as links to their store
;; binaries: mpv propagates lua 5.2, which would clash with the profile's lua,
;; and a link carries no propagated inputs.  mpv's ytdl hook already names
;; Guix's yt-dlp by its store path; yt-play prefers a newer one from
;; ~/.local/share/yt-play (yt-play update-ytdlp).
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
