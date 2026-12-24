(ns tools.agents.openai.polling-test
  "Deadlines, paging and answers of poll-root-turn and
   files-wait-for-processing, on a clock the fake transport and the sleeps
   move: nothing here waits."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.files :as files]))

(defn- run-poll
  "Call (poll client clock-opts) against answers, a seq of
     {:takes ms :status n :body value :headers m :deaf? bool}
   used one per request, the last one repeating. A request that takes longer
   than its :timeout-ms ends there with a timeout, unless :deaf?. Returns
   {:value :data :requests :now :sleeps}; each request with :at, its time."
  [client-opts answers poll]
  (let [clock  (atom 0)
        sleeps (atom [])
        sent   (atom [])
        sleep  (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))
        http   (fn [{:keys [timeout-ms] :as req}]
                 (let [{:keys [takes status body headers deaf?]}
                       (nth answers (min (count @sent) (dec (count answers))))
                       takes (or takes 0)]
                   (swap! sent conj (assoc req :at @clock))
                   (when (> (count @sent) 1000) (throw (Error. "runaway poll")))
                   (if (and timeout-ms (> takes timeout-ms) (not deaf?))
                     (do (swap! clock + timeout-ms) (throw (java.net.http.HttpTimeoutException. "request timed out")))
                     (do (swap! clock + takes)
                         {:status (or status 200) :headers (or headers {}) :body (oai/write-json body)}))))
        client (oai/client (merge {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 0} client-opts))
        out    (with-redefs-fn {#'oai/sleep! sleep}
                 #(try {:value (poll client {:sleep-fn sleep :now-fn (fn [] @clock)})}
                       (catch Exception e {:data (ex-data e)})))]
    (assoc out :requests @sent :now @clock :sleeps @sleeps)))

(def ^:private polls
  "The two polls under one shape: :call takes the deadline and the interval."
  [{:call    (fn [deadline interval]
               (fn [client opts] (agents/poll-root-turn client "s" (assoc opts :timeout-ms deadline :interval-ms interval))))
    :timeout :tools.agents.openai/poll-timeout
    :pending {"data" [{"id" "t1" "status" "in_progress"}]}
    :final   {"data" [{"id" "t1" "status" "completed"}]}
    :result  {"id" "t1" "status" "completed"}
    :seen    (fn [data] (get-in data [:turn "status"]))}
   {:call    (fn [deadline interval]
               (fn [client opts] (files/files-wait-for-processing client "f" (assoc opts :max-wait-ms deadline :poll-interval-ms interval))))
    :timeout :tools.agents.openai/wait-timeout
    :pending {"id" "f" "status" "in_progress"}
    :final   {"id" "f" "status" "processed"}
    :result  {"id" "f" "status" "processed"}
    :seen    (fn [data] (get-in data [:file "status"]))}])

(deftest a-poll-ends-by-its-deadline
  (doseq [{:keys [call timeout pending seen]} polls]
    (doseq [[deadline interval] [[1000 60000] [1000 1000] [1000 999] [10000 3000] [1 5000]]]
      (testing (str "deadline " deadline " interval " interval)
        (let [{:keys [data now requests]} (run-poll {} [{:body pending}] (call deadline interval))]
          (is (= timeout (:type data)))
          (is (= "in_progress" (seen data)) "the last answer is in ex-data")
          (is (= deadline now))
          (is (= (quot (dec (+ deadline interval)) interval) (count requests))))))))

(deftest a-poll-gives-each-request-only-the-time-that-is-left
  (doseq [{:keys [call pending]} polls]
    (is (= [10000 7000 4000 1000]
           (map :timeout-ms (:requests (run-poll {} [{:body pending}] (call 10000 3000))))))
    (is (= [500 500 500 500]
           (map :timeout-ms (:requests (run-poll {:timeout-ms 500} [{:body pending}] (call 10000 3000)))))
        "the client's own shorter timeout stays")
    (is (= [10000 7000 4000 1000]
           (map :timeout-ms (:requests (run-poll {:timeout-ms nil} [{:body pending}] (call 10000 3000)))))
        "a client without a timeout gets one")))

(deftest a-stalled-poll-ends-in-the-timeout-of-the-poll
  (doseq [{:keys [call timeout pending seen]} polls]
    (doseq [retries [0 2]]
      (testing (str "max-retries " retries)
        (let [{:keys [data now]} (run-poll {:max-retries retries} [{:body pending} {:takes 1000000 :body pending}] (call 5000 1000))]
          (is (= timeout (:type data)))
          (is (= "in_progress" (seen data)))
          (is (= 5000 now)))))))

