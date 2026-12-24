(ns tools.agents.anthropic.turns-test
  "Waiting for a turn and reconnecting to it when things go wrong: events in
   odd order, exceptions in :on-event, closed and used streams. Injected
   :http fn; nothing depends on time."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.support :refer [err-type json-reply recorder thrown]]
            [tools.agents.stream :as stream]))

(defn- event [id type] {"id" id "type" type})
(defn- idle
  ([id] (event id "session.status_idle"))
  ([id reason] (assoc (idle id) "stop_reason" {"type" reason})))
(defn- error [id status]
  (assoc (event id "session.error") "error" {"type" "x" "message" id "retry_status" {"type" status}}))

(defn- sse
  "A body that hands out one event per read and knows whether it was closed."
  ^java.io.InputStream [events]
  (java.io.BufferedInputStream.
   (java.io.SequenceInputStream.
    (java.util.Collections/enumeration
     (mapv #(java.io.ByteArrayInputStream. (.getBytes (str "data: " (a/write-json %) "\n\n") "UTF-8")) events)))))

(defn- closed? [^java.io.InputStream in] (instance? java.io.IOException (thrown #(.read in))))

(defn- session
  "[client body requests]: a client whose session streams events (body is the
   InputStream) and lists history, pages of events or replies."
  [events history]
  (let [body  (sse events)
        pages (atom (map-indexed (fn [i page]
                                   (if (map? page) page
                                       (json-reply {"data" page "next_page" (when (< (inc i) (count history)) (str "p" i))})))
                                 history))
        [http requests] (recorder (fn [{:keys [url]}]
                                    (if (str/includes? url "/events/stream")
                                      {:status 200 :headers {"content-type" "text/event-stream"} :body body}
                                      (let [page (first @pages)] (swap! pages next) page))))]
    [(a/client {:api-key "k" :http http :base-url "https://x.example" :max-retries 0}) body requests]))

(deftest idle-without-a-stop-reason-is-returned ; ANT-78
  (doseq [opts [nil {:stop-reasons #{"end_turn"}}]
          ev   [(idle "i") (assoc (idle "i") "stop_reason" nil)]]
    (is (= ev (ma/await-idle [(event "t" "session.thread_status_idle") (event "r" "session.status_running") ev (idle "x" "end_turn")]
                             opts)))))

(deftest termination-carries-the-last-error-of-the-turn ; ANT-78
  (doseq [end      ["session.status_terminated" "session.deleted"]
          [before message] {[] nil, [(error "e1" "retrying")] "e1", [(error "e1" "retrying") (error "e2" "exhausted")] "e2"}]
    (let [e (thrown #(ma/await-idle (conj before (event "t" end))))]
      (is (= {:type :tools.agents.anthropic/session-terminated :status nil :body nil :event (event "t" end)}
             (dissoc (ex-data e) :error)))
      (is (= message (get-in (ex-data e) [:error "message"]))))))

(deftest a-stream-closed-while-waiting-is-truncated ; ANT-80
  (let [[client body] (session [(event "a" "agent.message") (event "b" "agent.message") (idle "i" "end_turn")] nil)
        s (ma/sessions-events-stream client "s")
        e (thrown #(ma/await-idle s {:on-event (fn [_] (deref (future (stream/close! s)) 5000 nil))}))]
    (is (= [:tools.agents.anthropic/stream-truncated :cancelled] ((juxt :type :outcome) (ex-data e))))
    (is (closed? body))))

(deftest an-exception-in-on-event-passes-and-closes-the-stream ; ANT-81
  (let [[client body] (session [(event "a" "agent.message") (idle "i" "end_turn")] nil)
        seen (atom [])
        e    (thrown #(ma/await-idle (ma/sessions-events-stream client "s")
                                     {:on-event (fn [ev] (swap! seen conj (get ev "id")) (throw (ex-info "mine" {:type ::mine})))}))]
    (is (= [::mine ["a"]] [(err-type e) @seen]))
    (is (closed? body))))

(deftest each-event-is-seen-once-over-history-and-stream ; ANT-82
  (let [preview  {"type" "event_start" "event" {"id" "n2" "type" "agent.message"}}
        no-id    {"type" "agent.message" "content" []}
        [client _ requests]
        (session [(event "n1" "agent.message") (event "h2" "agent.message") no-id (event "h1" "user.message") preview
                  (event "n2" "agent.message") (event "n1" "agent.message") no-id (event "h3" "agent.message") (idle "i" "end_turn")]
                 [[(event "h1" "user.message") (event "h2" "agent.message")] [(event "h3" "agent.message") (event "h4" "agent.message")]])
        {:keys [history stream]} (ma/resume-stream client "s")]
    (is (= ["h1" "h2" "h3" "h4"] (map #(get % "id") history)))
    (is (= [(event "n1" "agent.message") no-id preview (event "n2" "agent.message") no-id (idle "i" "end_turn")]
           (into [] stream)))
    (is (= ["events/stream" "events" "events"] (map #(re-find #"events.*$" (:url %)) @requests)) "the stream is opened first")))

(deftest failing-page-of-the-history-closes-the-stream ; ANT-84
  (doseq [history [[(json-reply 404 {})] [[(event "h1" "user.message")] (json-reply 404 {})]]]
    (let [[client body requests] (session [(idle "i" "end_turn")] history)]
      (is (= :tools.agents.anthropic.error/not-found (err-type (thrown #(ma/resume-stream client "s")))))
      (is (= (inc (count history)) (count @requests)))
      (is (closed? body)))))

(deftest resumed-stream-is-a-stream-like-any-other ; ANT-84
  (testing "early termination closes it, a second reduce is refused"
    (let [[client body] (session [(event "n1" "agent.message") (event "n2" "agent.message") (idle "i" "end_turn")] [[]])
          {:keys [stream]} (ma/resume-stream client "s")]
      (is (= [(event "n1" "agent.message")] (into [] (take 1) stream)))
      (is (closed? body))
      (is (= :tools.agents.stream/consumed (err-type (thrown #(into [] stream)))))))
  (testing "close! before any reduce"
    (let [[client body] (session [(idle "i" "end_turn")] [[]])
          {:keys [stream]} (ma/resume-stream client "s")]
      (stream/close! stream)
      (is (closed? body))
      (is (= [[] :cancelled] [(into [] stream) (stream/outcome stream)]))))
  (testing "read to its end"
    (let [[client] (session [(event "n1" "agent.message")] [[]])
          {:keys [stream]} (ma/resume-stream client "s")]
      (is (= 1 (count (into [] stream))))
      (is (= :eof (stream/outcome stream))))))
