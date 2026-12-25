(define-module (engstrand features second-brain)
  #:use-module (engstrand features packages)
  #:use-module (engstrand features shepherd)
  #:use-module (gnu home services shepherd)
  #:use-module (gnu services)
  #:export (feature-familiar-second-brain))

(define %second-brain-push-service
  (simple-service 'familiar-second-brain-push home-shepherd-service-type
    (list (home-timer-service
           'second-brain-push
           "41 * * * *"
           '("~/.local/bin/second-brain-push" "chrome")
           "Push Chrome's bookmarks to the builder's second brain when they change."
           #:max-duration 300)
          (home-timer-service
           'second-brain-push-x
           "23 */4 * * *"
           '("~/.local/bin/second-brain-push" "x-api")
           "Push new X bookmarks to the builder's second brain once X is set up."
           #:max-duration 600)
          (home-timer-service
           'second-brain-push-github
           "17 */2 * * *"
           '("~/.local/bin/second-brain-push" "github")
           "Push starred GitHub repos and their READMEs to the builder's second brain when they change."
           #:max-duration 900)
          (home-timer-service
           'second-brain-summarize
           "15 22 * * *"
           '("~/.local/bin/second-brain-push" "summarize" "--limit" "30")
           "Summarize new saves with a model through OpenRouter and push the summaries to the builder."
           #:max-duration 2400)
          (home-timer-service
           'second-brain-radar
           "30 10 * * 0"
           '("~/.local/bin/second-brain-push" "radar")
           "Propose improvements and projects from recent saves and push them to the builder."
           #:max-duration 600))))

(define (feature-familiar-second-brain)
  (feature-package-set
   'familiar-second-brain
   #:home-services (list %second-brain-push-service)))
