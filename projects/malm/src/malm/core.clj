;; The pipeline: text -> nodes -> expanded nodes -> typed tree -> Zig.
(ns malm.core
  (:require [malm.read :as r]
            [malm.expand :as x]
            [malm.check :as c]
            [malm.emit :as e]
            [malm.interp :as i]))

(defn checked
  "The typed program for source text s; throws ex-info with :malm/error."
  [s]
  (-> s r/read-all x/expand-all c/check-program))

(defn zig [s] (e/emit-program (checked s)))

(defn checked-module
  "The typed module for source text s: no main, public struct names."
  [s]
  (-> s r/read-all x/expand-all (c/check-program {:require-main? false :module? true})))

(defn checked-library
  "The typed program for source text s, main or not: what malm verify and
  malm pbt check, so they take a module such as segel's clip.malm."
  [s]
  (-> s r/read-all x/expand-all (c/check-program {:require-main? false})))

(defn zig-module [s source] (e/emit-module (checked-module s) source))

(defn interpret [s] (i/run (checked s)))

(defn explain
  "A one-line message for a compile error of source s at file."
  [file s ex]
  (let [{:keys [malm/error span from]} (ex-data ex)
        [l col] (r/line-col s (first span))]
    (str file ":" l ":" col ": error " (name error) ": " (ex-message ex)
         (when from
           (let [[ml mc] (r/line-col s (first (:span from)))]
             (str " (in the expansion of macro " (:macro from) " defined at " file ":" ml ":" mc ")"))))))
