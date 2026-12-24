(ns tools.agents.mcp.subscriptions-test
  "subscriptions/listen on a stdio connection: which filters are taken, and
   that each change after the acknowledgment arrives once."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

(def srv
  (server/server {:name "s" :tools-list-changed? true :prompts-list-changed? true :resources-list-changed? true :resources-subscribe? true
                  :tools [{:name "t" :handler (fn [_ _] "x")}]}))

(defn- connect
  "A connection and the messages it wrote. on-write is called with each
   message, on the writing thread, after it was recorded."
  ([] (connect (fn [_ _])))
  ([on-write]
   (let [written (atom [])
         conn (promise)]
     (deliver conn (stdio/connection srv {:write-fn (fn [s]
                                                      (let [m (mcp/read-json s)]
                                                        (swap! written conj m)
                                                        (on-write @conn m)))}))
     [@conn written])))

(defn- listen [id notifications]
  (mcp/request id "subscriptions/listen"
               (cond-> {"_meta" (mcp/request-meta {})} (not= ::none notifications) (assoc "notifications" notifications))))

(defn- summary [m]
  [(or (get m "method") (get-in m ["error" "code"]) :response)
   (or (get-in m ["params" "_meta" mcp/meta-subscription-id]) (get m "id"))])

(def ^:private ack "notifications/subscriptions/acknowledged")
(def ^:private changed "notifications/tools/list_changed")

(deftest a-filter-of-the-wrong-shape-opens-no-stream
  (doseq [bad [::none nil "x" [1] 5 true
               {"toolsListChanged" "yes"} {"promptsListChanged" 1} {"resourcesListChanged" {}}
               {"resourceSubscriptions" 5} {"resourceSubscriptions" "abc"} {"resourceSubscriptions" {"a" 1}}
               {"resourceSubscriptions" [1]} {"resourceSubscriptions" ["x://1" nil]}]
          :let [[conn written] (connect)]]
    (testing (pr-str bad)
      (stdio/handle-message! conn (listen 1 bad))
      (is (= [[-32602 1]] (mapv summary @written)))
      (is (= 0 (stdio/notify! conn mcp/tools-list-changed-notification)))))
  (doseq [good [{} {"toolsListChanged" false} {"resourceSubscriptions" []} {"unknown" 5}
                {"toolsListChanged" true "resourceSubscriptions" ["x://1"]}]
          :let [[conn written] (connect)]]
    (stdio/handle-message! conn (listen 1 good))
    (is (= [[ack 1]] (mapv summary @written)) (pr-str good))))

(deftest a-second-listen-with-an-id-in-use-is-refused-and-the-first-goes-on
  (let [[conn written] (connect)]
    (stdio/handle-message! conn (listen 3 {"toolsListChanged" true}))
    (stdio/handle-message! conn (listen 3 {"promptsListChanged" true}))
    (is (= 1 (stdio/notify! conn mcp/tools-list-changed-notification)))
    (is (= 0 (stdio/notify! conn mcp/prompts-list-changed-notification)))
    (is (= [[ack 3] [-32600 3] [changed 3]] (mapv summary @written)))
    (testing "and the id is free again after the cancellation"
      (stdio/handle-message! conn (mcp/cancelled-notification 3))
      (stdio/handle-message! conn (listen 3 {"promptsListChanged" true}))
      (is (= 1 (stdio/notify! conn mcp/prompts-list-changed-notification))))))

(deftest a-change-made-as-soon-as-the-client-has-the-acknowledgment-arrives
  ;; The change comes from another thread while the acknowledgment is being
  ;; written: that thread is waited for as long as it can make progress.
  (let [change (promise)
        [conn written] (connect (fn [conn m]
                                  (when (= ack (get m "method"))
                                    (let [t (Thread. (fn [] (deliver change (stdio/notify! conn mcp/tools-list-changed-notification))))]
                                      (.start t)
                                      (.join t 300)))))]
    (stdio/handle-message! conn (listen 1 {"toolsListChanged" true}))
    (is (= 1 (deref change 5000 :timeout)))
    (is (= [[ack 1] [changed 1]] (mapv summary @written)))))

(deftest nothing-follows-a-cancellation
  ;; A change is being written to stream 1 when the client cancels stream 2.
  (let [cancelled (promise)
        written* (atom [])
        [conn written] (connect (fn [conn m]
                                  (swap! written* conj m)
                                  (when (and (= [changed 1] (summary m)) (not (realized? cancelled)))
                                    (let [t (Thread. (fn []
                                                       (stdio/handle-message! conn (mcp/cancelled-notification 2))
                                                       (deliver cancelled (count @written*))))]
                                      (.start t)
                                      (.join t 300)))))]
    (stdio/handle-message! conn (listen 1 {"toolsListChanged" true}))
    (stdio/handle-message! conn (listen 2 {"toolsListChanged" true}))
    (stdio/notify! conn mcp/tools-list-changed-notification)
    (let [handled-at (deref cancelled 5000 0)]
      (is (pos? handled-at))
      (stdio/notify! conn mcp/tools-list-changed-notification)
      (is (= [] (filterv #(= [changed 2] (summary %)) (drop handled-at @written))))
      (is (= 2 (count (filter #(= [changed 1] (summary %)) @written)))))))

(deftest every-change-reaches-every-stream-once-beside-other-requests
  (let [[conn written] (connect)
        change (fn [i] (mcp/resource-updated-notification (str "x://" i)))
        threads 4 each 100
        uris (mapv #(str "x://" %) (range (* threads each)))]
    (stdio/handle-message! conn (listen "a" {"resourceSubscriptions" uris}))
    (stdio/handle-message! conn (listen "b" {"resourceSubscriptions" uris}))
    (let [ts (mapv (fn [t] (doto (Thread. (fn [] (dotimes [i each] (stdio/notify! conn (change (+ (* t each) i))))))
                             (.start)))
                   (range threads))]
      (dotimes [i 50] (stdio/handle-message! conn (mcp/request i "tools/call" {"name" "t" "_meta" (mcp/request-meta {})})))
      (run! #(.join ^Thread % 20000) ts))
    (is (= 50 (count (filter #(contains? % "result") @written))))
    (doseq [id ["a" "b"]]
      (is (= (sort uris)
             (sort (keep #(when (= ["notifications/resources/updated" id] (summary %)) (get-in % ["params" "uri"])) @written)))))))
