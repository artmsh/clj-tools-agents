(ns tools.agents.anthropic.resume-test
  "await-resumed over every way a history can end, and the limits of polling
   and paging. No sockets; polling runs on a clock of its own."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.support :refer [err-type json-reply recorder thrown]]
            [tools.agents.stream :as stream]))

(defn- event [id type] {"id" id "type" type})
(defn- running [id] (event id "session.status_running"))
(defn- rescheduled [id] (event id "session.status_rescheduled"))
(defn- idle [id reason] (assoc (event id "session.status_idle") "stop_reason" {"type" reason}))
(defn- error [id retry-status]
  (assoc (event id "session.error") "error" {"type" "x" "message" id "retry_status" {"type" retry-status}}))

(defn- live-stream
  "[stream closed?]: an EventStream over events that records close!."
  [events]
  (let [closed? (atom false)]
    [(reify
       clojure.lang.IReduceInit
       (reduce [_ f init] (reduce f init events))
       stream/EventStream
       (close! [_] (reset! closed? true))
       (outcome [_] nil)
       (response [_] nil))
     closed?]))

(defn- outcome
  "What await-resumed does: [type-or-:returned event-id error-message closed?]."
  [history live]
  (let [[s closed?] (live-stream live)
        result      (atom nil)
        e           (thrown #(reset! result (ma/await-resumed {:history history :stream s})))
        d           (ex-data e)]
    (if e
      [(:type d) (get-in d [:event "id"]) (get-in d [:error "message"]) @closed?]
      [:returned (get @result "id") nil @closed?])))

(def ^:private failed :tools.agents.anthropic/turn-failed)
(def ^:private terminated :tools.agents.anthropic/session-terminated)
(def ^:private session-error :tools.agents.anthropic/session-error)

(deftest settled-history-counts-everything-since-the-previous-end
  (doseq [between [[(rescheduled "s1")] [(running "s1")] [(rescheduled "s1") (running "s2")]]
          before  [[] [(error "old" "exhausted") (idle "i0" "end_turn")] [(error "old" "terminal") (idle "i0" "requires_action")]]
          :let    [history (fn [& xs] (vec (concat before [(running "r")] (first xs) between (rest xs))))]]
    (testing (pr-str before between)
      (is (= [failed "i1" "e1" true]
             (outcome (history [(error "e1" "exhausted")] (idle "i1" "retries_exhausted")) [(idle "x" "end_turn")])))
      (is (= [terminated "t1" "e1" true]
             (outcome (history [(error "e1" "retrying")] (event "t1" "session.status_terminated")) [])))
      (is (= [session-error "e1" "e1" true]
             (outcome (history [(error "e1" "terminal")] (idle "i1" "end_turn")) [])))
      (is (= [:returned "i1" nil true]
             (outcome (history [(error "e1" "retrying")] (idle "i1" "end_turn")) [(idle "x" "end_turn")]))))))

(def ^:private answers ["user.custom_tool_result" "user.tool_result" "user.tool_confirmation"])

(deftest user-event-after-the-last-idle-means-waiting
  (doseq [[reason types] {"requires_action" answers
                          "end_turn"        (into ["user.message" "user.define_outcome"] answers)}
          type  types
          after [[(event "u" type)] [(event "u0" "user.interrupt") (event "u" type)]
                 [(event "u" type) (event "u0" "user.interrupt")] [(event "o" "agent.message") (event "u" type)]]]
    (is (= [:returned "x" nil false]
           (outcome (into [(running "r") (idle "i1" reason)] after) [(running "r2") (idle "x" "end_turn")]))
        (pr-str reason after)))
  (testing "so does one queued during the turn that the server has not processed yet"
    (let [queued (fn [type at] (assoc (event "u" type) "processed_at" at))]
      (doseq [[ev reason expected]
              [[(queued "user.message" nil) "end_turn" [:returned "x" nil false]]
               [(queued "user.tool_confirmation" nil) "requires_action" [:returned "x" nil false]]
               ;; It stays queued until the calls are answered: waiting would never end.
               [(queued "user.message" nil) "requires_action" [:returned "i1" nil true]]
               [(queued "user.message" "2026-10-20T00:00:00Z") "end_turn" [:returned "i1" nil true]]
               [(event "u" "user.message") "end_turn" [:returned "i1" nil true]]
               [(queued "user.interrupt" nil) "end_turn" [:returned "i1" nil true]]]]
        (is (= expected (outcome [(running "r") ev (idle "i1" reason)] [(running "r2") (idle "x" "end_turn")])) (pr-str ev)))
      (is (= terminated (first (outcome [(running "r") (queued "user.message" nil) (event "t" "session.status_terminated")] []))))))
  (testing "an interrupt, or an event that starts nothing, does not"
    (doseq [type ["user.interrupt" "span.model_request_end" "agent.message"]]
      (is (= [:returned "i1" nil true]
             (outcome [(running "r") (idle "i1" "end_turn") (event "u" type)] [(idle "x" "end_turn")]))
          type)))
  (testing "a terminated session does not wake up"
    (is (= [terminated "t" nil true]
           (outcome [(event "t" "session.status_terminated") (event "u" "user.message")] [])))))

(deftest message-does-not-resume-a-session-that-waits-for-answers ; ANT-85, R119
  (doseq [type   ["user.message" "user.define_outcome"]
          sent   [(event "u" type) (assoc (event "u" type) "processed_at" nil)]
          :let   [paused (idle "i1" "requires_action")
                  answer (event "a" "user.tool_confirmation")
                  live   [(running "r2") (idle "x" "end_turn")]]]
    (testing (pr-str sent)
      (testing "the idle is returned, which names the calls to answer"
        (doseq [history [[(running "r") paused sent] [(running "r") sent paused] [sent (running "r") paused sent sent]
                         [(running "r") paused sent (event "u0" "user.interrupt")]]]
          (is (= [:returned "i1" nil true] (outcome history live)) (pr-str (map #(get % "id") history)))))
      (testing "an answer after the idle is waited for, whatever else was sent"
        (doseq [history [[(running "r") paused sent answer] [(running "r") paused answer sent] [(running "r") sent paused answer]]]
          (is (= [:returned "x" nil false] (outcome history live)) (pr-str (map #(get % "id") history))))))))

(deftest turn-in-progress-brings-its-errors-to-the-stream
  (let [old [(error "old" "exhausted") (idle "i0" "end_turn")]]
    (doseq [start [[(event "u" "user.message")] [(event "u" "user.message") (running "r")] [(running "r")]]]
      (testing (pr-str start)
        (is (= [failed "x" "e1" false]
               (outcome (concat old start [(error "e1" "exhausted")]) [(idle "x" "retries_exhausted")])))
        (is (= [failed "x" "e2" false]
               (outcome (concat old start [(error "e1" "retrying")]) [(error "e2" "exhausted") (idle "x" "retries_exhausted")])))
        (is (= [failed "x" nil false]
               (outcome (concat old start) [(idle "x" "retries_exhausted")])) "not the error of the turn before")
        (is (= [session-error "e1" "e1" true]
               (outcome (concat old start [(error "e1" "terminal")]) [(idle "x" "end_turn")])))))))

;; ---------------------------------------------------------------------------
;; wait-for-idle-status on a clock of its own
;; ---------------------------------------------------------------------------

(defn- wait
  "wait-for-idle-status with limit ms. Request i (from 0) goes through
   (respond i req), which may :take ms of the clock; a request that takes
   longer than its :timeout-ms times out like the real transport. Returns
   {:result or :error, :requests, :elapsed ms}."
  [limit respond client-opts]
  (let [now      (atom 0)
        requests (atom [])
        http     (fn [req]
                   (let [reply (respond (dec (count (swap! requests conj req))) req)
                         took  (:take reply 0)
                         cut   (:timeout-ms req)]
                     (swap! now + (if cut (min took cut) took))
                     (when (and cut (> took cut)) (throw (java.net.http.HttpTimeoutException. "request timed out")))
                     (json-reply (:status reply 200) (:body reply))))
        client   (a/client (merge {:api-key "k" :http http} client-opts))
        result   (atom :none)
        e        (with-redefs [ma/nano-time (fn [] (* 1000000 @now)), ma/pause! #(swap! now + %)]
                   (binding [a/*sleep-fn* #(swap! now + (long (* 1000 %)))]
                     (thrown #(reset! result (ma/wait-for-idle-status client "s" limit)))))]
    {:result @result :error e :requests (count @requests) :elapsed @now}))

(def ^:private busy {:body {"status" "running"}})
(def ^:private done {:body {"status" "idle"}})

(deftest waiting-ends-at-its-limit-whatever-the-server-does
  (doseq [[what limit respond opts requests]
          [["never idle" 1000 (constantly busy) {} 4]
           ["a limit that is no multiple of the pause" 600 (constantly busy) {} 3]
           ["a limit of 0 still polls once" 0 (constantly busy) {} 1]
           ["a poll slower than the limit" 1000 (constantly (assoc busy :take 90000)) {} nil]
           ["the same without a client timeout" 1000 (constantly (assoc busy :take 90000)) {:timeout-ms nil} nil]
           ["a slow second poll" 1000 (fn [i _] (assoc busy :take (if (zero? i) 100 90000))) {} nil]
           ["a server that is down, then slow" 1000 (fn [i _] (if (zero? i) {:status 503 :body {}} (assoc busy :take 90000))) {} 2]]]
    (testing what
      (let [r (wait limit respond opts)]
        (is (nil? (:result r)))
        (is (nil? (:error r)))
        (is (<= (:elapsed r) (max 1 limit)) (pr-str (:elapsed r)))
        (when requests (is (= requests (:requests r))))))))

(deftest waiting-ends-with-the-idle-status-and-passes-errors-on
  (is (= {:result nil :error nil :requests 3 :elapsed 500} (wait 5000 (fn [i _] (if (= 2 i) done busy)) {})))
  (is (= {:result nil :error nil :requests 1 :elapsed 0} (wait 10000000000000 (constantly done) {})) "a very large limit")
  (let [r (wait 5000 (constantly {:status 404 :body {}}) {})]
    (is (= [:tools.agents.anthropic.error/not-found 1] [(err-type (:error r)) (:requests r)])))
  (let [r (wait 60000 (constantly {:status 500 :body {}}) {:max-retries 1})]
    (is (= [:tools.agents.anthropic.error/internal-server 2] [(err-type (:error r)) (:requests r)]))))

(deftest errors-of-the-server-reach-the-caller-whatever-the-limit ; C10, R87
  (doseq [[what limit reply opts [type requests]]
          [["a limit of 0, an answer after 20 ms" 0 {:status 404 :body {} :take 20} {} [:not-found 1]]
           ["a limit below 0" -5 {:status 404 :body {} :take 20} {} [:not-found 1]]
           ["a limit of 0, no time for a retry" 0 {:status 503 :body {}} {} [:internal-server 1]]
           ["a limit that ends the retries" 1000 {:status 503 :body {}} {:max-retries 50} [:internal-server nil]]
           ["a limit of 0, the client's own timeout" 0 (assoc busy :take 90000) {:timeout-ms 700} [:api-connection 1]]]]
    (testing what
      (let [r (wait limit (constantly reply) opts)]
        (is (= (keyword "tools.agents.anthropic.error" (name type)) (err-type (:error r))))
        (when requests (is (= requests (:requests r))))
        (is (<= (:elapsed r) (max 700 limit)))))))

(deftest polls-every-250-ms-for-5-s-by-default ; ANT-89
  (let [now    (atom 0)
        pauses (atom [])
        client (a/client {:api-key "k" :http (constantly (json-reply (:body busy)))})]
    (with-redefs [ma/nano-time (fn [] (* 1000000 @now)), ma/pause! #(do (swap! pauses conj %) (swap! now + %))]
      (is (nil? (ma/wait-for-idle-status client "s"))))
    (is (= (repeat 20 250) @pauses))))

;; ---------------------------------------------------------------------------
;; A cursor that comes back
;; ---------------------------------------------------------------------------

(deftest list-all-stops-when-a-cursor-repeats
  (doseq [[what list-all page]
          [["has_more, last_id" a/models-list-all (fn [id] {"data" [{"id" id}] "has_more" true "last_id" id})]
           ["next_page" ma/sessions-list-all (fn [id] {"data" [{"id" id}] "next_page" id})]]
          [params ids served] [[nil ["a" "b" "a"] 3] [nil ["a" "a"] 2] [{(if (= what "next_page") "page" "after_id") "a"} ["a"] 1]
                               [{(if (= what "next_page") :page :after_id) "a"} ["b" "a"] 2]]]
    (testing (str what " " params ids)
      (let [answers (atom ids)
            [http requests] (recorder (fn [_] (let [id (first @answers)] (swap! answers next) (json-reply (page (or id "a"))))))
            items (atom 0)
            e (thrown #(run! (fn [_] (when (> (swap! items inc) 20) (throw (ex-info "endless" {}))))
                             (list-all (a/client {:api-key "k" :http http}) params)))]
        (is (= :tools.agents.anthropic.error/invalid-response (err-type e)))
        (is (= [served served] [@items (count @requests)]) "every item once, then the error")))))
