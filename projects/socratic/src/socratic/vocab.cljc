(ns socratic.vocab
  "What a subject's parts are called, by its kind. A subject's text has two
  levels of parts and numbered lines in them, so a reference is always
  part.unit.line (3.2.82): an act and a scene in a play, a chapter and a
  section in a guide. The lines keep :act and :scene as the two levels'
  numbers whatever the kind.")

(def ^:private kinds
  {:play {:part "Act" :unit "Scene" :whole "Whole play" :read "Read the play"
          :ref-form "act.scene.line" :people "Character"
          :card-kinds {"quote" "recognise or complete a quoted line, and place it (act, scene, speaker)"
                       "speaker" "who says this, to whom, and why it matters there"
                       "theme" "how a passage bears on a theme of the work"
                       "rhetoric" "what a speech does to its listeners and by which devices"
                       "causality" "what an event leads to, or what caused it"}
          :needs-ref #{"quote" "speaker" "rhetoric"}
          :passage-card "quote"}
   :guide {:part "Chapter" :unit "Section" :whole "Whole guide" :read "Read the guide"
           :ref-form "chapter.section.line"
           :card-kinds {"concept" "what a thing is, in plain words, from first principles"
                        "mechanism" "how it works, or how two parts talk, step by step"
                        "design" "why it was built this way, and what the alternative would cost"
                        "fact" "a number, name or file path on this laptop, and what it means"}
           :needs-ref #{"fact"}
           :passage-card "concept"}})

(def card-kinds
  "Every card kind any subject may hold, and manual for cards made by hand."
  (into #{"manual"} (mapcat (comp keys :card-kinds) (vals kinds))))

(defn kind
  "The subject's kind as a keyword (JSON gives a string); :play when unset."
  [subject]
  (let [raw (when (map? subject) (:kind subject))
        k (cond
            (keyword? raw) raw
            (string? raw) (keyword raw)
            (symbol? raw) (keyword (name raw))
            :else :play)]
    (if (contains? kinds k) k :play)))

(defn of
  "The vocabulary for SUBJECT: :part :unit :whole :read :ref-form :people
  (nil when the kind has no people) :card-kinds :needs-ref :passage-card."
  [subject]
  (kinds (kind subject)))

(defn unit-heading
  "Act 3, Scene 2 or Chapter 3, Section 2."
  [subject part unit]
  (let [v (of subject)]
    (str (:part v) " " part ", " (:unit v) " " unit)))
