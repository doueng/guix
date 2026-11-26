;;; bbh-image.el --- generated images inline in tty Emacs -*- lexical-binding: t; -*-

;; Emacs here is emacs-no-x: it has no image support, but it runs in a
;; terminal (Ghostty, through Rex and ghostty-rex) that speaks the Kitty
;; graphics protocol.  An image goes to the terminal as one command that
;; names its file and makes a *virtual* placement of COLS x ROWS cells; the
;; buffer then shows ROWS lines of Unicode placeholder cells (U+10EEEE, a
;; row and a column diacritic) whose 24-bit foreground colour is the image
;; id.  The terminal draws the picture's part in each such cell, so the
;; picture scrolls, splits and travels through a multiplexer as plain text.
;; https://sw.kovidgoyal.net/kitty/graphics-protocol/#unicode-placeholders

(require 'seq)

(defgroup eng/bbh-image nil "bbh's images inline in terminal Emacs." :group 'bbh)

(defcustom eng/bbh-image-dirs
  (list (file-name-as-directory (or (getenv "BBH_IMAGE_DIR") "~/Pictures/bbh-images")))
  "Directories whose PNG files `eng/bbh-image-mode' shows under their path."
  :type '(repeat directory))

(defcustom eng/bbh-image-columns 48
  "Widest an inline image gets, in columns; a narrower window narrows it."
  :type 'integer)

(defcustom eng/bbh-image-cell-ratio 0.45
  "A terminal cell's width over its height, to pick an image's rows."
  :type 'number)

(defconst eng/bbh-image--placeholder #x10EEEE)

(defconst eng/bbh-image--diacritics
  [#x0305 #x030D #x030E #x0310 #x0312 #x033D #x033E #x033F
    #x0346 #x034A #x034B #x034C #x0350 #x0351 #x0352 #x0357
    #x035B #x0363 #x0364 #x0365 #x0366 #x0367 #x0368 #x0369
    #x036A #x036B #x036C #x036D #x036E #x036F #x0483 #x0484
    #x0485 #x0486 #x0487 #x0592 #x0593 #x0594 #x0595 #x0597
    #x0598 #x0599 #x059C #x059D #x059E #x059F #x05A0 #x05A1
    #x05A8 #x05A9 #x05AB #x05AC #x05AF #x05C4 #x0610 #x0611
    #x0612 #x0613 #x0614 #x0615 #x0616 #x0617 #x0657 #x0658
    #x0659 #x065A #x065B #x065D #x065E #x06D6 #x06D7 #x06D8
    #x06D9 #x06DA #x06DB #x06DC #x06DF #x06E0 #x06E1 #x06E2
    #x06E4 #x06E7 #x06E8 #x06EB #x06EC #x0730 #x0732 #x0733
    #x0735 #x0736 #x073A #x073D #x073F #x0740 #x0741 #x0743
    #x0745 #x0747 #x0749 #x074A #x07EB #x07EC #x07ED #x07EE
    #x07EF #x07F0 #x07F1 #x07F3 #x0816 #x0817 #x0818 #x0819
    #x081B #x081C #x081D #x081E #x081F #x0820 #x0821 #x0822
    #x0823 #x0825 #x0826 #x0827 #x0829 #x082A #x082B #x082C
    #x082D #x0951 #x0953 #x0954 #x0F82 #x0F83 #x0F86 #x0F87
    #x135D #x135E #x135F #x17DD #x193A #x1A17 #x1A75 #x1A76
    #x1A77 #x1A78 #x1A79 #x1A7A #x1A7B #x1A7C #x1B6B #x1B6D
    #x1B6E #x1B6F #x1B70 #x1B71 #x1B72 #x1B73 #x1CD0 #x1CD1
    #x1CD2 #x1CDA #x1CDB #x1CE0 #x1DC0 #x1DC1 #x1DC3 #x1DC4
    #x1DC5 #x1DC6 #x1DC7 #x1DC8 #x1DC9 #x1DCB #x1DCC #x1DD1
    #x1DD2 #x1DD3 #x1DD4 #x1DD5 #x1DD6 #x1DD7 #x1DD8 #x1DD9
    #x1DDA #x1DDB #x1DDC #x1DDD #x1DDE #x1DDF #x1DE0 #x1DE1
    #x1DE2 #x1DE3 #x1DE4 #x1DE5 #x1DE6 #x1DFE #x20D0 #x20D1
    #x20D4 #x20D5 #x20D6 #x20D7 #x20DB #x20DC #x20E1 #x20E7
    #x20E9 #x20F0 #x2CEF #x2CF0 #x2CF1 #x2DE0 #x2DE1 #x2DE2
    #x2DE3 #x2DE4 #x2DE5 #x2DE6 #x2DE7 #x2DE8 #x2DE9 #x2DEA
    #x2DEB #x2DEC #x2DED #x2DEE #x2DEF #x2DF0 #x2DF1 #x2DF2
    #x2DF3 #x2DF4 #x2DF5 #x2DF6 #x2DF7 #x2DF8 #x2DF9 #x2DFA
    #x2DFB #x2DFC #x2DFD #x2DFE #x2DFF #xA66F #xA67C #xA67D
    #xA6F0 #xA6F1 #xA8E0 #xA8E1 #xA8E2 #xA8E3 #xA8E4 #xA8E5
    #xA8E6 #xA8E7 #xA8E8 #xA8E9 #xA8EA #xA8EB #xA8EC #xA8ED
    #xA8EE #xA8EF #xA8F0 #xA8F1 #xAAB0 #xAAB2 #xAAB3 #xAAB7
    #xAAB8 #xAABE #xAABF #xAAC1 #xFE20 #xFE21 #xFE22 #xFE23
    #xFE24 #xFE25 #xFE26 #x10A0F #x10A38 #x1D185 #x1D186 #x1D187
    #x1D188 #x1D189 #x1D1AA #x1D1AB #x1D1AC #x1D1AD #x1D242 #x1D243
    #x1D244]
  "The protocol's combining marks: the Nth names row or column N.")

;; Emacs counts this private-use character two wide, and composes a
;; combining mark only onto a base character it has a category for, so it
;; would print each mark on a space of its own.  One cell, marks attached:
(set-char-table-range char-width-table eng/bbh-image--placeholder 1)
(set-char-table-range
 composition-function-table eng/bbh-image--placeholder
 (list (vector (concat (string eng/bbh-image--placeholder) "["
                       (apply #'string (append eng/bbh-image--diacritics nil)) "]+")
               0 #'compose-gstring-for-terminal)))

(defun eng/bbh-image--png-size (file)
  "FILE's (WIDTH . HEIGHT) from its PNG header, or nil when it is no PNG."
  (with-temp-buffer
    (set-buffer-multibyte nil)
    (insert-file-contents-literally file nil 0 24)
    (when (and (= (buffer-size) 24)
               (string= (buffer-substring 1 9) "\x89PNG\r\n\x1a\n"))
      (let ((u32 (lambda (at) (seq-reduce (lambda (n b) (+ (* n 256) b))
                                          (buffer-substring at (+ at 4)) 0))))
        (cons (funcall u32 17) (funcall u32 21))))))

(defun eng/bbh-image--id (file)
  "A 24-bit image id for FILE, never 0.
Ids are global in the terminal, shared by every pane, so they come from a
hash of the file's name and modification time rather than a counter."
  (let* ((attrs (file-attributes file))
         (key (format "%s %s" (expand-file-name file)
                      (and attrs (float-time (file-attribute-modification-time attrs))))))
    (1+ (mod (string-to-number (substring (md5 key) 0 8) 16) #xfffffe))))

(defun eng/bbh-image--size (file width)
  "FILE's (COLS . ROWS) at most WIDTH columns wide."
  (let* ((px (or (eng/bbh-image--png-size file) '(1 . 1)))
         (cols (max 1 (min width (length eng/bbh-image--diacritics))))
         (rows (round (* cols (/ (float (cdr px)) (car px)) eng/bbh-image-cell-ratio))))
    (cons cols (max 1 (min rows (length eng/bbh-image--diacritics))))))

(defun eng/bbh-image--command (file id cols rows)
  "The Kitty graphics command that loads FILE as image ID with a virtual
placement of COLS x ROWS cells.  q=2: no reply comes back as input."
  (format "\e_Ga=T,U=1,q=2,f=100,t=f,i=%d,c=%d,r=%d;%s\e\\"
          id cols rows (base64-encode-string (encode-coding-string (expand-file-name file) 'utf-8) t)))

(defun eng/bbh-image--cells (id cols rows)
  "ROWS lines of COLS placeholder cells for image ID, each line ending in a newline."
  (let ((face `(:foreground ,(format "#%06x" id)))
        (d eng/bbh-image--diacritics))
    (mapconcat
     (lambda (r)
       (concat (propertize
                (apply #'concat
                       (mapcar (lambda (c) (string eng/bbh-image--placeholder (aref d r) (aref d c)))
                               (number-sequence 0 (1- cols))))
                'face face)
               "\n"))
     (number-sequence 0 (1- rows)) "")))

;;; Sending, once per terminal

(defun eng/bbh-image--send (ov terminal)
  "Send overlay OV's image to TERMINAL unless it has it."
  (let ((sent (terminal-parameter terminal 'eng/bbh-image-sent))
        (id (overlay-get ov 'eng/bbh-image-id)))
    (unless sent
      (setq sent (make-hash-table))
      (set-terminal-parameter terminal 'eng/bbh-image-sent sent))
    (unless (gethash id sent)
      (puthash id t sent)
      (send-string-to-terminal (overlay-get ov 'eng/bbh-image-command) terminal))))

(defun eng/bbh-image--send-visible (&optional frame)
  "Send the images in FRAME's windows (every frame's when nil) to its terminal."
  (dolist (f (if frame (list frame) (frame-list)))
    (when (and (frame-live-p f) (eq (framep f) t) (frame-visible-p f))
      (dolist (w (window-list f 'nomini))
        (with-current-buffer (window-buffer w)
          (when eng/bbh-image-mode
            (dolist (ov (overlays-in (max (point-min) (1- (window-start w)))
                                     (min (point-max) (1+ (or (window-end w) (point-max))))))
              (when (overlay-get ov 'eng/bbh-image-id)
                (eng/bbh-image--send ov (frame-terminal f))))))))))

(defun eng/bbh-image-resend ()
  "Send every visible image again, as after the terminal window was replaced."
  (interactive)
  (dolist (term (terminal-list)) (set-terminal-parameter term 'eng/bbh-image-sent nil))
  (eng/bbh-image--send-visible))

(defun eng/bbh-image--focus-changed ()
  "A focused terminal may be a new window that has none of the images yet."
  (dolist (f (frame-list))
    (when (and (eq (framep f) t) (frame-focus-state f))
      (set-terminal-parameter (frame-terminal f) 'eng/bbh-image-sent nil)
      (eng/bbh-image--send-visible f))))

;;; Finding image paths

(defun eng/bbh-image--path-re ()
  (concat "\\(?:" (mapconcat (lambda (d) (regexp-quote (abbreviate-file-name (expand-file-name d))))
                             eng/bbh-image-dirs "\\|")
          "\\|" (mapconcat (lambda (d) (regexp-quote (expand-file-name d))) eng/bbh-image-dirs "\\|")
          "\\)[^] \t\n\"'<>()[]*\\.png\\b"))

(defun eng/bbh-image--window-width ()
  (let ((w (get-buffer-window nil t)))
    (max 4 (min eng/bbh-image-columns (- (if w (window-body-width w) 80) 2)))))

(defun eng/bbh-image--show (beg end)
  "Put an image under each line between BEG and END that names one."
  (save-excursion
    (save-match-data
      (goto-char beg)
      (forward-line 0)
      (remove-overlays (point) (min (point-max) (1+ (save-excursion (goto-char end) (line-end-position))))
                       'eng/bbh-image t)
      (let ((re (eng/bbh-image--path-re)) (width (eng/bbh-image--window-width)))
        (while (re-search-forward re end t)
          (let ((file (expand-file-name (match-string-no-properties 0)))
                (eol (line-end-position)))
            (when (and (file-regular-p file) (eng/bbh-image--png-size file))
              (let* ((id (eng/bbh-image--id file))
                     (size (eng/bbh-image--size file width))
                     ;; On the line's newline, so the image sits under the line; the
                     ;; last line has none, so there it hangs off the path itself.
                     (last (= eol (point-max)))
                     (ov (if last
                             (make-overlay (match-beginning 0) (match-end 0))
                           (make-overlay eol (1+ eol) nil t nil))))
                (overlay-put ov 'eng/bbh-image t)
                (overlay-put ov 'evaporate t)
                (overlay-put ov 'eng/bbh-image-id id)
                (overlay-put ov 'eng/bbh-image-file file)
                (overlay-put ov 'eng/bbh-image-command
                             (eng/bbh-image--command file id (car size) (cdr size)))
                (overlay-put ov (if last 'after-string 'before-string)
                             (concat "\n" (substring (eng/bbh-image--cells id (car size) (cdr size)) 0 -1)))
                (dolist (w (get-buffer-window-list nil nil t))
                  (when (eq (framep (window-frame w)) t)
                    (eng/bbh-image--send ov (frame-terminal (window-frame w))))))
              (goto-char (min (point-max) (1+ eol))))))))))

(defun eng/bbh-image--pre-redisplay (window)
  "Show the images in what WINDOW is about to show, unless that is unchanged.
Not a jit-lock function: jit-lock marks fontified only the region every
function covered, so one that covers just what it was asked for makes
font-lock redo the code blocks it had extended over, in every pass."
  (let* ((start (window-start window))
         (key (list start (buffer-chars-modified-tick) (window-body-width window) (window-body-height window))))
    (unless (equal key (window-parameter window 'eng/bbh-image-key))
      (set-window-parameter window 'eng/bbh-image-key key)
      (eng/bbh-image--show (save-excursion (goto-char start) (forward-line -1) (point))
                           (min (point-max) (+ start (* (window-body-height window)
                                                        (max 80 (window-body-width window)))))))))

(define-minor-mode eng/bbh-image-mode
  "Show the bbh images a line names below it, in a terminal frame."
  :lighter nil
  (if eng/bbh-image-mode
      (add-hook 'pre-redisplay-functions #'eng/bbh-image--pre-redisplay nil t)
    (remove-hook 'pre-redisplay-functions #'eng/bbh-image--pre-redisplay t)
    (remove-overlays nil nil 'eng/bbh-image t)))

(add-hook 'window-state-change-hook #'eng/bbh-image--send-visible)
(remove-function after-focus-change-function #'eng/bbh-image--focus-changed)
(add-function :after after-focus-change-function #'eng/bbh-image--focus-changed)

;;; Gallery

(defun eng/bbh-image--batches ()
  "Every batch directory under `eng/bbh-image-dirs', newest first."
  (sort (seq-filter #'file-directory-p
                    (mapcan (lambda (d)
                              (and (file-directory-p d)
                                   (file-expand-wildcards (concat (file-name-as-directory (expand-file-name d)) "*/*"))))
                            eng/bbh-image-dirs))
        ;; DATE/TIME-slug: the names sort by when.
        (lambda (a b) (string> (file-relative-name a (file-name-directory (directory-file-name (file-name-directory a))))
                               (file-relative-name b (file-name-directory (directory-file-name (file-name-directory b))))))))

(defun eng/bbh-image--prompt (png)
  "The prompt saved beside PNG, or nil."
  (let ((edn (concat (file-name-sans-extension png) ".edn")))
    (when (file-readable-p edn)
      (with-temp-buffer
        (insert-file-contents edn)
        (when (re-search-forward ":prompt +\"\\(\\(?:[^\"\\\\]\\|\\\\.\\)*\\)\"" nil t)
          ;; EDN's string escapes are Emacs Lisp's.
          (read (concat "\"" (match-string 1) "\"")))))))

(define-derived-mode eng/bbh-images-mode special-mode "bbh images"
  "The generated images, newest batch first."
  (setq-local revert-buffer-function (lambda (&rest _) (eng/bbh-images--fill)))
  (eng/bbh-image-mode 1))

(defun eng/bbh-images--fill ()
  (let ((inhibit-read-only t))
    (erase-buffer)
    (dolist (batch (eng/bbh-image--batches))
      (let ((pngs (directory-files batch t "\\.png\\'")))
        (insert (propertize (file-name-nondirectory batch) 'face 'bold) "\n")
        (when-let* ((p (and pngs (eng/bbh-image--prompt (car pngs)))))
          (insert (propertize p 'face 'italic) "\n"))
        (dolist (png pngs) (insert (abbreviate-file-name png) "\n"))
        (insert "\n")))
    (goto-char (point-min))))

(defun eng/bbh-images ()
  "Show bbh's generated images, newest first, inline."
  (interactive)
  (with-current-buffer (get-buffer-create "*bbh images*")
    (unless (derived-mode-p 'eng/bbh-images-mode) (eng/bbh-images-mode))
    (eng/bbh-images--fill)
    (pop-to-buffer (current-buffer))))

(provide 'bbh-image)
;;; bbh-image.el ends here
