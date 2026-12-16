;; beatdrop (T492), GravityLinux's speaker stack, as Guix services: the
;; beatdropd system daemon, which owns the speaker PCM and the kernel's 50 ms
;; speaker lease; a one-shot that fetches and verifies this model's Apple
;; tuning; the beatdropd-pw Home service, the PipeWire "Built-in Speakers"
;; sink that feeds it; and the WirePlumber rule that hides the raw speaker
;; and V/I sense nodes from everything else.  Adapted from
;; GravityLinux/beatdropd's deploy/ systemd units.
;;
;; %speaker-stack picks the stack for both the system and Home, so the two
;; cannot disagree: 'asahi (asahi-audio, speakersafetyd, the stock kernel
;; sound modules) or 'beatdrop.  Switching is this one line, then make switch
;; and make home; rolling back is the line again, or the previous generation.
(define-module (engstrand asahi beatdrop)
  #:use-module (srfi srfi-1)
  #:use-module (engstrand asahi kernel)
  #:use-module (engstrand asahi sound)
  #:use-module (engstrand packages beatdrop)
  #:use-module (gnu home services)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu packages admin)
  #:use-module (gnu packages linux)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (gnu system shadow)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:use-module (guix utils)
  #:export (%speaker-stack
            beatdrop?
            %beatdrop-acoustic-id
            %beatdrop-audio-socket
            %beatdrop-wireplumber-conf
            %beatdropd-ensure-config
            asahi-alsa-ucm-conf/beatdrop
            beatdropd-service-type
            home-beatdropd-pw-service-type))

