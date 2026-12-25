#!/usr/bin/env snabb
;; Generate 64x64 frameless flat PNG icons for top visited sites via rsvg-convert.
(require '[babashka.fs :as fs]
         '[babashka.process :as p])

(def dir (str (fs/parent (fs/real-path *file*))))
(def png-dir (str dir "/png"))
(fs/create-dirs png-dir)

(defn svg [inner]
  (str "<svg xmlns='http://www.w3.org/2000/svg' width='64' height='64' viewBox='0 0 64 64'>"
       inner
       "</svg>"))

(def icons
  {"youtube"
   (svg "<rect x='4' y='13' width='56' height='38' rx='11' fill='#ef4444'/>
         <polygon points='26,23 26,41 42,32' fill='#ffffff'/>")

   "gmail"
   (svg "<rect x='6' y='13' width='52' height='38' rx='7' fill='#f8fafc'/>
         <path d='M8.5,16 L32,34.5 L55.5,16' fill='none' stroke='#f43f5e' stroke-width='6' stroke-linecap='round' stroke-linejoin='round'/>
         <path d='M9.5,48 V18 M54.5,48 V18' stroke='#f43f5e' stroke-width='5.5' stroke-linecap='round'/>")

   "gdocs"
   (svg "<path d='M13,5 H39 L51,17 V59 H13 Z' fill='#3b82f6' fill-opacity='0.24' stroke='#60a5fa' stroke-width='4' stroke-linejoin='round'/>
         <path d='M39,5 V17 H51' fill='none' stroke='#60a5fa' stroke-width='3.6' stroke-linejoin='round'/>
         <line x1='21' y1='28' x2='43' y2='28' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>
         <line x1='21' y1='38' x2='43' y2='38' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>
         <line x1='21' y1='48' x2='35' y2='48' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>")

   "gcal"
   (svg "<rect x='8' y='12' width='48' height='44' rx='8' fill='#3b82f6' fill-opacity='0.22' stroke='#60a5fa' stroke-width='4'/>
         <path d='M8,24 H56' stroke='#60a5fa' stroke-width='4'/>
         <line x1='20' y1='6' x2='20' y2='16' stroke='#f8fafc' stroke-width='4.5' stroke-linecap='round'/>
         <line x1='44' y1='6' x2='44' y2='16' stroke='#f8fafc' stroke-width='4.5' stroke-linecap='round'/>
         <text x='32' y='46' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='21' fill='#34d399'>31</text>")

   "gemini"
   (svg "<path d='M32,4 C33.5,20 44,30.5 60,32 C44,33.5 33.5,44 32,60 C30.5,44 20,33.5 4,32 C20,30.5 30.5,20 32,4 Z' fill='#a78bfa'/>
         <path d='M32,12 C33,23 41,31 52,32 C41,33 33,41 32,52 C31,41 23,33 12,32 C23,31 31,23 32,12 Z' fill='#60a5fa' fill-opacity='0.65'/>")

   "google"
   (svg "<path d='M54,32 C54,44.2 44.2,54 32,54 C19.8,54 10,44.2 10,32 C10,19.8 19.8,10 32,10 C38,10 43.4,12.4 47.4,16.3' fill='none' stroke='#60a5fa' stroke-width='8.5' stroke-linecap='round'/>
         <path d='M10,32 C10,19.8 19.8,10 32,10 C38,10 43.4,12.4 47.4,16.3' fill='none' stroke='#f87171' stroke-width='8.5' stroke-linecap='round'/>
         <path d='M10,32 C10,39.5 13.8,46.2 19.6,50.1' fill='none' stroke='#fbbf24' stroke-width='8.5' stroke-linecap='round'/>
         <path d='M19.6,50.1 C23.2,52.6 27.4,54 32,54 C39.1,54 45.4,50.6 49.4,45.4' fill='none' stroke='#34d399' stroke-width='8.5' stroke-linecap='round'/>
         <line x1='32' y1='32' x2='54' y2='32' stroke='#60a5fa' stroke-width='8.5' stroke-linecap='round'/>")

   "reddit"
   (svg "<circle cx='32' cy='38' r='19' fill='#fb923c' fill-opacity='0.24' stroke='#fb923c' stroke-width='4.2'/>
         <circle cx='14' cy='32' r='4.8' fill='#fb923c'/>
         <circle cx='50' cy='32' r='4.8' fill='#fb923c'/>
         <path d='M32,19 L36.5,7 L47,10' fill='none' stroke='#fb923c' stroke-width='4' stroke-linecap='round' stroke-linejoin='round'/>
         <circle cx='49' cy='10.5' r='4.2' fill='#fb923c'/>
         <circle cx='24.5' cy='36.5' r='3.6' fill='#ffffff'/>
         <circle cx='39.5' cy='36.5' r='3.6' fill='#ffffff'/>
         <path d='M23.5,46 Q32,52 40.5,46' fill='none' stroke='#ffffff' stroke-width='3.4' stroke-linecap='round'/>")

   "chatgpt"
   (svg "<g fill='none' stroke='#10b981' stroke-width='4.2' stroke-linecap='round'>
           <circle cx='32' cy='19' r='10.5'/>
           <circle cx='43.2' cy='25.5' r='10.5'/>
           <circle cx='43.2' cy='38.5' r='10.5'/>
           <circle cx='32' cy='45' r='10.5'/>
           <circle cx='20.8' cy='38.5' r='10.5'/>
           <circle cx='20.8' cy='25.5' r='10.5'/>
         </g>")

   "claude"
   (svg "<g stroke='#f97316' stroke-width='5' stroke-linecap='round'>
           <line x1='32' y1='6' x2='32' y2='58'/>
           <line x1='6' y1='32' x2='58' y2='32'/>
           <line x1='13.6' y1='13.6' x2='50.4' y2='50.4'/>
           <line x1='50.4' y1='13.6' x2='13.6' y2='50.4'/>
         </g>
         <g stroke='#fb923c' stroke-width='3.4' stroke-linecap='round'>
           <line x1='22' y1='8' x2='42' y2='56'/>
           <line x1='42' y1='8' x2='22' y2='56'/>
           <line x1='8' y1='22' x2='56' y2='42'/>
           <line x1='8' y1='42' x2='56' y2='22'/>
         </g>")

   "github"
   (svg "<path d='M32,6 C17.6,6 6,17.6 6,32 C6,43.5 13.5,53.2 23.8,56.6 C25.1,56.9 25.5,56 25.5,55.3 V50.6 C18.3,52.2 16.8,47.5 16.8,47.5 C15.6,44.5 13.9,43.7 13.9,43.7 C11.6,42.1 14.1,42.1 14.1,42.1 C16.7,42.3 18.1,44.9 18.1,44.9 C20.4,48.8 24.2,47.7 25.6,47 C25.9,45.3 26.5,44.1 27.2,43.5 C21.4,42.8 15.4,40.6 15.4,30.7 C15.4,27.8 16.4,25.5 18.1,23.7 C17.8,23 16.9,20.3 18.4,16.7 C18.4,16.7 20.6,16 25.5,19.3 C27.6,18.7 29.8,18.4 32,18.4 C34.2,18.4 36.4,18.7 38.5,19.3 C43.4,16 45.6,16.7 45.6,16.7 C47.1,20.3 46.2,23 45.9,23.7 C47.6,25.5 48.6,27.8 48.6,30.7 C48.6,40.6 42.6,42.8 36.8,43.5 C37.7,44.2 38.5,45.8 38.5,48.2 V55.3 C38.5,56 38.9,56.9 40.2,56.6 C50.5,53.2 58,43.5 58,32 C58,17.6 46.4,6 32,6 Z' fill='#c084fc'/>")

   "svd"
   (svg "<text x='32' y='44' text-anchor='middle' font-family='serif' font-weight='800' font-size='31' fill='#fbbf24' letter-spacing='-1'>SvD</text>")

   "dn"
   (svg "<text x='32' y='46' text-anchor='middle' font-family='serif' font-weight='800' font-size='39' fill='#fb7185' letter-spacing='-1.5'>DN</text>")

   "svtplay"
   (svg "<circle cx='32' cy='32' r='24' fill='#22c55e' fill-opacity='0.22' stroke='#4ade80' stroke-width='4.5'/>
         <polygon points='26,20 26,44 45,32' fill='#4ade80'/>")

   "vinted"
   (svg "<path d='M13,11 L29,53 L35,53 L51,11' fill='none' stroke='#2dd4bf' stroke-width='8.5' stroke-linecap='round' stroke-linejoin='round'/>")

   "linkedin"
   (svg "<rect x='8' y='8' width='48' height='48' rx='10' fill='#38bdf8' fill-opacity='0.22' stroke='#38bdf8' stroke-width='4'/>
         <text x='32' y='45' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='33' fill='#38bdf8'>in</text>")

   "wikipedia"
   (svg "<text x='32' y='48' text-anchor='middle' font-family='serif' font-weight='700' font-size='44' fill='#f8fafc'>W</text>")

   "x"
   (svg "<path d='M12,10 L52,54 M52,10 L12,54' stroke='#f8fafc' stroke-width='7.5' stroke-linecap='round'/>")

   "bbc"
   (svg "<rect x='3' y='18' width='17' height='28' rx='3.5' fill='#f8fafc'/>
         <rect x='23.5' y='18' width='17' height='28' rx='3.5' fill='#f8fafc'/>
         <rect x='44' y='18' width='17' height='28' rx='3.5' fill='#f8fafc'/>
         <text x='11.5' y='38.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='18' fill='#181825'>B</text>
         <text x='32' y='38.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='18' fill='#181825'>B</text>
         <text x='52.5' y='38.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='18' fill='#181825'>C</text>")

   "notion"
   (svg "<rect x='9' y='8' width='46' height='48' rx='8' fill='none' stroke='#f8fafc' stroke-width='4.2'/>
         <path d='M22,45 V19 L42,45 V19' fill='none' stroke='#f8fafc' stroke-width='5' stroke-linecap='round' stroke-linejoin='round'/>")

   "booking"
   (svg "<text x='27' y='47' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='43' fill='#f8fafc'>B</text>
         <circle cx='50' cy='43' r='5.5' fill='#38bdf8'/>")

   "rightmove"
   (svg "<path d='M8,32 L32,10 L56,32' fill='none' stroke='#4ade80' stroke-width='6' stroke-linecap='round' stroke-linejoin='round'/>
         <path d='M16,29 V53 H48 V29' fill='none' stroke='#f8fafc' stroke-width='4.5' stroke-linecap='round' stroke-linejoin='round'/>")

   "midjourney"
   (svg "<path d='M14,47 C21,31 26,18 33,9 C38,21 39,34 38,47 Z' fill='#818cf8'/>
         <path d='M41,47 C45,35 47,26 50,19 C53,29 54,37 53,47 Z' fill='#38bdf8'/>
         <path d='M8,52 Q32,58 56,52' fill='none' stroke='#f8fafc' stroke-width='4.2' stroke-linecap='round'/>")

   "hellointerview"
   (svg "<text x='32' y='45' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='34' fill='#2dd4bf'>HI</text>")

   "local"
   (svg "<path d='M11,18 L27,32 L11,46' fill='none' stroke='#c084fc' stroke-width='6' stroke-linecap='round' stroke-linejoin='round'/>
         <line x1='32' y1='46' x2='53' y2='46' stroke='#f8fafc' stroke-width='5.5' stroke-linecap='round'/>")

   "file"
   (svg "<path d='M13,5 H38 L51,18 V59 H13 Z' fill='#f59e0b' fill-opacity='0.24' stroke='#fbbf24' stroke-width='4.2' stroke-linejoin='round'/>
         <path d='M38,5 V18 H51' fill='none' stroke='#fbbf24' stroke-width='3.8' stroke-linejoin='round'/>
         <line x1='21' y1='30' x2='43' y2='30' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>
         <line x1='21' y1='39' x2='43' y2='39' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>
         <line x1='21' y1='48' x2='34' y2='48' stroke='#f8fafc' stroke-width='3.8' stroke-linecap='round'/>")})

(doseq [[id markup] (sort icons)]
  (let [out (str png-dir "/" id ".png")]
    (p/check (p/process {:in markup} "rsvg-convert" "-w" "64" "-h" "64" "-o" out))))

(println "Generated" (count icons) "frameless flat icons in" png-dir)
