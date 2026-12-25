(define-module (engstrand packages fonts)
  #:use-module (gnu packages)
  #:use-module (gnu packages fonts)
  #:use-module (guix build-system trivial)
  #:use-module (guix gexp)
  #:use-module (guix packages)
  #:export (font-noto-scripts %desktop-fonts))

(define font-noto-scripts
  (package
    (name "font-noto-scripts")
    (version (package-version font-google-noto))
    (source #f)
    (build-system trivial-build-system)
    (arguments
     (list
      #:modules '((guix build utils))
      #:builder
      #~(begin
          (use-modules (guix build utils))
          (for-each
           (lambda (name)
             (install-file (string-append #$font-google-noto:ttf "/share/fonts/truetype/"
                                          name "-Regular.ttf")
                           (string-append #$output "/share/fonts/truetype")))
           '("NotoNaskhArabicUI" "NotoSansLaoLooped" "NotoSansLisu"
             "NotoSansMath" "NotoSansNKoUnjoined" "NotoSansOldItalic")))))
    (home-page (package-home-page font-google-noto))
    (synopsis "Noto fonts for scripts and maths JuliaMono does not cover")
    (description "The regular weight of the Noto fonts for Arabic, Lao, Lisu, N'Ko,
Old Italic and mathematics.")
    (license (package-license font-google-noto))))

(define %desktop-fonts
  (list font-jetbrains-mono
        font-juliamono
        font-nerd-symbols
        font-wqy-microhei
        font-google-noto-emoji
        font-noto-scripts))
