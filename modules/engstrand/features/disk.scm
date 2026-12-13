(define-module (engstrand features disk)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-disk))

;; Disk headroom (T458): daily, disk-prune wipes Zig caches over 4G and drops
;; ~/.cache entries idle for 30 days, librarian checkouts unfetched for 60, and
;; Home and Guix generations older than a week but the newest ten
;; (desktop/lib/disk_prune.clj).  The system's hourly guix gc then frees their
;; store items while / has under 25G free (system/asahi.scm), and obs alert
;; warns below 15G or 15%.  disk-prune -n shows what it would free.
(define %disk-prune-service
  (simple-service 'familiar-disk-prune home-shepherd-service-type
    (list (home-timer-service
           'disk-prune
           "41 12 * * *"
           '("~/.local/bin/disk-prune")
           "Free Zig caches, idle caches and checkouts, and old Home and Guix generations."
           #:max-duration 1800))))

(define (feature-familiar-disk)
  (feature-package-set
   'familiar-disk
   #:home-services (list %disk-prune-service)))
