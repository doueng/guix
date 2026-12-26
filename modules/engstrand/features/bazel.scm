(define-module (engstrand features bazel)
  #:use-module (engstrand features packages)
  #:use-module (engstrand packages bazel)
  #:use-module (engstrand system bazel-cache)
  #:use-module (engstrand system bazel-sandbox)
  #:export (feature-familiar-bazel))

(define (feature-familiar-bazel)
  (feature-package-set
   'familiar-bazel
   #:home-packages (list bazel)
   #:system-services (list %bazel-sandbox-service)
   #:builder-packages (list bazel)
   #:builder-services (cons %bazel-sandbox-service %bazel-cache-services)))
