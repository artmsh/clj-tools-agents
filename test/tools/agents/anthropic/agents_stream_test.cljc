(ns tools.agents.anthropic.agents-stream-test
  "tools.agents.anthropic.agents streaming against the shared mock server:
   sessions-events-stream, await-idle (every stop_reason, session errors,
   truncation), the requires_action round trip with two blocking calls, and
   resume-stream's reconnect that drops events already in the history.
   Identical assertions on both runtimes; no live calls."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.json :as json]
            [tools.agents.stream :as stream]
            [tools.agents.test-support :refer [start-server! start-abort-server!]]))

(def ^:private sse-headers {"content-type" "text/event-stream"})

(defn- frame
  "One SSE frame for event map ev; with-name? adds an `event:` line."
  ([ev] (frame ev false))
  ([ev with-name?]
   (str (when with-name? (str "event: " (get ev "type") "\n"))
        "data: " (json/write-json ev) "\n\n")))

(defn- sse-body [events] (fn [send!] (send! (str/join (map frame events)))))

(defn- idle [id stop-reason & {:as more}]
  {"type" "session.status_idle" "id" id "processed_at" "2026-10-20T00:00:00Z"
   "stop_reason" (merge {"type" stop-reason} more)})

(defn- with-mock
  ([handler f] (with-mock {} handler f))
  ([client-opts handler f]
   (let [captured (atom [])
         {:keys [port stop!]} (start-server! 0 "/v1" (fn [req] (swap! captured conj req) (handler req)))]
     (try
       (f (a/client (merge {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0}
                           client-opts))
          captured)
       (finally (stop!))))))

