(define-module (engstrand features video)
  #:use-module (engstrand asahi video)
  #:use-module (engstrand features packages)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages video)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module ((guix licenses) #:prefix license:)
  #:use-module (guix packages)
  #:export (feature-familiar-video
            mpv-unpropagated))

;; Hardware video decode on the AVD and the camera denoiser (T213).  The
;; decoder firmware makes apple_avd probe at boot; nothing decodes on it
;; until a player asks for VA-API: mpv --hwdec=vaapi, or Chrome, whose
;; launcher desktop/bin/chrome-unified turns its VA-API features on by
;; default (CHROME_NO_HWDEC=1 opts out; docs/avd-chrome-decode.html, T460).

(define %avd-firmware-service
  (simple-service 'familiar-avd-firmware firmware-service-type
                  (list asahi-avd-firmware)))

;; libva looks in Mesa's lib/dri unless told otherwise, and Mesa has no VA-API
;; driver for this GPU.
(define %libva-drivers-service
  (simple-service 'familiar-libva-drivers home-environment-variables-service-type
                  '(("LIBVA_DRIVERS_PATH" . "$HOME/.guix-home/profile/lib/dri"))))

;; The flatpak Chrome has its own libva and sees neither the Home profile nor
;; the store.  The driver needs only libva.so.2 and libc.so.6, which Chrome
;; has already loaded, so it runs from the store as it is.  Strip stale
;; store-path grants for previous libva-v4l2-request-avd builds first so the
;; override file does not accumulate dead paths across upgrades.
(define %chrome-libva-service
  (simple-service 'familiar-chrome-libva home-activation-service-type
    #~(begin
        (use-modules (ice-9 textual-ports)
                     (srfi srfi-1))
        (let ((flatpak "/run/current-system/profile/bin/flatpak")
              (override (string-append (getenv "HOME")
                                       "/.local/share/flatpak/overrides/com.google.Chrome")))
          (when (file-exists? override)
            (let* ((lines (string-split (call-with-input-file override get-string-all) #\newline))
                   (clean (map (lambda (line)
                                 (if (string-prefix? "filesystems=" line)
                                     (let* ((rest (substring line (string-length "filesystems=")))
                                            (items (filter (lambda (item)
                                                             (not (or (string-null? item)
                                                                      (string-contains item "-libva-v4l2-request-avd-"))))
                                                           (string-split rest #\;))))
                                       (string-append "filesystems=" (string-join items ";")
                                                      (if (null? items) "" ";")))
                                     line))
                               lines)))
              (call-with-output-file override
                (lambda (port) (display (string-join clean "\n") port)))))
          (when (file-exists? flatpak)
            (system* flatpak "override" "--user"
                     (string-append "--filesystem=" #$libva-v4l2-request-avd ":ro")
                     (string-append "--env=LIBVA_DRIVERS_PATH="
                                    #$libva-v4l2-request-avd "/lib/dri")
                     "com.google.Chrome"))))))

;; Adds a denoised node beside the apple-isp camera; the camera is touched only
;; while an app streams from it.  Settings: ~/.config/aurora-camera-denoise/.
(define %camera-denoise-service
  (simple-service 'familiar-camera-denoise home-shepherd-service-type
    (list (shepherd-service
           (provision '(camera-denoise))
           (requirement '(pipewire wireplumber))
           ;; %user-log-dir lives in (shepherd support); without it the whole
           ;; user shepherd.conf fails to load and no session service starts.
           (modules '((shepherd support)))
           (documentation "Denoise the built-in camera through PipeWire.")
           (respawn? #t)
           (respawn-limit #~'(5 . 60))
           (respawn-delay 5)
           (start #~(make-forkexec-constructor
                     (list #$(file-append camera-denoise
                                          "/bin/aurora-camera-denoise"))
                     #:log-file (string-append %user-log-dir
                                               "/camera-denoise.log")))
           (stop #~(make-kill-destructor))))))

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

(define (feature-familiar-video)
  (feature-package-set
   'familiar-video
   #:home-packages (list libva-v4l2-request-avd libva-utils mpv-unpropagated)
   #:system-services (list %avd-firmware-service)
   #:home-services (list %libva-drivers-service
                         %chrome-libva-service
                         %camera-denoise-service)))
