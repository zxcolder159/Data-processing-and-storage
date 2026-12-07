(ns taskc4.core)

(declare supply-msg)
(declare notify-msg)

(defn storage
  "Creates a new storage
   ware - a name of ware to store (string)
   notify-step - amount of stored items required for logger to react. 0 means no logging
   consumers - factories to notify when the storage is updated
   returns a map that contains:
     :storage - an atom to store items that can be used by factories directly
     :ware - a stored ware name
     :worker - an agent to send supply-msg"
  [ware notify-step & consumers]
  (let [counter (atom 0 :validator #(>= % 0)),
        worker-state {:storage counter,
                      :ware ware,
                      :notify-step notify-step,
                      :consumers consumers}]
    {:storage counter,
     :ware ware,
     :worker (agent worker-state)}))

(defn factory
  "Creates a new factory
   amount - number of items produced per cycle
   duration - cycle duration in milliseconds
   target-storage - a storage to place products with supply-msg
   ware-amounts - a list of ware names and their amounts required for a single cycle
   returns a map that contains:
     :worker - an agent to send notify-msg"
  [amount duration target-storage & ware-amounts]
  (let [bill (apply hash-map ware-amounts),
        buffer (reduce-kv (fn [acc k _] (assoc acc k 0))
                          {} bill),
        ;;a state of factory agent:
        ;;  :amount - a number of items to produce per cycle
        ;;  :duration - a duration of cylce
        ;;  :target-storage - a storage to place products (via supply-msg to its worker)
        ;;  :bill - a map with ware names as keys and their amounts of values
        ;;     shows how many wares must be consumed to perform one production cycle
        ;;  :buffer - a map with similar structure as for :bill that shows how many wares are already collected;
        ;;     it is the only mutable part.
        worker-state {:amount amount,
                      :duration duration,
                      :target-storage target-storage,
                      :bill bill,
                      :buffer buffer}]
    {:worker (agent worker-state)}))

(defn source
  "Creates a source that is a thread that produces 'amount' of wares per cycle to store in 'target-storage'
   and with given cycle 'duration' in milliseconds
   returns Thread that must be run explicitly"
  [amount duration target-storage]
  (new Thread
       (fn []
         (try
           (loop []
             (when-not (Thread/interrupted)
               (Thread/sleep duration)
               (send (target-storage :worker) supply-msg amount)
               (recur)))
           (catch InterruptedException _)))))

(defn supply-msg
  "A message that can be sent to a storage worker to notify that the given 'amount' of wares should be added.
   Adds the given 'amount' of ware to the storage and notifies all the registered factories about it
   state - see code of 'storage' for structure"
  [state amount]
  (swap! (state :storage) #(+ % amount))      ;update counter, could not fail
  (let [ware (state :ware),
        cnt @(state :storage),
        notify-step (state :notify-step),
        consumers (state :consumers)]
    ;;logging part, notify-step == 0 means no logging
    (when (and (> notify-step 0)
               (> (int (/ cnt notify-step))
                  (int (/ (- cnt amount) notify-step))))
      (println (.format (new java.text.SimpleDateFormat "hh.mm.ss.SSS") (new java.util.Date))
               "|" ware "amount: " cnt))
    ;;factories notification part
    (when consumers
      (doseq [consumer (shuffle consumers)]
        (send (consumer :worker) notify-msg ware (state :storage) amount))))
  state)                 ;worker itself is immutable, keeping configuration only

(defn- try-take!
  "Attempts to retrieve up to `needed` items from `storage-atom`.
   Retries if concurrent consumers reduce the storage below `to-take`, handling
   the atom validator's IllegalStateException."
  [storage-atom needed]
  (loop []
    (let [available @storage-atom
          to-take (min needed available)]
      (if (pos? to-take)
        (let [res (try
                    (swap! storage-atom #(- % to-take))
                    to-take
                    (catch IllegalStateException _
                      ::retry))]
          (if (= res ::retry)
            (recur)
            res))
        0))))

(defn- enough-wares?
  "Returns true if `buffer` contains at least the required amount of every ware in `bill`."
  [bill buffer]
  (every? (fn [[ware req]]
            (>= (get buffer ware 0) req))
          bill))

(defn notify-msg
  "A message that can be sent to a factory worker to notify that the provided 'amount' of 'ware's are
   just put to the 'storage-atom'."
  [state ware storage-atom _amount]
  (let [bill (:bill state)
        buffer (:buffer state)
        needed (- (get bill ware 0) (get buffer ware 0))
        taken (if (pos? needed)
                (try-take! storage-atom needed)
                0)
        new-buffer (if (pos? taken)
                     (update buffer ware (fnil + 0) taken)
                     buffer)]
    (if (enough-wares? bill new-buffer)
      (let [consumed-buffer (reduce-kv (fn [acc k req]
                                         (update acc k (fnil - 0) req))
                                       new-buffer
                                       bill)]
        (Thread/sleep (:duration state))
        (when-let [target-worker (get-in state [:target-storage :worker])]
          (send target-worker supply-msg (:amount state)))
        (assoc state :buffer consumed-buffer))
      (assoc state :buffer new-buffer))))

;;;
(def safe-storage (storage "Safe" 1))
(def safe-factory (factory 1 3000 safe-storage "Metal" 3))
(def cuckoo-clock-storage (storage "Cuckoo-clock" 1))
(def cuckoo-clock-factory (factory 1 2000 cuckoo-clock-storage "Lumber" 5 "Gears" 10))
(def gears-storage (storage "Gears" 20 cuckoo-clock-factory))
(def gears-factory (factory 4 1000 gears-storage "Ore" 4))
(def metal-storage (storage "Metal" 5 safe-factory))
(def metal-factory (factory 1 1000 metal-storage "Ore" 10))
(def lumber-storage (storage "Lumber" 20 cuckoo-clock-factory))
(def lumber-mill (source 5 4000 lumber-storage))
(def ore-storage (storage "Ore" 10 metal-factory gears-factory))
(def ore-mine (source 2 1000 ore-storage))

;;;runs sources and the whole process as the result
(defn start []
  (.start ore-mine)
  (.start lumber-mill))

;;;stops running process
;;;recompile the code after it to reset all the process
(defn stop []
  (.interrupt ore-mine)
  (.interrupt lumber-mill))

;;;This could be used to acquire errors from workers
;;;(agent-error (gears-factory :worker))
;;;(agent-error (metal-storage :worker))

(defn -main [& args]
  (let [run-ms (if-let [arg (first args)]
                 (Long/parseLong arg)
                 45000)]
    (start)
    (Thread/sleep run-ms)
    (stop)
    (.join ore-mine)
    (.join lumber-mill)
    (doseq [w [(:worker ore-storage) (:worker lumber-storage)
               (:worker metal-factory) (:worker gears-factory)
               (:worker metal-storage) (:worker gears-storage)
               (:worker safe-factory) (:worker cuckoo-clock-factory)
               (:worker safe-storage) (:worker cuckoo-clock-storage)]]
      (await w)
      (when-let [err (agent-error w)]
        (println "Agent error:" err)))
    (println "Produced Safes:" @(:storage safe-storage))
    (println "Produced Cuckoo-clocks:" @(:storage cuckoo-clock-storage))
    (shutdown-agents)))
