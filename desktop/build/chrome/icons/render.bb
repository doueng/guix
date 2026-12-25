#!/usr/bin/env snabb
;; Generate 64x64 Liquid-Glass-harmonized PNG icons for top visited sites via rsvg-convert.
(require '[babashka.fs :as fs]
         '[babashka.process :as p])

(def dir (str (fs/parent (fs/real-path *file*))))
(def png-dir (str dir "/png"))
(fs/create-dirs png-dir)

(defn badge [glow-color inner]
  (str "<svg xmlns='http://www.w3.org/2000/svg' width='64' height='64' viewBox='0 0 64 64'>"
       "<defs>"
       "<radialGradient id='g' cx='32%' cy='24%' r='75%'>"
       "<stop offset='0%' stop-color='" glow-color "' stop-opacity='0.30'/>"
       "<stop offset='100%' stop-color='#181825' stop-opacity='0.88'/>"
       "</radialGradient>"
       "<linearGradient id='rim' x1='0%' y1='0%' x2='100%' y2='100%'>"
       "<stop offset='0%' stop-color='#ffffff' stop-opacity='0.26'/>"
       "<stop offset='50%' stop-color='#ffffff' stop-opacity='0.06'/>"
       "<stop offset='100%' stop-color='" glow-color "' stop-opacity='0.20'/>"
       "</linearGradient>"
       "</defs>"
       "<rect x='2' y='2' width='60' height='60' rx='15' fill='url(#g)' stroke='url(#rim)' stroke-width='1.5'/>"
       inner
       "</svg>"))

(def icons
  {"youtube"
   (badge "#f38ba8"
          "<rect x='13' y='20' width='38' height='24' rx='7' fill='#e64553'/>
           <polygon points='28,26.5 28,37.5 38.5,32' fill='#ffffff'/>")

   "gmail"
   (badge "#f38ba8"
          "<rect x='13' y='19' width='38' height='26' rx='5' fill='none' stroke='#cdd6f4' stroke-width='2.6' stroke-opacity='0.9'/>
           <path d='M14.5,21.5 L32,34.5 L49.5,21.5' fill='none' stroke='#f38ba8' stroke-width='3.6' stroke-linecap='round' stroke-linejoin='round'/>")

   "gdocs"
   (badge "#89b4fa"
          "<path d='M20,14 H37 L45,22 V50 H20 Z' rx='3' fill='#89b4fa' fill-opacity='0.22' stroke='#89b4fa' stroke-width='2.5' stroke-linejoin='round'/>
           <path d='M37,14 V22 H45' fill='none' stroke='#89b4fa' stroke-width='2.2' stroke-linejoin='round'/>
           <line x1='25' y1='29' x2='39' y2='29' stroke='#cdd6f4' stroke-width='2.4' stroke-linecap='round'/>
           <line x1='25' y1='36' x2='39' y2='36' stroke='#cdd6f4' stroke-width='2.4' stroke-linecap='round'/>
           <line x1='25' y1='43' x2='34' y2='43' stroke='#cdd6f4' stroke-width='2.4' stroke-linecap='round'/>")

   "gcal"
   (badge "#89b4fa"
          "<rect x='15' y='17' width='34' height='32' rx='6' fill='none' stroke='#89b4fa' stroke-width='2.5'/>
           <path d='M15,25 H49' stroke='#89b4fa' stroke-width='2.4'/>
           <line x1='24' y1='13' x2='24' y2='20' stroke='#cdd6f4' stroke-width='2.6' stroke-linecap='round'/>
           <line x1='40' y1='13' x2='40' y2='20' stroke='#cdd6f4' stroke-width='2.6' stroke-linecap='round'/>
           <text x='32' y='42' text-anchor='middle' font-family='sans-serif' font-weight='700' font-size='15' fill='#a6e3a1'>31</text>")

   "gemini"
   (badge "#cba6f7"
          "<defs><linearGradient id='gem' x1='0%' y1='0%' x2='100%' y2='100%'>
             <stop offset='0%' stop-color='#cba6f7'/><stop offset='100%' stop-color='#89b4fa'/>
           </linearGradient></defs>
           <path d='M32,12 C33,24 40,31 52,32 C40,33 33,40 32,52 C31,40 24,33 12,32 C24,31 31,24 32,12 Z' fill='url(#gem)'/>")

   "google"
   (badge "#89b4fa"
          "<path d='M46,32 C46,39.7 39.7,46 32,46 C24.3,46 18,39.7 18,32 C18,24.3 24.3,18 32,18 C35.8,18 39.2,19.5 41.7,22' fill='none' stroke='#89b4fa' stroke-width='5' stroke-linecap='round'/>
           <path d='M18,32 C18,24.3 24.3,18 32,18 C35.8,18 39.2,19.5 41.7,22' fill='none' stroke='#f38ba8' stroke-width='5' stroke-linecap='round'/>
           <path d='M18,32 C18,36.8 20.4,41 24.1,43.5' fill='none' stroke='#f9e2af' stroke-width='5' stroke-linecap='round'/>
           <path d='M24.1,43.5 C26.4,45.1 29.1,46 32,46 C36.5,46 40.5,43.8 43,40.5' fill='none' stroke='#a6e3a1' stroke-width='5' stroke-linecap='round'/>
           <line x1='32' y1='32' x2='46' y2='32' stroke='#89b4fa' stroke-width='5' stroke-linecap='round'/>")

   "reddit"
   (badge "#fab387"
          "<circle cx='32' cy='35' r='13' fill='#fe640b' fill-opacity='0.24' stroke='#fab387' stroke-width='2.6'/>
           <circle cx='20' cy='31' r='3.2' fill='#fab387'/>
           <circle cx='44' cy='31' r='3.2' fill='#fab387'/>
           <path d='M32,22 L35,14 L42,16' fill='none' stroke='#fab387' stroke-width='2.4' stroke-linecap='round' stroke-linejoin='round'/>
           <circle cx='43.5' cy='16.5' r='2.6' fill='#fab387'/>
           <circle cx='27' cy='34' r='2.4' fill='#cdd6f4'/>
           <circle cx='37' cy='34' r='2.4' fill='#cdd6f4'/>
           <path d='M26.5,40.5 Q32,44.5 37.5,40.5' fill='none' stroke='#cdd6f4' stroke-width='2.2' stroke-linecap='round'/>")

   "chatgpt"
   (badge "#94e2d5"
          "<g fill='none' stroke='#94e2d5' stroke-width='2.6' stroke-linecap='round'>
             <circle cx='32' cy='23' r='7.5'/>
             <circle cx='39.8' cy='27.5' r='7.5'/>
             <circle cx='39.8' cy='36.5' r='7.5'/>
             <circle cx='32' cy='41' r='7.5'/>
             <circle cx='24.2' cy='36.5' r='7.5'/>
             <circle cx='24.2' cy='27.5' r='7.5'/>
           </g>
           <circle cx='32' cy='32' r='4.2' fill='#181825'/>")

   "claude"
   (badge "#fab387"
          "<g stroke='#fab387' stroke-width='3.4' stroke-linecap='round'>
             <line x1='32' y1='13' x2='32' y2='51'/>
             <line x1='13' y1='32' x2='51' y2='32'/>
             <line x1='18.5' y1='18.5' x2='45.5' y2='45.5'/>
             <line x1='45.5' y1='18.5' x2='18.5' y2='45.5'/>
           </g>
           <g stroke='#f9e2af' stroke-width='2.2' stroke-linecap='round' opacity='0.85'>
             <line x1='24.7' y1='14.5' x2='39.3' y2='49.5'/>
             <line x1='39.3' y1='14.5' x2='24.7' y2='49.5'/>
             <line x1='14.5' y1='24.7' x2='49.5' y2='39.3'/>
             <line x1='14.5' y1='39.3' x2='49.5' y2='24.7'/>
           </g>
           <circle cx='32' cy='32' r='4' fill='#fab387'/>")

   "github"
   (badge "#cba6f7"
          "<path d='M32,14 C22,14 14,22 14,32 C14,40 19.2,46.7 26.3,49.1 C27.2,49.3 27.5,48.7 27.5,48.2 V44.9 C22.5,46 21.5,42.8 21.5,42.8 C20.7,40.7 19.5,40.2 19.5,40.2 C17.9,39.1 19.6,39.1 19.6,39.1 C21.4,39.2 22.4,41 22.4,41 C24,43.7 26.6,42.9 27.6,42.5 C27.8,41.3 28.2,40.5 28.7,40.1 C24.7,39.6 20.5,38.1 20.5,31.2 C20.5,29.2 21.2,27.6 22.4,26.4 C22.2,25.9 21.6,24.1 22.6,21.6 C22.6,21.6 24.1,21.1 27.5,23.4 C28.9,23 30.5,22.8 32,22.8 C33.5,22.8 35.1,23 36.5,23.4 C39.9,21.1 41.4,21.6 41.4,21.6 C42.4,24.1 41.8,25.9 41.6,26.4 C42.8,27.6 43.5,29.2 43.5,31.2 C43.5,38.1 39.3,39.6 35.3,40.1 C35.9,40.6 36.5,41.7 36.5,43.4 V48.2 C36.5,48.7 36.8,49.3 37.7,49.1 C44.8,46.7 50,40 50,32 C50,22 42,14 32,14 Z' fill='#cdd6f4'/>")

   "svd"
   (badge "#f9e2af"
          "<text x='32' y='40' text-anchor='middle' font-family='serif' font-weight='700' font-size='21' fill='#f9e2af' letter-spacing='-0.5'>SvD</text>")

   "dn"
   (badge "#eba0ac"
          "<text x='32' y='41' text-anchor='middle' font-family='serif' font-weight='800' font-size='26' fill='#eba0ac' letter-spacing='-1'>DN</text>")

   "svtplay"
   (badge "#a6e3a1"
          "<circle cx='32' cy='32' r='16' fill='#a6e3a1' fill-opacity='0.22' stroke='#a6e3a1' stroke-width='2.6'/>
           <polygon points='28,24 28,40 41,32' fill='#a6e3a1'/>")

   "vinted"
   (badge "#89dceb"
          "<path d='M20,18 L30.5,46 L34,46 L44.5,18' fill='none' stroke='#89dceb' stroke-width='5' stroke-linecap='round' stroke-linejoin='round'/>")

   "linkedin"
   (badge "#89b4fa"
          "<rect x='15' y='15' width='34' height='34' rx='7' fill='#89b4fa' fill-opacity='0.22' stroke='#89b4fa' stroke-width='2.4'/>
           <text x='32' y='41' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='23' fill='#89b4fa'>in</text>")

   "wikipedia"
   (badge "#cdd6f4"
          "<text x='32' y='42' text-anchor='middle' font-family='serif' font-weight='700' font-size='29' fill='#cdd6f4'>W</text>")

   "x"
   (badge "#cdd6f4"
          "<path d='M19,17 L45,47 M45,17 L19,47' stroke='#cdd6f4' stroke-width='4.8' stroke-linecap='round'/>")

   "bbc"
   (badge "#f38ba8"
          "<rect x='11' y='23' width='12' height='18' rx='2.5' fill='#cdd6f4'/>
           <rect x='26' y='23' width='12' height='18' rx='2.5' fill='#cdd6f4'/>
           <rect x='41' y='23' width='12' height='18' rx='2.5' fill='#cdd6f4'/>
           <text x='17' y='36.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='13' fill='#181825'>B</text>
           <text x='32' y='36.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='13' fill='#181825'>B</text>
           <text x='47' y='36.5' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='13' fill='#181825'>C</text>")

   "notion"
   (badge "#cdd6f4"
          "<rect x='16' y='15' width='32' height='34' rx='5' fill='none' stroke='#cdd6f4' stroke-width='2.6'/>
           <path d='M25,41 V23 L39,41 V23' fill='none' stroke='#cdd6f4' stroke-width='3.2' stroke-linecap='round' stroke-linejoin='round'/>")

   "booking"
   (badge "#74c7ec"
          "<text x='29' y='42' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='28' fill='#cdd6f4'>B</text>
           <circle cx='44' cy='39' r='3.5' fill='#74c7ec'/>")

   "rightmove"
   (badge "#a6e3a1"
          "<path d='M16,32 L32,17 L48,32' fill='none' stroke='#a6e3a1' stroke-width='3.8' stroke-linecap='round' stroke-linejoin='round'/>
           <path d='M21,30 V46 H43 V30' fill='none' stroke='#cdd6f4' stroke-width='2.8' stroke-linecap='round' stroke-linejoin='round'/>")

   "midjourney"
   (badge "#b4befe"
          "<path d='M20,42 C25,31 28,22 33,16 C36,24 37,33 36,42 Z' fill='#b4befe' fill-opacity='0.85'/>
           <path d='M38,42 C41,34 42,27 44,22 C46,29 47,35 46,42 Z' fill='#89b4fa' fill-opacity='0.75'/>
           <path d='M15,45 Q32,49 49,45' fill='none' stroke='#cdd6f4' stroke-width='2.6' stroke-linecap='round'/>")

   "hellointerview"
   (badge "#94e2d5"
          "<text x='32' y='41' text-anchor='middle' font-family='sans-serif' font-weight='800' font-size='23' fill='#94e2d5'>HI</text>")

   "local"
   (badge "#cba6f7"
          "<path d='M19,24 L29,32 L19,40' fill='none' stroke='#cba6f7' stroke-width='3.8' stroke-linecap='round' stroke-linejoin='round'/>
           <line x1='32' y1='40' x2='45' y2='40' stroke='#cdd6f4' stroke-width='3.6' stroke-linecap='round'/>")

   "file"
   (badge "#f9e2af"
          "<path d='M20,14 H36 L45,23 V50 H20 Z' fill='#f9e2af' fill-opacity='0.18' stroke='#f9e2af' stroke-width='2.5' stroke-linejoin='round'/>
           <path d='M36,14 V23 H45' fill='none' stroke='#f9e2af' stroke-width='2.3' stroke-linejoin='round'/>
           <line x1='25' y1='31' x2='39' y2='31' stroke='#cdd6f4' stroke-width='2.3' stroke-linecap='round'/>
           <line x1='25' y1='38' x2='39' y2='38' stroke='#cdd6f4' stroke-width='2.3' stroke-linecap='round'/>
           <line x1='25' y1='44' x2='34' y2='44' stroke='#cdd6f4' stroke-width='2.3' stroke-linecap='round'/>")})

(doseq [[id svg] (sort icons)]
  (let [out (str png-dir "/" id ".png")]
    (p/check (p/process {:in svg} "rsvg-convert" "-w" "64" "-h" "64" "-o" out))))

(println "Generated" (count icons) "icons in" png-dir)
