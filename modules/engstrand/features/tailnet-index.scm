(define-module (engstrand features tailnet-index)
  #:use-module (engstrand features packages)
  #:use-module (engstrand services tailscale)
  #:use-module (engstrand packages assets)
  #:use-module (gnu packages curl)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (ice-9 match)
  #:export (%tailnet-sites feature-familiar-tailnet-index))

(define %tailnet-sites
  '(("varv" "https://asahi-guix.tailbf68ad.ts.net:8443/"
     "The agents website and phone app: a tab per session, its conversation and a composer."
     "varv super serve on 127.0.0.1:8766 (Home service varv-super), which publishes itself")
    ("Socratic" "https://asahi-guix.tailbf68ad.ts.net:8445/"
     "Tutor and flashcards for the phone."
     "Home service socratic on 127.0.0.1:8796, root one-shot socratic-serve")
    ("System design prep" "https://asahi-guix.tailbf68ad.ts.net:8444/"
     "The system design flashcard PWA."
     "tailscaled serves ~/projects/system-design-prep/app (root one-shot system-design-prep-serve)")
    ("biogate" "https://asahi-guix.tailbf68ad.ts.net:8446/"
     "Touch ID & iPhone Face ID WebAuthn capability approval UI for this M1 Air."
     "root-owned biogate daemon on 127.0.0.1:8767, root one-shot biogate-serve")
    ("agy" "https://asahi-guix.tailbf68ad.ts.net:8447/"
     "ACP-based phone view for the local agy harness: browse sessions, stream turns, approve permissions."
     "Home service agy-view on 127.0.0.1:8768, root one-shot agy-view-serve")
    ("Reader" "https://guix-builder.tailbf68ad.ts.net/"
     "The feed reader, with its blog suggester behind Find."
     "guix-builder: reader (wrangler dev) on 127.0.0.1:8787, reader-suggester, reader-serve")
    ("Second brain" "https://guix-builder.tailbf68ad.ts.net:8443/"
     "The second brain's page, refreshed nightly."
     "guix-builder: second-brain on 127.0.0.1:8790, second-brain-serve")
    ("Builder status" "https://guix-builder.tailbf68ad.ts.net:10000/"
     "guix-builder live: daemon, builds, load, store and the Zig projects it builds."
     "guix-builder: builder-site on 127.0.0.1:8791, builder-site-serve")))

(define %https-port 443)
(define %directory "/var/lib/tailnet-index")

(define (json-string s)
  (string-append "\""
                 (string-concatenate
                  (map (lambda (c)
                         (case c
                           ((#\") "\\\"")
                           ((#\\) "\\\\")
                           ((#\<) "\\u003c")
                           (else (string c))))
                       (string->list s)))
                 "\""))

(define (sites->json sites)
  (string-append
   "["
   (string-join
    (map (match-lambda
           ((name url description backend)
            (string-append "{\"name\":" (json-string name)
                           ",\"url\":" (json-string url)
                           ",\"description\":" (json-string description)
                           ",\"backend\":" (json-string backend) "}")))
         sites)
    ",")
   "]"))

(define %index-html
  (computed-file "tailnet-index.html"
    #~(begin
        (use-modules (ice-9 textual-ports))
        (let* ((template (call-with-input-file #$(package-asset "modules/engstrand/features/tailnet-index.html")
                           get-string-all))
               (at (string-contains template "@SITES@")))
          (call-with-output-file #$output
            (lambda (port)
              (display (substring template 0 at) port)
              (display #$(sites->json %tailnet-sites) port)
              (display (substring template (+ at (string-length "@SITES@"))) port)))))
    #:options '(#:local-build? #t)))

(define %probe
  (program-file "tailnet-index-probe"
    #~(begin
        (use-modules (ice-9 popen) (ice-9 rdelim) (srfi srfi-1))
        (let* ((urls '#$(map cadr %tailnet-sites))
               (cacert (or (getenv "CURL_CA_BUNDLE")
                           (getenv "SSL_CERT_FILE")
                           (and (file-exists? "/etc/ssl/certs/ca-certificates.crt")
                                "/etc/ssl/certs/ca-certificates.crt")))
               (pipe (apply open-pipe* OPEN_READ #$(file-append curl "/bin/curl")
                            (append (if cacert (list "--cacert" cacert) '())
                                    (list "--parallel" "--parallel-max" "16" "--silent"
                                          "--max-time" "8" "--write-out" "%{url} %{http_code}\n")
                                    (append-map (lambda (url) (list "--output" "/dev/null" url))
                                                urls))))
               (codes (let loop ((acc '()))
                        (let ((line (read-line pipe)))
                          (if (eof-object? line)
                              acc
                              (let ((fields (string-split line #\space)))
                                (loop (if (= (length fields) 2)
                                          (cons (cons (car fields)
                                                      (or (string->number (cadr fields)) 0))
                                                acc)
                                          acc)))))))
               (directory (cadr (command-line)))
               (tmp (string-append directory "/status.json.tmp")))
          (close-pipe pipe)
          (call-with-output-file tmp
            (lambda (port)
              (format port "{\"checked\":~a,\"codes\":{~a}}~%"
                      (current-time)
                      (string-join
                       (map (lambda (url)
                              (format #f "~s:~a" url (or (assoc-ref codes url) 0)))
                            urls)
                       ","))))
          (chmod tmp #o644)
          (rename-file tmp (string-append directory "/status.json"))))))

(define %activation
  #~(begin
      (use-modules (guix build utils))
      (mkdir-p #$%directory)
      (chmod #$%directory #o755)
      (let ((tmp (string-append #$%directory "/index.html.tmp")))
        (copy-file #$%index-html tmp)
        (chmod tmp #o644)
        (rename-file tmp (string-append #$%directory "/index.html")))))

(define %shepherd-services
  (list
   (shepherd-service
    (provision '(tailnet-index-probe))
    (requirement '(tailscaled))
    (documentation "Check every 30 s which tailnet sites answer, for the index page.")
    (modules (cons '(shepherd service timer) %default-modules))
    (start #~(make-timer-constructor
              (calendar-event #:seconds '(0 30))
              (command (list #$%probe #$%directory))
              #:log-file "/var/log/tailnet-index-probe.log"
              #:max-duration 25
              #:wait-for-termination? #t))
    (stop #~(make-timer-destructor))
    (actions (list shepherd-trigger-action)))
   ;; tailscaled denies `tailscale serve` to non-operator users.
   (tailscale-one-shot
    'tailnet-index-serve
    "Publish the index of tailnet sites at the laptop's root over HTTPS."
    "serve" "--bg" (string-append "--https=" (number->string %https-port))
    %directory)))

(define %tailnet-index-services
  (list (simple-service 'familiar-tailnet-index-activation activation-service-type
                        (with-imported-modules '((guix build utils)) %activation))
        (simple-service 'familiar-tailnet-index shepherd-root-service-type
                        %shepherd-services)))

(define (feature-familiar-tailnet-index)
  (feature-package-set
   'familiar-tailnet-index
   #:system-services %tailnet-index-services))
