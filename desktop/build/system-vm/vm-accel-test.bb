#!/usr/bin/env snabb
;; Pure parse / boundary tests for desktop/lib/vm_accel.clj.
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[clojure.test :refer [deftest is run-tests]])

(cp/add-classpath (str (fs/normalize (fs/path (fs/parent (fs/absolutize *file*)) "../../lib"))))
(require '[vm-accel :as va])

(def m1-cpuinfo
  (str "processor\t: 0\nCPU part\t: 0x022\n\n"
       "processor\t: 1\nCPU part\t: 0x022\n\n"
       "processor\t: 2\nCPU part\t: 0x022\n\n"
       "processor\t: 3\nCPU part\t: 0x022\n\n"
       "processor\t: 4\nCPU part\t: 0x023\n\n"
       "processor\t: 5\nCPU part\t: 0x023\n\n"
       "processor\t: 6\nCPU part\t: 0x023\n\n"
       "processor\t: 7\nCPU part\t: 0x023\n"))

(def homogeneous-cpuinfo
  (str "processor\t: 0\nCPU part\t: 0xd0c\n\n"
       "processor\t: 1\nCPU part\t: 0xd0c\n"))

(deftest cpulist-count-cases
  (is (= 4 (va/parse-cpulist-count "4-7")))
  (is (= 1 (va/parse-cpulist-count "3")))
  (is (= 5 (va/parse-cpulist-count "0,2-3,6-7")))
  (is (nil? (va/parse-cpulist-count nil)))
  (is (nil? (va/parse-cpulist-count "  "))))

(deftest pcore-detection-cases
  (is (= "4-7" (va/parse-pcore-cpulist m1-cpuinfo)))
  (is (nil? (va/parse-pcore-cpulist homogeneous-cpuinfo)))
  (is (nil? (va/parse-pcore-cpulist ""))))

(deftest accel-cmd-cases
  (is (= {:mode :kvm :cpulist "4-7" :smp 4
          :prefix ["taskset" "-c" "4-7"]
          :args ["-enable-kvm" "-cpu" "host" "-smp" "4"]}
         (va/qemu-accel-cmd {:kvm? true :cpulist "4-7" :smp 8})))
  (is (= {:mode :kvm :cpulist nil :smp 4
          :prefix []
          :args ["-enable-kvm" "-cpu" "host" "-smp" "4"]}
         (va/qemu-accel-cmd {:kvm? true :cpulist nil :smp 4})))
  (is (= {:mode :tcg :cpulist nil :smp 4
          :prefix []
          :args ["-cpu" "max" "-smp" "4"]}
         (va/qemu-accel-cmd {:kvm? false :cpulist "4-7" :smp 4}))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
