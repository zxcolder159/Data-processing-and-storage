(ns taskc4.core-test
  (:require [clojure.test :refer :all]
            [taskc4.core :refer :all]))

(defn- await-all
  "Waits sequentially (in topological order) for each worker agent to complete
   pending actions and asserts none errored."
  [& workers]
  (doseq [w workers]
    (await w)
    (is (nil? (agent-error w)) (str "Agent failed with error: " (agent-error w)))))

(deftest notify-msg-incremental-buffering-test
  (testing "factory buffers partial amounts until bill is satisfied, then produces and resets buffer"
    (let [out (storage "Out" 0)
          in (storage "Ore" 0)
          f (factory 2 20 out "Ore" 5)
          w (:worker f)]
      ;; Put 2 Ore and notify -> buffered 2, nothing produced yet
      (swap! (:storage in) + 2)
      (send w notify-msg "Ore" (:storage in) 2)
      (await-all w (:worker out))
      (is (= 0 @(:storage in)))
      (is (= {"Ore" 2} (:buffer @w)))
      (is (= 0 @(:storage out)))

      ;; Put 5 Ore and notify -> only takes 3 needed, leaves 2 in storage, produces 2 Out
      (swap! (:storage in) + 5)
      (send w notify-msg "Ore" (:storage in) 5)
      (await-all w (:worker out))
      (is (= 2 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))
      (is (= 2 @(:storage out))))))

(deftest notify-msg-multi-ware-test
  (testing "factory waits for all required ware types before starting production cycle"
    (let [clock-storage (storage "Clock" 0)
          clock-factory (factory 1 30 clock-storage "Lumber" 5 "Gears" 10)
          lumber-storage (storage "Lumber" 0 clock-factory)
          gears-storage (storage "Gears" 0 clock-factory)]
      ;; Supply lumber only
      (send (:worker lumber-storage) supply-msg 5)
      (await-all (:worker lumber-storage) (:worker clock-factory))
      (is (= {"Lumber" 5 "Gears" 0} (:buffer @(:worker clock-factory))))
      (is (= 0 @(:storage clock-storage)))

      ;; Supply partial gears (4, then 4)
      (send (:worker gears-storage) supply-msg 4)
      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker gears-storage) (:worker clock-factory))
      (is (= {"Lumber" 5 "Gears" 8} (:buffer @(:worker clock-factory))))
      (is (= 0 @(:storage clock-storage)))

      ;; Supply 4 more gears -> takes 2, leaves 2 in gears-storage, produces 1 Clock
      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker gears-storage) (:worker clock-factory) (:worker clock-storage))
      (is (= {"Lumber" 0 "Gears" 0} (:buffer @(:worker clock-factory))))
      (is (= 1 @(:storage clock-storage)))
      (is (= 2 @(:storage gears-storage)))

      ;; Next cycle picks up the 2 leftover gears plus 4+4 new gears + 5 lumber
      (send (:worker lumber-storage) supply-msg 5)
      (send (:worker gears-storage) supply-msg 4)
      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker lumber-storage) (:worker gears-storage)
                 (:worker clock-factory) (:worker clock-storage))
      (is (= 2 @(:storage clock-storage)))
      (is (= 0 @(:storage gears-storage))))))

(deftest notify-msg-validation-and-contention-test
  (testing "handles empty storage without agent error (validation exception)"
    (let [out (storage "Out" 0)
          in (storage "Ore" 0)
          f (factory 1 10 out "Ore" 3)
          w (:worker f)]
      ;; Storage is 0, amount claims 3 -> must not throw or fail agent
      (send w notify-msg "Ore" (:storage in) 3)
      (await-all w)
      (is (= 0 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))))

  (testing "ignores wares not in factory bill"
    (let [out (storage "Out" 0)
          in (storage "Wood" 0)
          f (factory 1 10 out "Ore" 3)
          w (:worker f)]
      (swap! (:storage in) + 5)
      (send w notify-msg "Wood" (:storage in) 5)
      (await-all w)
      (is (= 5 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))))

  (testing "concurrent consumers never drive storage negative or enter error state"
    (let [out-a (storage "A" 0)
          out-b (storage "B" 0)
          fac-a (factory 1 5 out-a "Ore" 10)
          fac-b (factory 1 5 out-b "Ore" 4)
          ore (storage "Ore" 0 fac-a fac-b)]
      (dotimes [_ 25]
        (send (:worker ore) supply-msg 2))
      (await-all (:worker ore) (:worker fac-a) (:worker fac-b)
                 (:worker out-a) (:worker out-b))
      (is (>= @(:storage ore) 0))
      ;; Total Ore supplied = 50; verify conservation across buffers + outputs + storage
      (let [used-a (+ (* 10 @(:storage out-a))
                      (get-in @(:worker fac-a) [:buffer "Ore"]))
            used-b (+ (* 4 @(:storage out-b))
                      (get-in @(:worker fac-b) [:buffer "Ore"]))]
        (is (= 50 (+ used-a used-b @(:storage ore))))))))

(deftest shortage-production-line-test
  (testing "both safes and cuckoo-clocks are produced despite ore/metal shortage"
    ;; Same ratios as production configuration, 100x faster cycle durations for fast CI
    (let [safe-st (storage "Safe" 0)
          safe-fac (factory 1 30 safe-st "Metal" 3)
          clock-st (storage "Cuckoo-clock" 0)
          clock-fac (factory 1 20 clock-st "Lumber" 5 "Gears" 10)
          gears-st (storage "Gears" 0 clock-fac)
          gears-fac (factory 4 10 gears-st "Ore" 4)
          metal-st (storage "Metal" 0 safe-fac)
          metal-fac (factory 1 10 metal-st "Ore" 10)
          lumber-st (storage "Lumber" 0 clock-fac)
          lumber-src (source 5 40 lumber-st)
          ore-st (storage "Ore" 0 metal-fac gears-fac)
          ore-src (source 2 10 ore-st)]
      (.start ore-src)
      (.start lumber-src)
      (try
        ;; Wait up to 5 seconds until at least 1 Safe and 1 Cuckoo-clock are produced
        (let [deadline (+ (System/currentTimeMillis) 5000)]
          (while (and (< (System/currentTimeMillis) deadline)
                      (or (< @(:storage safe-st) 1)
                          (< @(:storage clock-st) 1)))
            (Thread/sleep 50)))
        (finally
          (.interrupt ore-src)
          (.interrupt lumber-src)
          (.join ore-src)
          (.join lumber-src)))
      (await-all (:worker ore-st) (:worker lumber-st)
                 (:worker metal-fac) (:worker gears-fac)
                 (:worker metal-st) (:worker gears-st)
                 (:worker safe-fac) (:worker clock-fac)
                 (:worker safe-st) (:worker clock-st))
      (is (pos? @(:storage safe-st)) "Expected at least one Safe to be produced")
      (is (pos? @(:storage clock-st)) "Expected at least one Cuckoo-clock to be produced"))))
