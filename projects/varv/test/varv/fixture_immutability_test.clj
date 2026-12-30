(ns varv.fixture-immutability-test
  "Contract invariant adapted from noodle's fixtures_immutability_test: running
  the eval fixture graders must never mutate or leave files inside eval/ or
  principles/."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [varv.tasks :as tasks])
  (:import [java.security MessageDigest]))

(defn- sha256-bytes
  [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md bs)
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest md)))))

(defn- snapshot-tree
  [roots]
  (into (sorted-map)
        (for [root roots
              :when (fs/exists? root)
              f (fs/glob root "**" {:hidden true})
              :when (fs/regular-file? f)]
          [(str (fs/normalize f)) (sha256-bytes (fs/read-all-bytes f))])))

(deftest eval-graders-do-not-mutate-fixtures-or-principles
  (let [roots ["eval" "principles"]
        before (snapshot-tree roots)]
    (is (pos? (count before)) "fixture and principle roots must be non-empty")
    (let [out (with-out-str (tasks/verify-graders!))
          after (snapshot-tree roots)]
      (is (every? #(str/includes? out (str "grader verified " (:id %))) tasks/tasks)
          "every eval grader ran to completion")
      (is (= before after)
          (str "fixture or principle files changed during verify-graders!: added="
               (remove before (keys after))
               " removed=" (remove after (keys before))
               " modified=" (for [[k v] after :when (and (contains? before k) (not= v (before k)))] k))))))