(deftest a-poll-counts-the-backoff-of-its-retries
  (doseq [{:keys [call timeout pending]} polls]
    (let [{:keys [data now requests]}
          (run-poll {:max-retries 5} [{:status 503 :headers {"retry-after" "60"} :body {}}] (call 5000 1000))]
      (is (= timeout (:type data)))
      (is (= 5000 now))
      (is (= 1 (count requests))))
    (testing "a retry inside the deadline still happens"
      (let [{:keys [data now requests]}
            (run-poll {:max-retries 5} [{:status 503 :headers {"retry-after" "2"} :body {}} {:body pending}] (call 5000 1000))]
        (is (= timeout (:type data)))
        (is (= 5000 now))
        (is (= [0 2000 3000 4000] (map :at requests)))))))

(deftest a-final-answer-wins-over-the-deadline
  (doseq [{:keys [call pending final result]} polls]
    (is (= result (:value (run-poll {} [{:takes 9000 :deaf? true :body final}] (call 5000 1000)))))
    (is (= result (:value (run-poll {} [{:body pending} {:takes 9000 :deaf? true :body final}] (call 5000 1000)))))))

(deftest a-poll-without-time-asks-once
  (doseq [{:keys [call timeout pending final result]} polls]
    (doseq [deadline [0 -5]]
      (is (= result (:value (run-poll {} [{:takes 300 :body final}] (call deadline 1000)))))
      (let [{:keys [data requests sleeps]} (run-poll {} [{:takes 300 :body pending}] (call deadline 1000))]
        (is (= timeout (:type data)))
        (is (= [1 []] [(count requests) sleeps]))))))

