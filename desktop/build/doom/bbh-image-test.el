;;; bbh-image-test.el --- images under their path in tty Emacs -*- lexical-binding: t; -*-
;; emacs --batch -l desktop/build/doom/bbh-image-test.el
;; desktop/configs/doom/bbh-image.el: the Kitty graphics command it sends,
;; the Unicode placeholder cells it shows, where it puts them, that each
;; terminal gets an image once, and the gallery.  rexg.gfx-check and bb
;; image-check (desktop/build/ghostty-rex) cover the way to the screen.

(require 'ert)
(require 'cl-lib)
(defvar bbh-image-test--root (expand-file-name "../../../" (file-name-directory load-file-name)))
(defvar bbh-image-test--dir (file-name-as-directory (make-temp-file "bbh-image-test" t)))
(setenv "BBH_IMAGE_DIR" bbh-image-test--dir)
(load (expand-file-name "desktop/configs/doom/bbh-image.el" bbh-image-test--root) nil t)

(defvar bbh-image-test--sent nil "Strings sent to a terminal, newest first.")
(advice-add 'send-string-to-terminal :override (lambda (s &rest _) (push s bbh-image-test--sent)))

(defun bbh-image-test--png (file w h)
  "Write the 24 header bytes of a W x H PNG to FILE."
  (make-directory (file-name-directory file) t)
  (let ((u32 (lambda (n) (unibyte-string (logand (ash n -24) 255) (logand (ash n -16) 255)
                                         (logand (ash n -8) 255) (logand n 255)))))
    (with-temp-file file
      (set-buffer-multibyte nil)
      (insert "\x89PNG\r\n\x1a\n" (funcall u32 13) "IHDR" (funcall u32 w) (funcall u32 h))))
  file)

(defvar bbh-image-test--png
  (bbh-image-test--png (concat bbh-image-test--dir "2026-11-26/111308-robot/01.png") 1536 1024))

(ert-deftest bbh-image-reads-a-png-header ()
  (should (equal '(1536 . 1024) (eng/bbh-image--png-size bbh-image-test--png)))
  (let ((not-png (make-temp-file "bbh-image" nil ".png" "hello, not a picture at all")))
    (should-not (eng/bbh-image--png-size not-png))))

(ert-deftest bbh-image-command-names-the-file-and-a-virtual-placement ()
  (should (equal (concat "\e_Ga=T,U=1,q=2,f=100,t=f,i=7,c=3,r=2;"
                         (base64-encode-string "/tmp/x.png" t) "\e\\")
                 (eng/bbh-image--command "/tmp/x.png" 7 3 2))))

(ert-deftest bbh-image-cells-carry-the-id-row-and-column ()
  (let* ((id #x12ab34) (s (eng/bbh-image--cells id 3 2)) (d eng/bbh-image--diacritics))
    (should (equal (concat (string #x10EEEE (aref d 0) (aref d 0) #x10EEEE (aref d 0) (aref d 1) #x10EEEE (aref d 0) (aref d 2)) "\n"
                           (string #x10EEEE (aref d 1) (aref d 0) #x10EEEE (aref d 1) (aref d 1) #x10EEEE (aref d 1) (aref d 2)) "\n")
                   (substring-no-properties s)))
    (should (equal '(:foreground "#12ab34") (get-text-property 0 'face s)))
    ;; One cell wide, its marks composed onto it, not each on a space.
    (should (= 1 (char-width #x10EEEE)))
    (should (aref composition-function-table #x10EEEE))))

(ert-deftest bbh-image-ids-are-24-bit-and-stable ()
  (let ((id (eng/bbh-image--id bbh-image-test--png)))
    (should (< 0 id #x1000000))
    (should (= id (eng/bbh-image--id bbh-image-test--png)))))

(ert-deftest bbh-image-size-keeps-the-aspect-in-cells ()
  (let ((eng/bbh-image-cell-ratio 0.5))
    (should (equal '(30 . 10) (eng/bbh-image--size bbh-image-test--png 30)))))

(defmacro bbh-image-test--with (text &rest body)
  (declare (indent 1))
  `(with-temp-buffer
     (switch-to-buffer (current-buffer))
     (insert ,text)
     (setq bbh-image-test--sent nil)
     (setq-local eng/bbh-image-mode t)
     (eng/bbh-image--show (point-min) (point-max))
     ,@body))

(defun bbh-image-test--overlays ()
  (seq-filter (lambda (o) (overlay-get o 'eng/bbh-image)) (overlays-in (point-min) (point-max))))

(ert-deftest bbh-image-shows-under-the-line-that-names-it ()
  (bbh-image-test--with (format "Generated:\n%s\ndone\n" (abbreviate-file-name bbh-image-test--png))
    (let ((ov (car (bbh-image-test--overlays))))
      (should (= 1 (length (bbh-image-test--overlays))))
      (should (equal "\n" (buffer-substring (overlay-start ov) (overlay-end ov))))
      (should (string-prefix-p (concat "\n" (string #x10EEEE)) (overlay-get ov 'before-string)))
      ;; Showing the region again replaces it rather than adding one.
      (eng/bbh-image--show (point-min) (point-max))
      (should (= 1 (length (bbh-image-test--overlays)))))))

(ert-deftest bbh-image-on-the-last-line-hangs-off-the-path ()
  (bbh-image-test--with (concat "see " bbh-image-test--png)
    (let ((ov (car (bbh-image-test--overlays))))
      (should (equal bbh-image-test--png (buffer-substring (overlay-start ov) (overlay-end ov))))
      (should (overlay-get ov 'after-string)))))

(ert-deftest bbh-image-ignores-other-and-missing-files ()
  (let ((elsewhere (bbh-image-test--png (make-temp-file "elsewhere" nil ".png") 10 10)))
    (bbh-image-test--with (format "%s\n%smissing.png\n" elsewhere bbh-image-test--dir)
      (should-not (bbh-image-test--overlays)))))

(ert-deftest bbh-image-goes-to-each-terminal-once ()
  (bbh-image-test--with (format "%s\n" bbh-image-test--png)
    (setq bbh-image-test--sent nil)
    (let ((ov (car (bbh-image-test--overlays))) (term (frame-terminal)))
      (set-terminal-parameter term 'eng/bbh-image-sent nil)
      (eng/bbh-image--send ov term)
      (eng/bbh-image--send ov term)
      (should (equal (list (overlay-get ov 'eng/bbh-image-command)) bbh-image-test--sent))
      ;; A replaced terminal window gets it again.
      (eng/bbh-image-resend)
      (eng/bbh-image--send ov term)
      (should (= 2 (length bbh-image-test--sent))))))

(ert-deftest bbh-image-gallery-lists-batches-newest-first ()
  (bbh-image-test--png (concat bbh-image-test--dir "2026-11-26/120000-newer/01.png") 10 10)
  (with-temp-file (concat bbh-image-test--dir "2026-11-26/120000-newer/01.edn")
    (insert "{:prompt \"a \\\"quoted\\\" cat\" :quality \"low\"}"))
  (eng/bbh-images)
  (with-current-buffer "*bbh images*"
    (let ((text (buffer-string)))
      (should (string-prefix-p "120000-newer\na \"quoted\" cat\n" text))
      (should (< (string-search "120000-newer" text) (string-search "111308-robot" text)))
      (should (string-search (abbreviate-file-name bbh-image-test--png) text)))
    (should eng/bbh-image-mode)))

(ert-run-tests-batch-and-exit)
