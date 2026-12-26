(define-module (engstrand features audio)
  #:use-module (engstrand asahi beatdrop)
  #:use-module (engstrand asahi home-sound)
  #:use-module (engstrand asahi kernel)
  #:use-module ((engstrand asahi sound) #:prefix asahi:)
  #:use-module (engstrand features packages)
  #:use-module (gnu services)
  #:use-module (gnu services dbus)
  #:use-module (gnu services desktop)
  #:use-module (gnu services sound)
  #:export (feature-familiar-audio))

(define (feature-familiar-audio)
  (feature-package-set
   'familiar-audio
   #:kernel-modules (if (beatdrop?) (list make-macaudio-module) '())
   #:system-services
   (list (service asahi:alsa-service-type
                  (asahi:alsa-configuration
                   (alsa-ucm-conf (if (beatdrop?)
                                      asahi-alsa-ucm-conf/beatdrop
                                      asahi:asahi-alsa-ucm-conf))))
         (if (beatdrop?)
             (service beatdropd-service-type)
             (service speakersafetyd-service-type))
         (service rtkit-service-type))
   #:home-services
   (append (list (service home-pipewire-service-type
                          (home-pipewire-configuration
                           (pipewire-debug "W")
                           (wireplumber-debug "W"))))
           (if (beatdrop?)
               (list (service home-beatdropd-pw-service-type))
               '()))))
