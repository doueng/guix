;;; The Home Shepherd configuration with only the agents-gw service in it, for unpaired-test.bb.
(use-modules (engstrand features agents-gw)
             (engstrand features packages)
             (gnu home services shepherd)
             (gnu services)
             (srfi srfi-1))

((@@ (gnu home services shepherd) home-shepherd-configuration-file)
 (home-shepherd-configuration
  (daemonize? #f)
  (services
   (append-map service-value
               (filter (lambda (service)
                         (any (lambda (extension)
                                (eq? home-shepherd-service-type
                                     (service-extension-target extension)))
                              (service-type-extensions (service-kind service))))
                       (features->home-services
                        (list (feature-familiar-agents-gw))))))))
