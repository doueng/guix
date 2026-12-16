(define-module (engstrand features jobhunt)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (engstrand packages ntn)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-jobhunt))

(define %jobhunt-services
  (simple-service 'familiar-jobhunt home-shepherd-service-type
    (list (home-timer-service
           'jobhunt-morning
           "30 7 * * *"
           '("~/.local/bin/jobhunt" "morning")
           "Scan the job boards into the Notion Shortlist, then write the Daily Brief and notify."
           #:max-duration 900)
          (home-timer-service
           'jobhunt-diary
           "30 21 * * *"
           '("~/.local/bin/jobhunt" "diary-window")
           "Open a small window asking for tonight's one-line diary entry."
           #:max-duration 60))))

(define (feature-familiar-jobhunt)
  (feature-package-set
   'familiar-jobhunt
   #:home-packages (list ntn)
   #:home-services (list %jobhunt-services)))