(defn- query-pairs [q]
  (vec (for [kv (when (seq q) (str/split q #"&"))]
         (mapv #(java.net.URLDecoder/decode ^String % "UTF-8") (str/split kv #"=" 2)))))

(defn- ex-of [thunk] (try (thunk) nil (catch Exception e e)))

(defn- stream-path? [req] (str/ends-with? (:path req) "/events/stream"))

;; ---------------------------------------------------------------------------
;; sessions-events-stream
;; ---------------------------------------------------------------------------

(deftest stream-gets-the-documented-url-and-decodes-events
  (with-mock
    (fn [_] {:status 200 :headers sse-headers
             :body (fn [send!]
                     (send! (frame {"type" "session.status_running" "id" "sevt_1"} true))
                     (send! "data: \n\n")   ; keep-alive
                     (send! (frame {"type" "agent.message" "id" "sevt_2"
                                    "content" [{"type" "text" "text" "hi"}]}))
                     (send! (frame (idle "sevt_3" "end_turn") true)))})
    (fn [client captured]
      (let [s   (ma/sessions-events-stream client "sesn_1" {"event_deltas" ["agent.message"]})
            evs (into [] s)
            req (first @captured)]
        (is (= "GET" (:method req)))
        (is (= "/v1/sessions/sesn_1/events/stream" (:path req)))
        (is (= #{["event_deltas[]" "agent.message"] ["beta" "true"]} (set (query-pairs (:query req)))))
        (is (= "text/event-stream" (get-in req [:headers "accept"])))
        (is (= "managed-agents-2026-04-01" (get-in req [:headers "anthropic-beta"])))
        (is (= ["session.status_running" "agent.message" "session.status_idle"] (mapv #(get % "type") evs))
            "the keep-alive frame is dropped")
        (is (= "session.status_running" (:tools.agents.sse/event (meta (first evs)))))
        (is (= "message" (:tools.agents.sse/event (meta (second evs)))) "the SSE default name")
        (is (= :eof (stream/outcome s)))
        (is (= :tools.agents.stream/consumed (:type (ex-data (ex-of #(into [] s))))))))))

(deftest stream-open-errors-are-typed-and-retried-by-request!
  (testing "404 is typed, not retried"
    (with-mock {:max-retries 2}
      (fn [_] {:status 404 :body "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"no session\"}}"})
      (fn [client captured]
        (let [e (ex-of #(ma/sessions-events-stream client "sesn_x"))]
          (is (= :tools.agents.anthropic.error/not-found (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/sessions-events-stream: HTTP 404"))
          (is (str/includes? (ex-message e) "no session"))
          (is (= 1 (count @captured)))))))
  (testing "a 529 then a 200: retried before the first byte"
    (let [n (atom 0)]
      (binding [a/*sleep-fn* (fn [_])]
        (with-mock {:max-retries 1}
          (fn [_] (if (= 1 (swap! n inc))
                    {:status 529 :body "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}"}
                    {:status 200 :headers sse-headers :body (sse-body [(idle "sevt_1" "end_turn")])}))
          (fn [client captured]
            (is (= "sevt_1" (get (ma/await-idle (ma/sessions-events-stream client "sesn_1")) "id")))
            (is (= 2 (count @captured)))))))))

(deftest stream-error-frame-throws-typed
  (with-mock
    (fn [_] {:status 200 :headers sse-headers
             :body (fn [send!]
                     (send! (frame {"type" "session.status_running" "id" "sevt_1"}))
                     (send! "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}\n\n"))})
    (fn [client _]
      (let [seen (atom [])
            e    (ex-of #(ma/await-idle (ma/sessions-events-stream client "sesn_1")
                                        {:on-event (fn [ev] (swap! seen conj (get ev "type")))}))]
        (is (= :tools.agents.anthropic.error/overloaded (:type (ex-data e))))
        (is (= {"type" "overloaded_error" "message" "Overloaded"} (:error (ex-data e))))
        (is (= ["session.status_running"] @seen) "events before the error reached the caller")))))

(deftest stream-cut-mid-body-is-api-connection
  (let [{:keys [port stop!]} (start-abort-server! 0 {:headers sse-headers :chunks [(frame {"type" "session.status_running" "id" "sevt_1"})]})]
    (try
      (let [client (a/client {:api-key "k" :base-url (str "http://127.0.0.1:" port) :max-retries 0})
            e      (ex-of #(ma/await-idle (ma/sessions-events-stream client "sesn_1")))]
        (is (= :tools.agents.anthropic.error/api-connection (:type (ex-data e)))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; Cookbook printing helper
;; ---------------------------------------------------------------------------

(deftest cookbook-stream-prints-until-end-turn-then-waits-for-idle-status
  (let [polls (atom 0) opened (atom nil) open-stream ma/sessions-events-stream]
    (with-mock
      (fn [req]
        (if (stream-path? req)
          {:status 200 :headers sse-headers
           :body (sse-body [{"type" "agent.message"
                            "content" [{"type" "text" "text" "Hello"} {"type" "image"}
                                       {"type" "text" "text" " world"}]}
                            (idle "a" "requires_action")
                            {"type" "agent.tool_use" "name" "github"}
                            {"type" "agent.mcp_tool_use" "name" "ignored"}
                            {"type" "session.thread_status_idle" "stop_reason" {"type" "end_turn"}}
                            (idle "b" "budget_reached")
                            {"type" "session.error" "error" {"retry_status" {"type" "terminal"}}}
                            {"type" "agent.message" "content" [{"type" "text" "text" "Done."}]}
                            (idle "c" "end_turn")
                            {"type" "agent.message" "content" [{"type" "text" "text" "not printed"}]}])}
          {:status 200 :body (a/write-json {"status" (if (= 1 (swap! polls inc)) "running" "idle")})}))
      (fn [client captured]
        (let [result (atom ::unset)
              output (with-out-str
                       (with-redefs [ma/sessions-events-stream (fn [c sid]
                                                                (let [s (open-stream c sid nil)]
                                                                  (reset! opened s) s))]
                         (reset! result (ma/stream-until-end-turn client "sesn_1"))))]
          (is (= "Hello world\n[github]\nDone." output))
          (is (nil? @result))
          (is (= :reduced (stream/outcome @opened)))
          (is (= 2 @polls) "waits past the SSE/retrieve status race")
          (is (= ["/v1/sessions/sesn_1/events/stream" "/v1/sessions/sesn_1" "/v1/sessions/sesn_1"]
                 (mapv :path @captured)))
          (is (every? #(= "GET" (:method %)) @captured)))))))

(deftest cookbook-stream-returns-on-termination-without-polling
  (with-mock
    (fn [_] {:status 200 :headers sse-headers
             :body (sse-body [{"type" "agent.message" "content" [{"type" "text" "text" "Bye"}]}
                              {"type" "session.status_terminated"}
                              {"type" "agent.message" "content" [{"type" "text" "text" "not printed"}]}])})
    (fn [client captured]
      (let [result (atom ::unset)
            output (with-out-str (reset! result (ma/stream-until-end-turn client "sesn_1")))]
        (is (= "Bye" output))
        (is (nil? @result))
        (is (= 1 (count @captured)))))))

(deftest cookbook-stream-eof-also-polls-as-the-python-helper-does
  (with-mock
    (fn [req]
      (if (stream-path? req)
        {:status 200 :headers sse-headers
         :body (sse-body [{"type" "agent.message" "content" [{"type" "text" "text" "partial"}]}])}
        {:status 200 :body "{\"status\":\"idle\"}"}))
    (fn [client captured]
      (is (= "partial" (with-out-str (is (nil? (ma/stream-until-end-turn client "sesn_1"))))))
      (is (= 2 (count @captured))))))

(deftest cookbook-idle-status-deadline-expires-without-throwing
  (with-mock (fn [_] {:status 200 :body "{\"status\":\"running\"}"})
    (fn [client _]
      ;; One poll is made even then (R51): resume-test counts them on a clock of its own.
      (is (nil? (ma/wait-for-idle-status client "sesn_1" 0))))))

(deftest cookbook-stream-propagates-stream-and-poll-errors
  (doseq [[phase expected requests] [[:stream :tools.agents.anthropic.error/overloaded 1]
                                     [:poll :tools.agents.anthropic.error/not-found 2]]]
    (with-mock
      (fn [req]
        (if (stream-path? req)
          {:status 200 :headers sse-headers
           :body (if (= phase :stream)
                   "event: error\ndata: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"busy\"}}\n\n"
                   (sse-body [(idle "a" "end_turn")]))}
          {:status 404 :body "{}"}))
      (fn [client captured]
        (let [e (ex-of #(ma/stream-until-end-turn client "sesn_1"))]
          (is (= expected (:type (ex-data e))))
          (is (= requests (count @captured))))))))

;; ---------------------------------------------------------------------------
;; await-idle: stop reasons and session errors
;; ---------------------------------------------------------------------------

(deftest await-idle-returns-end-turn-and-stops-reading
  (with-mock
    (fn [_] {:status 200 :headers sse-headers
             :body (sse-body [{"type" "session.status_running" "id" "sevt_1"}
                              {"type" "session.thread_status_idle" "id" "sevt_2" "stop_reason" {"type" "end_turn"}}
                              (idle "sevt_3" "end_turn")
                              {"type" "agent.message" "id" "sevt_4"}])})
    (fn [client _]
      (let [s    (ma/sessions-events-stream client "sesn_1")
            seen (atom [])
            ev   (ma/await-idle s {:on-event #(swap! seen conj (get % "id"))})]
        (is (= "sevt_3" (get ev "id")) "a thread idle does not end the wait")
        (is (= "end_turn" (ma/stop-reason ev)))
        (is (= ["sevt_1" "sevt_2" "sevt_3"] @seen))
        (is (= :reduced (stream/outcome s)))))))

(deftest requires-action-with-two-blocking-ids-round-trip
  ;; First stream: a custom tool call and a tool call that needs confirming,
  ;; then idle requires_action naming both. The caller opens the second
  ;; stream BEFORE answering (the session resumes on the last answer), then
  ;; answers both, and the turn finishes on that stream.
  (let [streams (atom 0)]
    (with-mock
      (fn [req]
        (cond
          (stream-path? req)
          {:status 200 :headers sse-headers
           :body (sse-body (if (= 1 (swap! streams inc))
                             [{"type" "agent.custom_tool_use" "id" "sevt_a" "name" "lookup" "input" {"q" 1}}
                              {"type" "agent.tool_use" "id" "sevt_b" "name" "bash" "evaluated_permission" "ask"}
                              (idle "sevt_c" "requires_action" "event_ids" ["sevt_a" "sevt_b"])]
                             [{"type" "session.status_running" "id" "sevt_d"}
                              {"type" "agent.message" "id" "sevt_e" "content" [{"type" "text" "text" "done"}]}
                              (idle "sevt_f" "end_turn")]))}
          :else {:status 200 :body "{\"data\":[]}"}))
      (fn [client captured]
        (let [ev  (ma/await-idle (ma/sessions-events-stream client "sesn_1"))
              ids (ma/blocking-event-ids ev)]
          (is (= "requires_action" (ma/stop-reason ev)))
          (is (= ["sevt_a" "sevt_b"] ids))
          (let [s2 (ma/sessions-events-stream client "sesn_1")]
            (ma/send-custom-tool-result client "sesn_1" {:custom-tool-use-id "sevt_a" :content "42"})
            (ma/confirm-tool client "sesn_1" {:tool-use-id "sevt_b"})
            (is (= "end_turn" (ma/stop-reason (ma/await-idle s2)))))
          (is (= ["GET" "GET" "POST" "POST"] (mapv :method @captured))
              "second stream opened before the answers")
          (let [posts (filterv #(= "POST" (:method %)) @captured)]
            (is (= [[{"type" "user.custom_tool_result" "custom_tool_use_id" "sevt_a"
                      "content" [{"type" "text" "text" "42"}]}]
                    [{"type" "user.tool_confirmation" "tool_use_id" "sevt_b" "result" "allow"}]]
                   (mapv #(get (a/read-json (:body %)) "events") posts)))))))))

(deftest stop-reasons-end-turn-only-answers-from-on-event
  (let [events [{"type" "agent.custom_tool_use" "id" "sevt_a"}
                {"type" "agent.custom_tool_use" "id" "sevt_b"}
                (idle "sevt_c" "requires_action" "event_ids" ["sevt_a" "sevt_b"])
                (idle "sevt_d" "end_turn")]
        answered (atom [])]
    (is (= "sevt_d" (get (ma/await-idle events {:stop-reasons #{"end_turn"}
                                                :on-event #(when (= "agent.custom_tool_use" (get % "type"))
                                                             (swap! answered conj (get % "id")))})
                         "id")))
    (is (= ["sevt_a" "sevt_b"] @answered))))

(deftest failing-stop-reasons-throw-typed
  (let [overload {"type" "model_overloaded_error" "message" "Overloaded"
                  "retry_status" {"type" "exhausted"}}]
    (testing "retries_exhausted -> turn-failed carrying the last session.error"
      (let [evs [{"type" "session.error" "id" "e1" "error" (assoc overload "retry_status" {"type" "retrying"})}
                 {"type" "session.status_rescheduled" "id" "e2"}
                 {"type" "session.error" "id" "e3" "error" overload}
                 (idle "e4" "retries_exhausted")]
            d   (ex-data (ex-of #(ma/await-idle evs)))]
        (is (= :tools.agents.anthropic/turn-failed (:type d)))
        (is (= "retries_exhausted" (:stop-reason d)))
        (is (= overload (:error d)))
        (is (= "e4" (get (:event d) "id")))
        (is (= [nil nil] [(:status d) (:body d)]))))
    (testing "budget_reached"
      (let [d (ex-data (ex-of #(ma/await-idle [(idle "e1" "budget_reached")])))]
        (is (= :tools.agents.anthropic/budget-reached (:type d)))
        (is (= "budget_reached" (:stop-reason d)))))
    (testing "refusal"
      (let [details {"type" "refusal" "category" "cyber" "explanation" nil}
            d (ex-data (ex-of #(ma/await-idle [(assoc (idle "e1" "refusal") "stop_details" details)])))]
        (is (= :tools.agents.anthropic/turn-refused (:type d)))
        (is (= details (:stop-details d)))))
    (testing "terminal session.error -> session-error at once"
      (let [err (assoc overload "type" "unknown_error" "retry_status" {"type" "terminal"})
            d   (ex-data (ex-of #(ma/await-idle [{"type" "session.error" "id" "e1" "error" err}
                                                 {"type" "session.status_terminated" "id" "e2"}])))]
        (is (= :tools.agents.anthropic/session-error (:type d)))
        (is (= err (:error d)))
        (is (= "e1" (get (:event d) "id")))))
    (testing "status_terminated / deleted -> session-terminated"
      (doseq [t ["session.status_terminated" "session.deleted"]]
        (let [d (ex-data (ex-of #(ma/await-idle [{"type" t "id" "e1"}])))]
          (is (= :tools.agents.anthropic/session-terminated (:type d)))
          (is (nil? (:error d))))))))

(deftest retrying-errors-and-unknown-stop-reasons-do-not-throw
  (is (= "e2" (get (ma/await-idle [{"type" "session.error" "id" "e1"
                                     "error" {"type" "model_rate_limited_error" "retry_status" {"type" "retrying"}}}
                                    (idle "e2" "end_turn")])
                   "id")))
  (is (= "something_new" (ma/stop-reason (ma/await-idle [(idle "e1" "something_new")])))))

(deftest truncation-throws-stream-truncated-with-outcome
  (testing "collection"
    (let [d (ex-data (ex-of #(ma/await-idle [{"type" "session.status_running" "id" "e1"}])))]
      (is (= :tools.agents.anthropic/stream-truncated (:type d)))
      (is (nil? (:outcome d)))))
  (testing "stream that ends without an idle"
    (with-mock
      (fn [_] {:status 200 :headers sse-headers :body (sse-body [{"type" "session.status_running" "id" "e1"}])})
      (fn [client _]
        (let [d (ex-data (ex-of #(ma/await-idle (ma/sessions-events-stream client "sesn_1"))))]
          (is (= :tools.agents.anthropic/stream-truncated (:type d)))
          (is (= :eof (:outcome d))))))))

(deftest blocking-event-ids-is-empty-off-requires-action
  (is (= [] (ma/blocking-event-ids (idle "e1" "end_turn"))))
  (is (= [] (ma/blocking-event-ids nil))))

;; ---------------------------------------------------------------------------
;; resume-stream
;; ---------------------------------------------------------------------------

(def ^:private history-page-1
  "{\"data\":[{\"type\":\"user.message\",\"id\":\"e1\"},{\"type\":\"session.status_running\",\"id\":\"e2\"}],\"next_page\":\"p2\"}")
(def ^:private history-page-2
  "{\"data\":[{\"type\":\"agent.message\",\"id\":\"e3\"}],\"next_page\":null}")

(deftest resume-stream-drops-duplicates-and-keeps-previews
  (with-mock
    (fn [req]
      (cond
        (stream-path? req)
        {:status 200 :headers sse-headers
         :body (sse-body [{"type" "session.status_running" "id" "e2"}   ; in history
                          {"type" "agent.message" "id" "e3"}            ; in history
                          {"type" "event_start" "id" "e4" "event" {"type" "agent.message"}}
                          {"type" "event_delta" "event_id" "e4" "id" "e4"}
                          {"type" "agent.message" "id" "e4"}
                          {"type" "agent.message" "id" "e4"}            ; repeat on the stream
                          {"type" "span.model_request_end"}             ; no id
                          (idle "e5" "end_turn")])}
        (some #(= ["page" "p2"] %) (query-pairs (:query req)))
        {:status 200 :body history-page-2}
        :else {:status 200 :body history-page-1}))
    (fn [client captured]
      (let [{:keys [history stream]} (ma/resume-stream client "sesn_1" {:params {"event_deltas" ["agent.message"]}})]
        (is (= ["e1" "e2" "e3"] (mapv #(get % "id") history)) "both history pages")
        (is (= [["/v1/sessions/sesn_1/events/stream" "GET"]
                ["/v1/sessions/sesn_1/events" "GET"]
                ["/v1/sessions/sesn_1/events" "GET"]]
               (mapv (juxt :path :method) @captured))
            "stream opened before the history is listed")
        (is (nil? (ma/current-idle history)) "session was running")
        (let [tail (into [] stream)]
          (is (= [["event_start" "e4"] ["event_delta" "e4"] ["agent.message" "e4"]
                  ["span.model_request_end" nil] ["session.status_idle" "e5"]]
                 (mapv (juxt #(get % "type") #(get % "id")) tail)))
          (is (= :eof (stream/outcome stream))))))))

(deftest resume-stream-feeds-await-idle-and-finds-a-paused-idle
  (with-mock
    (fn [req]
      (if (stream-path? req)
        {:status 200 :headers sse-headers
         :body (sse-body [(idle "e3" "requires_action" "event_ids" ["e2"])])}
        {:status 200 :body (str "{\"data\":[{\"type\":\"agent.custom_tool_use\",\"id\":\"e2\"},"
                                (json/write-json (idle "e3" "requires_action" "event_ids" ["e2"])) "]}")}))
    (fn [client _]
      (testing "the stream's copy of that idle is a duplicate, so the tail alone ends without one"
        (let [{:keys [history stream]} (ma/resume-stream client "sesn_1")]
          (is (= ["e2"] (ma/blocking-event-ids (ma/current-idle history))) "the pending calls come from the history")
          (is (= :tools.agents.anthropic/stream-truncated (:type (ex-data (ex-of #(ma/await-idle stream))))))
          (is (= :eof (stream/outcome stream)))))
      (testing "await-resumed settles from the history and closes the stream"
        (let [{:keys [stream] :as r} (ma/resume-stream client "sesn_1")
              seen (atom [])
              ev   (ma/await-resumed r {:on-event #(swap! seen conj (get % "id"))})]
          (is (= ["e2"] (ma/blocking-event-ids ev)))
          (is (= ["e2" "e3"] @seen))
          (is (= :cancelled (stream/outcome (do (run! identity stream) stream))) "closed, never read"))))))

(defn- resumed [history live]
  {:history history :stream live})

(deftest await-resumed-applies-the-stop-reason-table-to-the-history
  (testing "a retries_exhausted idle in the history throws turn-failed with the error before it"
    (let [err {"type" "model_overloaded_error" "message" "Overloaded" "retry_status" {"type" "exhausted"}}
          d   (ex-data (ex-of #(ma/await-resumed
                                (resumed [{"type" "session.status_idle" "id" "e0" "stop_reason" {"type" "end_turn"}}
                                          {"type" "session.status_running" "id" "e1"}
                                          {"type" "session.error" "id" "e2" "error" err}
                                          (idle "e3" "retries_exhausted")
                                          {"type" "span.model_request_end" "id" "e4"}]
                                         [(idle "x" "end_turn")]))))]
      (is (= :tools.agents.anthropic/turn-failed (:type d)))
      (is (= err (:error d)))
      (is (= "e3" (get (:event d) "id")))))
  (testing "a terminated session throws session-terminated instead of waiting"
    (let [d (ex-data (ex-of #(ma/await-resumed
                              (resumed [{"type" "session.status_running" "id" "e1"}
                                        {"type" "session.status_terminated" "id" "e2"}]
                                       []))))]
      (is (= :tools.agents.anthropic/session-terminated (:type d)))
      (is (= "e2" (get (:event d) "id")))))
  (testing "budget_reached in the history throws"
    (is (= :tools.agents.anthropic/budget-reached
           (:type (ex-data (ex-of #(ma/await-resumed (resumed [(idle "e1" "budget_reached")] []))))))))
  (testing "an end_turn idle in the history is returned"
    (is (= "e2" (get (ma/await-resumed (resumed [{"type" "session.status_running" "id" "e1"} (idle "e2" "end_turn")]
                                                [(idle "x" "end_turn")]))
                     "id"))))
  (testing "a running session waits on the stream"
    (is (= "x" (get (ma/await-resumed (resumed [(idle "e1" "end_turn") {"type" "session.status_running" "id" "e2"}]
                                               [{"type" "agent.message" "id" "y"} (idle "x" "end_turn")]))
                    "id")))))

(deftest resume-stream-closes-the-stream-when-listing-fails
  (let [gone (promise)]
    (with-mock
      (fn [req]
        (if (stream-path? req)
          {:status 200 :headers sse-headers
           :body (fn [send!]
                   ;; keep writing until the client hangs up
                   (loop [i 0]
                     (if (and (< i 400) (send! ": ping\n\n"))
                       (do (Thread/sleep 25) (recur (inc i)))
                       (deliver gone (pos? i)))))}
          {:status 500 :body "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"boom\"}}"}))
      (fn [client _]
        (let [e (ex-of #(ma/resume-stream client "sesn_1"))]
          (is (= :tools.agents.anthropic.error/internal-server (:type (ex-data e))))
          (is (true? (deref gone 10000 :timeout)) "the opened stream was closed"))))))

(deftest current-idle-is-the-last-status-event-when-idle
  (is (= "e3" (get (ma/current-idle [{"type" "session.status_running" "id" "e1"}
                                     {"type" "agent.message" "id" "e2"}
                                     (idle "e3" "end_turn")
                                     {"type" "span.model_request_end" "id" "e4"}])
                   "id")))
  (is (nil? (ma/current-idle [(idle "e1" "end_turn") {"type" "session.status_running" "id" "e2"}])))
  (is (nil? (ma/current-idle []))))
