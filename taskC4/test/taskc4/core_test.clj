(ns taskc4.core-test
  (:require [clojure.test :refer :all]
            [taskc4.core :refer :all]))

(defn- await-all
  [& workers]
  (doseq [w workers]
    (await w)
    (is (nil? (agent-error w)) (str "Ошибка агента: " (agent-error w)))))

(deftest notify-msg-incremental-buffering-test
  (testing "Фабрика накапливает сырьё и очищает буфер после выпуска продукции"
    (let [out (storage "Out" 0)
          in (storage "Ore" 0)
          f (factory 2 20 out "Ore" 5)
          w (:worker f)]
      (swap! (:storage in) + 2)
      (send w notify-msg "Ore" (:storage in) 2)
      (await-all w (:worker out))
      (is (= 0 @(:storage in)))
      (is (= {"Ore" 2} (:buffer @w)))
      (is (= 0 @(:storage out)))

      (swap! (:storage in) + 5)
      (send w notify-msg "Ore" (:storage in) 5)
      (await-all w (:worker out))
      (is (= 2 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))
      (is (= 2 @(:storage out))))))

(deftest notify-msg-multi-ware-test
  (testing "Фабрика запускает цикл, когда накопит все нужные материалы"
    (let [clock-storage (storage "Clock" 0)
          clock-factory (factory 1 30 clock-storage "Lumber" 5 "Gears" 10)
          lumber-storage (storage "Lumber" 0 clock-factory)
          gears-storage (storage "Gears" 0 clock-factory)]
      (send (:worker lumber-storage) supply-msg 5)
      (await-all (:worker lumber-storage) (:worker clock-factory))
      (is (= {"Lumber" 5 "Gears" 0} (:buffer @(:worker clock-factory))))
      (is (= 0 @(:storage clock-storage)))

      (send (:worker gears-storage) supply-msg 4)
      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker gears-storage) (:worker clock-factory))
      (is (= {"Lumber" 5 "Gears" 8} (:buffer @(:worker clock-factory))))
      (is (= 0 @(:storage clock-storage)))

      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker gears-storage) (:worker clock-factory) (:worker clock-storage))
      (is (= {"Lumber" 0 "Gears" 0} (:buffer @(:worker clock-factory))))
      (is (= 1 @(:storage clock-storage)))
      (is (= 2 @(:storage gears-storage)))

      (send (:worker lumber-storage) supply-msg 5)
      (send (:worker gears-storage) supply-msg 4)
      (send (:worker gears-storage) supply-msg 4)
      (await-all (:worker lumber-storage) (:worker gears-storage)
                 (:worker clock-factory) (:worker clock-storage))
      (is (= 2 @(:storage clock-storage)))
      (is (= 0 @(:storage gears-storage))))))

(deftest notify-msg-validation-and-contention-test
  (testing "Уведомление о пустом складе не вызывает ошибку агента"
    (let [out (storage "Out" 0)
          in (storage "Ore" 0)
          f (factory 1 10 out "Ore" 3)
          w (:worker f)]
      (send w notify-msg "Ore" (:storage in) 3)
      (await-all w)
      (is (= 0 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))))

  (testing "Фабрика пропускает материалы, которых нет в рецепте"
    (let [out (storage "Out" 0)
          in (storage "Wood" 0)
          f (factory 1 10 out "Ore" 3)
          w (:worker f)]
      (swap! (:storage in) + 5)
      (send w notify-msg "Wood" (:storage in) 5)
      (await-all w)
      (is (= 5 @(:storage in)))
      (is (= {"Ore" 0} (:buffer @w)))))

  (testing "При одновременной работе фабрик руда не теряется, а остаток на складе не уходит в минус"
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
      (let [used-a (+ (* 10 @(:storage out-a))
                      (get-in @(:worker fac-a) [:buffer "Ore"]))
            used-b (+ (* 4 @(:storage out-b))
                      (get-in @(:worker fac-b) [:buffer "Ore"]))]
        (is (= 50 (+ used-a used-b @(:storage ore))))))))

(deftest shortage-production-line-test
  (testing "Линия выпускает сейфы и часы с кукушкой при нехватке руды и металла"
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
      (is (pos? @(:storage safe-st)) "Ожидался выпуск хотя бы одного сейфа")
      (is (pos? @(:storage clock-st)) "Ожидался выпуск хотя бы одних часов с кукушкой"))))