(deftest a-deadline-does-not-follow-the-wall-clock
  (doseq [{:keys [call pending final result]} polls]
    (let [clock (atom 0)
          http  (let [n (atom 0)]
                  (fn [_] {:status 200 :headers {} :body (oai/write-json (if (< (swap! n inc) 3) pending final))}))
          c     (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http})]
      (with-redefs-fn {#'oai/sleep!       #(swap! clock + %)
                       #'oai/monotonic-ms (fn [] @clock)
                       #'oai/now-ms       (fn [] (rand-int Integer/MAX_VALUE))}
        #(is (= result ((call 5000 1000) c {}))))
      (is (= 2000 @clock)))))

(deftest an-http-error-of-a-poll-is-not-a-timeout
  (doseq [{:keys [call pending]} polls]
    (is (= [:tools.agents.openai/not-found-error 404]
           ((juxt :type :status) (:data (run-poll {} [{:body pending} {:status 404 :body {}}] (call 5000 1000))))))
    (is (= [:tools.agents.openai/api-connection-error true]
           ((juxt :type :timeout?) (:data (run-poll {:timeout-ms 100} [{:takes 1000 :body pending}] (call 5000 1000)))))
        "the client's own timeout, with time left")))

;; ---------------------------------------------------------------------------
;; poll-root-turn: pages
;; ---------------------------------------------------------------------------

(defn- subagent-turns [from n]
  (mapv #(hash-map "id" (str "s" %) "status" "completed" "subagent_id" "sub") (range from (+ from n))))

(defn- after-of [{:keys [url]}] (second (re-find #"[?&]after=([^&]*)" url)))

(defn- poll-pages [opts & pages]
  (run-poll {} (map #(hash-map :body %) pages)
            (fn [client clock] (agents/poll-root-turn client "s" (merge clock {:timeout-ms 5000 :interval-ms 1000} opts)))))

(deftest poll-root-turn-follows-the-pages-to-the-root-turn
  (let [root {"id" "r1" "status" "completed"}
        p1   {"data" (subagent-turns 0 20) "has_more" true "last_id" "s19"}]
    (testing "on the second and on the third page"
      (let [{:keys [value requests]} (poll-pages {} p1 {"data" [root] "has_more" false})]
        (is (= root value))
        (is (= [nil "s19"] (map after-of requests))))
      (let [{:keys [value requests]} (poll-pages {} p1 {"data" (subagent-turns 20 20) "has_more" true "last_id" "s39"}
                                                 {"data" [root] "has_more" true "last_id" "r1"})]
        (is (= root value))
        (is (= [nil "s19" "s39"] (map after-of requests)))))
    (testing "without last_id the last turn of the page is the cursor, as in the SDK"
      (is (= [nil "s19"] (map after-of (:requests (poll-pages {} (dissoc p1 "last_id") {"data" [root]}))))))
    (testing "a page with a root turn is the last one asked for"
      (is (= 1 (count (:requests (poll-pages {} {"data" [root] "has_more" true "last_id" "r1"}))))))))

(deftest poll-root-turn-stops-paging-at-after
  (let [old {"id" "r0" "status" "completed"}
        p   (fn [& turns] {"data" (vec turns) "has_more" true "last_id" "x"})
        {:keys [data requests]} (poll-pages {:after "r0" :timeout-ms 1000 :interval-ms 1000} (p old))]
    (is (= [:tools.agents.openai/poll-timeout nil] ((juxt :type :turn) data)))
    (is (= [nil] (map after-of requests)))
    (testing "found on a later page"
      (let [{:keys [data requests]} (poll-pages {:after "r0" :timeout-ms 1000 :interval-ms 1000}
                                                {"data" (subagent-turns 0 2) "has_more" true "last_id" "s1"} (p old))]
        (is (= [:tools.agents.openai/poll-timeout nil] ((juxt :type :turn) data)))
        (is (= [nil "s1"] (map after-of requests)))))
    (testing "a newer root turn beside it is the answer"
      (is (= "r1" (get (:value (poll-pages {:after "r0"} (p {"id" "r1" "status" "completed" "created_at" 2} (assoc old "created_at" 1)))) "id"))))))

(deftest poll-root-turn-does-not-run-in-circles
  (let [same {"data" (subagent-turns 0 2) "has_more" true "last_id" "s1"}
        {:keys [data requests]} (poll-pages {:timeout-ms 1000 :interval-ms 1000} same)]
    (is (= :tools.agents.openai/invalid-response (:type data)) "a page that points to itself, R73")
    (is (= [nil "s1"] (map after-of requests))))
  (is (= 1 (count (:requests (poll-pages {:timeout-ms 1000 :interval-ms 1000} {"data" [] "has_more" true}))))
      "an empty page has no cursor"))

;; ---------------------------------------------------------------------------
;; Answers of the wrong shape
;; ---------------------------------------------------------------------------

(deftest an-answer-that-is-no-object-is-invalid-response
  (doseq [body [[] 42 "s" nil]]
    (testing (pr-str body)
      (doseq [[fname poll] {"files-wait-for-processing" #(files/files-wait-for-processing %1 "f" %2)
                            "poll-root-turn"            #(agents/poll-root-turn %1 "s" %2)
                            "batches-results"           (fn [client _] (batches/batches-results client "b"))}]
        (testing fname
          (let [{:keys [data requests]} (run-poll {} [{:body body}] poll)]
            (is (= :tools.agents.openai/invalid-response (:type data)))
            (is (= 1 (count requests)))))))))

(deftest a-turn-list-whose-data-is-no-array-is-invalid-response
  (doseq [data [{"a" 1} "s" 42 true nil]
          page [{"data" data} {"data" data "has_more" true} {"data" data "has_more" true "last_id" "x"}]]
    (testing (pr-str page)
      (let [{:keys [data requests]} (poll-pages {} page)]
        (is (= :tools.agents.openai/invalid-response (:type data)))
        (is (= 1 (count requests)))))))

(deftest a-turn-that-has-not-settled-keeps-the-poll-going
  (let [done {"id" "t" "status" "completed"}
        {:keys [value sleeps]} (poll-pages {:timeout-ms 9000} {"data" []} {"data" (subagent-turns 0 2)} {"data" [{"id" "t" "status" "queued"}]}
                                           {"data" [{"id" "t" "status" "new"}]} {"data" [{"id" "t"}]} {"data" [done]})]
    (is (= done value))
    (is (= 5 (count sleeps)))))

(deftest a-file-status-this-library-does-not-know-keeps-waiting
  (let [{:keys [value sleeps]} (run-poll {} [{:body {"id" "f"}} {:body {"id" "f" "status" "new"}} {:body {"id" "f" "status" "processed"}}]
                                         #(files/files-wait-for-processing %1 "f" %2))]
    (is (= "processed" (get value "status")))
    (is (= [5000 5000] sleeps) "the default interval")))