;; The person allowed sound (T492, o10834).  Roll back: 'asahi here, then
;; make switch and reboot (or boot the previous system generation).
(define %speaker-stack 'beatdrop)

(define (beatdrop?)
  (eq? %speaker-stack 'beatdrop))

;; The J313's AcousticID.  Our m1n1 passes no chosen/apple,acoustic-id to
;; Linux, so beatdropd reads it from %beatdrop-dt-root instead of
;; /proc/device-tree.  No speaker-thiele-small either, so the thermal model
;; runs uncalibrated, which Gravity treats as the conservative default.
(define %beatdrop-acoustic-id 4)

;; The hottest the voice coils may get, in C.  Apple's AID4 tuning allows a
;; 135 C hard limit; speakersafetyd's j313.conf stops at t_limit 120 with
;; 15 C of headroom.  beatdropd takes the stricter: transparent to 105 C and
;; never past 120 C (beatdropd-max-coil-c.patch).
(define %beatdrop-max-coil-c 120)

(define %beatdrop-state-dir "/var/lib/beatdropd")
(define %beatdrop-run-dir "/run/beatdropd")
(define %beatdrop-audio-socket (string-append %beatdrop-run-dir "/audio.sock"))
(define %beatdrop-control-socket (string-append %beatdrop-run-dir "/control.sock"))

(define %beatdrop-dt-root
  (computed-file
   "beatdrop-device-tree"
   #~(begin
       (use-modules (rnrs bytevectors) (rnrs io ports))
       (mkdir #$output)
       (mkdir (string-append #$output "/chosen"))
       (call-with-output-file (string-append #$output "/chosen/apple,acoustic-id")
         (lambda (port)
           (let ((bv (make-bytevector 4)))
             ;; Device-tree cells are big-endian.
             (bytevector-u32-set! bv 0 #$%beatdrop-acoustic-id (endianness big))
             (put-bytevector port bv)))))))

(define (beatdropd-command . args)
  #~(list #$(file-append beatdropd "/bin/beatdropd")
          "--config-dir" #$%beatdrop-state-dir
          "--dt-root" #$%beatdrop-dt-root
          #$@args))

;; Gravity's beatdropd-ensure-config, minus its ESP and macOS-volume tiers
;; (this laptop has neither): keep a config that verifies, else fetch AID4's
;; tuning from Apple's CDN into a staging directory, verify it there, and only
;; then move it in.  Runs as beatdropd, which owns the state directory.
;; Exported so desktop/build/beatdrop/test.bb can run it on a scratch one.
(define %beatdropd-ensure-config
  (program-file
   "beatdropd-ensure-config"
   #~(begin
       (use-modules (ice-9 ftw) (ice-9 match))
       ;; The state directory, or another one for a test.
       (define dir (match (command-line) ((_ d) d) (_ #$%beatdrop-state-dir)))
       (define stage (string-append dir "/stage"))
       (define (config? name)
         (and (string-prefix? #$(string-append "AID" (number->string %beatdrop-acoustic-id)) name)
              (string-suffix? ".json" name)))
       (define (configs d) (or (scandir d config?) '()))
       (define (verified? d)
         (and (pair? (configs d))
              ;; eqv?, since a signal leaves no exit value.
              (eqv? 0 (status:exit-val
                       (system* #$(file-append beatdropd "/bin/beatdropd")
                                "--config-dir" d
                                "--dt-root" #$%beatdrop-dt-root
                                "--verify")))))
       (define (clear d)
         (for-each (lambda (f) (delete-file (string-append d "/" f))) (configs d)))
       (unless (verified? dir)
         (unless (file-exists? stage) (mkdir stage #o700))
         (clear stage)
         (system* #$(file-append gravity-beatdrop-extract "/bin/gravity-beatdrop-extract")
                  "--acoustic-id" #$(number->string %beatdrop-acoustic-id)
                  "--fetch-apple" "--output-dir" stage)
         (unless (verified? stage)
           (format (current-error-port) "beatdropd-ensure-config: no verified AID~a config~%"
                   #$%beatdrop-acoustic-id)
           (exit 1))
         (clear dir)
         (for-each (lambda (f)
                     (rename-file (string-append stage "/" f) (string-append dir "/" f)))
                   (configs stage))
         (exit (if (verified? dir) 0 1))))))

(define %beatdropd-accounts
  (list (user-group (name "beatdropd") (system? #t))
        (user-account
         (name "beatdropd")
         (group "beatdropd")
         (supplementary-groups '("audio"))
         (system? #t)
         (comment "Gravity speaker protection daemon")
         (home-directory %beatdrop-state-dir)
         (shell (file-append shadow "/sbin/nologin")))))

(define %beatdropd-activation
  #~(begin
      (let ((user (getpwnam "beatdropd")))
        (for-each (lambda (d mode)
                    (unless (file-exists? d) (mkdir d))
                    (chown d (passwd:uid user) (passwd:gid user))
                    (chmod d mode))
                  (list #$%beatdrop-state-dir #$%beatdrop-run-dir)
                  ;; Readable, so the bring-up checks can watch the coil
                  ;; temperatures in thermal_state.json; nothing here is secret.
                  (list #o755 #o755)))))

(define %beatdropd-shepherd-services
  (list
   (shepherd-service
    (provision '(beatdropd-config))
    (requirement '(file-systems networking user-processes))
    (one-shot? #t)
    (documentation "Fetch and verify AID4's speaker tuning for beatdropd.")
    (start #~(lambda _
               (eqv? 0 (status:exit-val
                        (spawn-command (list #$%beatdropd-ensure-config)
                                       #:user "beatdropd" #:group "beatdropd"
                                       ;; The extractor fetches from Apple over HTTPS.
                                       #:environment-variables
                                       '("SSL_CERT_DIR=/etc/ssl/certs"
                                         "SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt")
                                       #:log-file "/var/log/beatdropd-config.log"))))))
   (shepherd-service
    (provision '(beatdropd))
    (requirement '(beatdropd-config udev user-processes))
    (documentation "beatdropd: Apple's speaker tuning and the speaker safety lease.")
    ;; Respawn, as Gravity's Restart=on-failure: while it is down the kernel
    ;; module keeps the amplifiers muted.
    (respawn? #t)
    (respawn-delay 5)
    ;; Gravity's macaudio hands the speaker lease only to a CAP_SYS_RAWIO
    ;; process, so capsh drops to beatdropd (and its groups, audio among
    ;; them) keeping that one capability, as Gravity's unit does with
    ;; AmbientCapabilities, CapabilityBoundingSet and NoNewPrivileges.  It
    ;; drops every other capability the kernel knows, CAP_SYS_RAWIO being 17,
    ;; from the bounding set first, while it still may.  (Guix's util-linux
    ;; has no setpriv.)
    (start #~(make-forkexec-constructor
              (let ((command #$(beatdropd-command
                                "--state-file" (string-append %beatdrop-state-dir "/thermal_state.json")
                                "--max-coil-c" (number->string %beatdrop-max-coil-c)
                                "--audio-socket" %beatdrop-audio-socket
                                "--control-socket" %beatdrop-control-socket)))
               (append
                (list #$(file-append libcap "/sbin/capsh")
                      (string-append
                       "--drop="
                       (string-join
                        (map number->string
                             (delete 17 (iota (+ 1 (call-with-input-file
                                                       "/proc/sys/kernel/cap_last_cap"
                                                     read)))))
                        ","))
                      "--keep=1" "--user=beatdropd" "--iab=^cap_sys_rawio"
                      "--no-new-privs"
                      ;; capsh execs --shell with the arguments after --.
                      (string-append "--shell=" (car command))
                      "--")
                (cdr command)))
              ;; beatdropd asks for SCHED_FIFO 70 and mlockall itself.
              #:resource-limits '((rtprio 95 95) (memlock #f #f))
              #:log-file "/var/log/beatdropd.log"))
    (stop #~(make-kill-destructor)))))

(define beatdropd-service-type
  (service-type
   (name 'beatdropd)
   (extensions
    (list (service-extension account-service-type (const %beatdropd-accounts))
          (service-extension activation-service-type (const %beatdropd-activation))
          (service-extension shepherd-root-service-type (const %beatdropd-shepherd-services))
          (service-extension profile-service-type (const (list beatdropd gravity-beatdrop-extract)))))
   (default-value #f)
   (description "Run GravityLinux's beatdropd speaker daemon in place of speakersafetyd.")))

;; Gravity's macaudio locks 'Speaker Playback Mux' and 'Speaker Switch'
;; read-only in lease_only mode, and beatdropd owns hw:AppleJ313,1 exclusively.
;; Stock asahi-alsa-ucm-conf tries to cset both in HiFi's EnableSequence and
;; exposes SectionDevice."Speaker", which makes ALSA UCM reject the entire HiFi
;; verb and drops card 0 (the 3.5 mm headphone jack and headset mic) from
;; PipeWire.  Replace the J313 UCM entry with a headphones-only HiFi verb.
(define asahi-alsa-ucm-conf/beatdrop
  (package
    (inherit asahi-alsa-ucm-conf)
    (name "asahi-alsa-ucm-conf-beatdrop")
    (arguments
     (substitute-keyword-arguments (package-arguments asahi-alsa-ucm-conf)
       ((#:phases phases '%standard-phases)
        #~(modify-phases #$phases
            (add-after 'add-alsa-ucm-conf 'beatdrop-j313-ucm
              (lambda* (#:key outputs #:allow-other-keys)
                (let* ((out (assoc-ref outputs "out"))
                       (base (string-append out "/share/alsa/ucm2/conf.d/macaudio")))
                  (call-with-output-file (string-append base "/laptops/HiFi-beatdrop.conf")
                    (lambda (port)
                      (display "# beatdrop owns the speakers and locks Speaker Playback Mux / Speaker Switch\n" port)
                      (display "# read-only (T492), so expose only the headphone jack and headset mic on hw:0.\n" port)
                      (display "SectionVerb {\n" port)
                      (display "\tEnableSequence [\n" port)
                      (display "\t\tcset \"name='Headphone Playback Mux' 'Primary'\"\n" port)
                      (display "\t]\n\n" port)
                      (display "\tValue {\n" port)
                      (display "\t\tTQ \"HiFi\"\n" port)
                      (display "\t}\n" port)
                      (display "}\n\n" port)
                      (display "Include.hp.File \"/conf.d/macaudio/cs42l83/Headphones.conf\"\n" port)))
                  (call-with-output-file (string-append base "/MacBook Air J313.conf")
                    (lambda (port)
                      (display "Syntax 6\n\n" port)
                      (display "SectionUseCase.\"HiFi\" {\n" port)
                      (display "\tComment \"Default\"\n" port)
                      (display "\tDefine.JackDevice \"0\"\n" port)
                      (display "\tFile \"/conf.d/macaudio/laptops/HiFi-beatdrop.conf\"\n" port)
                      (display "}\n" port))))))))))))

;; Gravity's 99-beatdropd.conf matches alsa.name ~ speaker/sense, but our
;; kernel leaves alsa.name empty, so match the J313's PCMs by path as
;; asahi-audio does: device 1 is the speakers, device 2 the V/I sense.
;; Belt-and-suspenders alongside asahi-alsa-ucm-conf/beatdrop: keeps raw
;; speaker/sense nodes hidden and asahi-audio's speaker filter off while
;; the microphone filter and the headphone jack stay.
(define %beatdrop-wireplumber-conf
  (plain-file "99-beatdropd.conf"
              "# beatdropd owns these PCMs; beatdropd-pw is the speaker sink (T492).
monitor.alsa.rules = [
    {
        matches = [
            { api.alsa.path = \"hw:AppleJ313,1\" }
            { api.alsa.path = \"hw:AppleJ313,2\" }
        ]
        actions = {
            update-props = {
                node.disabled = true
            }
        }
    }
]
"))

(define (home-beatdropd-pw-shepherd-services _)
  (list
   (shepherd-service
    (provision '(beatdropd-pw))
    (modules '((shepherd support)))
    (requirement '(pipewire))
    (documentation "The Built-in Speakers sink that feeds beatdropd.")
    (respawn? #t)
    (respawn-delay 1)
    (start #~(make-forkexec-constructor
              (list #$(file-append beatdropd-pw "/bin/beatdropd-pw")
                    "--audio-socket" #$%beatdrop-audio-socket)
              #:environment-variables
              (list (string-append "XDG_RUNTIME_DIR="
                                   (or (getenv "XDG_RUNTIME_DIR")
                                       (format #f "/run/user/~a" (getuid)))))
              #:log-file (string-append %user-log-dir "/beatdropd-pw.log")))
    (stop #~(make-kill-destructor)))))

(define home-beatdropd-pw-service-type
  (service-type
   (name 'beatdropd-pw)
   (extensions
    (list (service-extension home-shepherd-service-type
                             home-beatdropd-pw-shepherd-services)))
   (default-value #f)
   (description "Run beatdropd-pw, the PipeWire sink in front of beatdropd.")))
