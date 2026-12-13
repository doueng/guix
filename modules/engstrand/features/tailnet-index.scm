(define-module (engstrand features tailnet-index)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features tailscale)
  #:use-module (engstrand packages assets)
  #:use-module (gnu packages curl)
  #:use-module (gnu services)
  #:use-module (gnu services shepherd)
  #:use-module (guix gexp)
  #:use-module (ice-9 match)
  #:export (%tailnet-sites feature-familiar-tailnet-index))

;; Every site served over Tailscale, the one list the index page at
;; https://asahi-guix.tailbf68ad.ts.net/ is built from (T481): name, URL,
;; one line on what it is, and what serves it.  Add a site's line here when
;; you add its `tailscale serve'.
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
    ("Reader" "https://guix-builder.tailbf68ad.ts.net/"
     "The feed reader, with its blog suggester behind Find."
     "guix-builder: reader (wrangler dev) on 127.0.0.1:8787, reader-suggester, reader-serve")
    ("Second brain" "https://guix-builder.tailbf68ad.ts.net:8443/"
     "The second brain's page, refreshed nightly."
     "guix-builder: second-brain on 127.0.0.1:8790, second-brain-serve")))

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

;; The page with the list inlined, so it draws at once from one request.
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

;; Write DIRECTORY/status.json, {"checked": epoch seconds, "codes": {url: HTTP code}},
;; from one parallel curl; 0 means no answer.  The page counts 2xx to 4xx
;; as up, so tailscale serve's 502 for a stopped backend reads as down.
(define %probe
  (program-file "tailnet-index-probe"
    #~(begin
        (use-modules (ice-9 popen) (ice-9 rdelim) (srfi srfi-1))
        (let* ((urls '#$(map cadr %tailnet-sites))
               (pipe (apply open-pipe* OPEN_READ #$(file-append curl "/bin/curl")
                            "--parallel" "--parallel-max" "16" "--silent"
                            "--max-time" "8" "--write-out" "%{url} %{http_code}\n"
                            (append-map (lambda (url) (list "--output" "/dev/null" url))
                                        urls)))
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
   ;; A root one-shot: tailscaled denies `tailscale serve' to a non-operator
   ;; user (T466).  serve, never funnel, keeps it on the tailnet.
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
