(ns tools.agents.anthropic.resume-test
  "await-resumed over every way a history can end, and the limits of polling
   and paging. No sockets; polling runs on a clock of its own."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.support :refer [thrown]]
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

(deftest user-event-after-the-last-idle-means-waiting
  (doseq [type  ["user.message" "user.custom_tool_result" "user.tool_result" "user.tool_confirmation"]
          after [[(event "u" type)] [(event "u0" "user.interrupt") (event "u" type)]
                 [(event "u" type) (event "u0" "user.interrupt")] [(event "o" "agent.message") (event "u" type)]]]
    (is (= [:returned "x" nil false]
           (outcome (into [(running "r") (idle "i1" "requires_action")] after) [(running "r2") (idle "x" "end_turn")]))
        (pr-str after)))
  (testing "an interrupt, or an event that starts nothing, does not"
    (doseq [type ["user.interrupt" "span.model_request_end" "agent.message"]]
      (is (= [:returned "i1" nil true]
             (outcome [(running "r") (idle "i1" "end_turn") (event "u" type)] [(idle "x" "end_turn")]))
          type)))
  (testing "a terminated session does not wake up"
    (is (= [terminated "t" nil true]
           (outcome [(event "t" "session.status_terminated") (event "u" "user.message")] [])))))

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
