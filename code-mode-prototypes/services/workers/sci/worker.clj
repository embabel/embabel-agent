(ns renewal-worker
  (:require [cheshire.core :as json]
            [sci.core :as sci])
  (:import [java.io DataInputStream DataOutputStream]
           [java.security MessageDigest]))

;; The streams belong to this worker. Only the three functions below enter SCI.
(def in (DataInputStream. System/in))
(def out (DataOutputStream. System/out))
(def max-frame 262144)
(def calls (atom 0))

(defn check! [condition code]
  (when-not condition
    (throw (ex-info "Worker failure" {:code code}))))

(defn receive! []
  (let [n (.readInt in)]
    (check! (<= 1 n max-frame) :frame)
    (let [buf (byte-array n)]
      (.readFully in buf)
      (let [frame (json/parse-string-strict (String. buf "UTF-8") true)]
        (check! (map? frame) :frame)
        frame))))

(defn send! [frame]
  (let [buf (.getBytes (json/generate-string frame) "UTF-8")]
    (check! (<= 1 (alength buf) max-frame) :frame)
    (.writeInt out (alength buf))
    (.write out buf)
    (.flush out)))

(defn sha256 [s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (format "%064x" (java.math.BigInteger. 1 digest))))

(defn execute! [{:keys [type source run timeoutMs] :as start}]
  (check! (and (= "start" type) (string? source) (string? run)
               (contains? start :input) (integer? timeoutMs) (<= 1 timeoutMs 2147483647))
          :start)
  (let [deadline (+ (System/nanoTime) (* timeoutMs 1000000))
        check-time! #(check! (< (System/nanoTime) deadline) :timeout)
        call! (fn [operation args]
                (check-time!)
                (let [n (swap! calls inc)]
                  (check! (<= n 64) :budget)
                  (send! {:type "call" :seq n :operation operation :args args})
                  (let [response (receive!)
                        reply (:reply response)]
                    (when (and (= "crash" (:type response)) (= run (:run response))
                               (= n (:seq response)))
                      (System/exit 86))
                    (check-time!)
                    (check! (and (= "reply" (:type response)) (= n (:seq response))
                                 (map? reply) (= "ok" (:kind reply)) (contains? reply :value))
                            :reply)
                    (:value reply))))
        bindings {'renewing (fn [] (call! "customerService.renewing" {}))
                  'completed (fn [id]
                               (check! (string? id) :argument)
                               (call! "orderService.completed" {:customerId id}))
                  'eligible (fn [n]
                              (check! (and (integer? n) (<= -2147483648 n 2147483647)) :argument)
                              (call! "pricingService.eligible" {:completedOrders n}))}
        ;; Embedded SCI starts in the script's current namespace. Supply only this map there.
        opts {:namespaces {'renewal-worker bindings}
              :classes {}
              :interrupt-fn check-time!
              :allow '[renewing completed eligible
                       let let* fn fn* if if-not if-let if-some when when-not when-let
                       when-some and or not cond cond-> cond->> -> ->> as-> some-> some->> do
                       loop loop* recur letfn letfn* for lazy-seq
                       seq seq? seqable? sequential? coll? empty? some some? not-empty
                       every? not-every? not-any? nil? true? false? boolean
                       int integer? number? double long string? str keyword? vector? map? set?
                       odd? even? zero? pos? neg? inc dec + - * / < <= > >= = == not= compare
                       quot rem mod min max min-key max-key abs
                       identity constantly complement partial comp juxt apply fnil
                       list vector vec set hash-map array-map zipmap sorted-map sorted-set
                       conj cons concat into assoc assoc-in update update-in disj dissoc
                       merge merge-with contains? get get-in select-keys keys vals key val
                       count first second last nth rest next nnext peek pop subvec butlast
                       ffirst fnext nfirst take take-last take-while drop drop-while drop-last
                       sort sort-by reverse distinct distinct? frequencies group-by
                       map mapv mapcat map-indexed reduce reduce-kv filter filterv remove
                       keep keep-indexed range repeat partition partition-all split-at
                       chunked-seq? chunk-first chunk-rest chunk-buffer chunk-append
                       chunk-cons chunk unchecked-inc]}]
    (send! {:type "ready" :run run :sha256 (sha256 source)
            :worker (System/getenv "HOSTNAME")
            :platform (.toLowerCase (System/getProperty "os.name"))
            :arch (System/getProperty "os.arch")
            :runtime (str "SCI via Babashka " (System/getProperty "babashka.version"))})
    (let [result (sci/eval-string source opts)]
      (check! (sequential? result) :result)
      ;; Realization can trigger callbacks. Count them only after the result is materialized.
      (let [ids (vec (take 4097 result))]
        (check! (and (<= (count ids) 4096) (every? string? ids)) :result)
        (check-time!)
        (send! {:type "result" :value {:customerIds ids} :calls @calls})))))

(try
  (execute! (receive!))
  (catch Throwable t
    ;; Only release fixed diagnostic categories. Guest exceptions may contain data.
    (let [codes #{:frame :timeout :argument :reply :budget :start :result}
          code (or (some #(let [data (ex-data %)]
                            (or (codes (:code data)) (when (= :analysis (:phase data)) :analysis)))
                         (take-while some? (iterate ex-cause t)))
                   :evaluation)]
      (send! (if (= code :timeout)
               {:type "timeout"}
               {:type "failed" :error (name code)})))))
