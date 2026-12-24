(ns tools.agents.openai.agents.live-test
  "Mock-server / transport-level coverage for tools.agents.openai.agents. The
   mock server itself is tools.agents.test-support, shared with the
   anthropic/gemini/openai suites. Everything here is identical handler logic
   and identical assertions on both runtimes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.sse :as sse]
            [tools.agents.stream :as stream]
            [examples.openai.agents-sandbox-task :as ex-task]
            [examples.openai.agents-self-hosted :as ex-self-hosted]
            [tools.agents.temp-files :refer [temp-file]]
            [tools.agents.test-support :refer [closed-port start-server! start-abort-server! rotating-token-cache skipped-live-test]]))

(defn- base-url [port] (str "http://127.0.0.1:" port "/v1"))

(defn- parse-query
  "Raw \"k=v&k2=v2\" query string -> {k v} map, order-independent — both
   this repo's own query-string builder (`tools.agents.http/encode-params`) iterate a
   Clojure map in unspecified order, so tests compare parsed params rather
   than an exact query string."
  [query]
  (into {} (map #(str/split % #"=" 2) (str/split (or query "") #"&"))))

(defn- canned-session
  ([id status] (canned-session id status nil))
  ([id status environment]
   (str "{\"id\":\"" id "\",\"object\":\"agent.session\",\"status\":\"" status "\""
        (when environment (str ",\"environment\":" environment))
        "}")))

(defn- canned-items [assistant-text]
  (str "{\"object\":\"list\",\"data\":[{\"type\":\"message\",\"role\":\"assistant\","
       "\"content\":[{\"type\":\"output_text\",\"text\":\"" assistant-text "\"}]}],"
       "\"has_more\":false}"))

(def ^:private credit-error
  "{\"code\":\"credit_balance_exhausted\",\"message\":\"You have no credits remaining.\"}")

(defn- canned-turn [id status error-json]
  (str "{\"id\":\"" id "\",\"object\":\"agent.session.turn\",\"session_id\":\"sess_1\","
       "\"subagent_id\":null,\"status\":\"" status "\",\"error\":" (or error-json "null") "}"))

(defn- canned-turns [turn-jsons]
  (str "{\"object\":\"list\",\"data\":[" (str/join "," turn-jsons) "],\"has_more\":false}"))

;; ---------------------------------------------------------------------------
;; sessions-create
;; ---------------------------------------------------------------------------

(deftest sessions-create-posts-with-required-headers-and-body
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-session "sess_1" "in_progress")}))]
    (try
      (let [client  (oai/client {:api-key "test-key" :base-url (base-url port)})
            session (agents/sessions-create client
                      {"agent" {"model" "gpt-6-astra" "instructions" "Write clean code."}
                       "environment" {"type" "openai_hosted"}
                       "input" "hi"})]
        (is (= "sess_1" (get session "id")))
        (let [req @captured]
          (is (= "POST" (:method req)))
          (is (= "/v1/agents/sessions" (:path req)))
          (is (= "Bearer test-key" (get (:headers req) "authorization")))
          (is (= "agents=v1" (get (:headers req) "openai-beta")))
          (is (= "application/json" (get (:headers req) "content-type")))
          (is (str/includes? (:body req) "\"model\":\"gpt-6-astra\""))
          (is (str/includes? (:body req) "\"type\":\"openai_hosted\""))
          (is (str/includes? (:body req) "\"input\":\"hi\""))
          (is (not (str/includes? (:body req) "test-key")))))
      (finally (stop!)))))

(deftest sessions-create-org-and-project-headers-forwarded
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-session "sess_1" "idle")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :organization "org-abc" :project "proj-xyz"})]
        (agents/sessions-create client {"environment" {"type" "none"} "input" "hi"})
        (is (= "org-abc" (get (:headers @captured) "openai-organization")))
        (is (= "proj-xyz" (get (:headers @captured) "openai-project"))))
      (finally (stop!)))))

(deftest sessions-create-rejects-stream-true-before-any-network-activity
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1")})
        e (try (agents/sessions-create client {"environment" {"type" "none"} "input" "hi" "stream" true})
               nil (catch Exception e e))]
    (is (some? e))
    (is (= :tools.agents.openai/streaming-unsupported (:type (ex-data e))))))

(deftest sessions-create-rejects-keyword-stream-key-too
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1")})
        e (try (agents/sessions-create client {:stream true}) nil (catch Exception e e))]
    (is (some? e))
    (is (= :tools.agents.openai/streaming-unsupported (:type (ex-data e))))))

;; ---------------------------------------------------------------------------
;; sessions-retrieve / sessions-list / sessions-delete
;; ---------------------------------------------------------------------------

(deftest sessions-retrieve-gets-by-id
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_42"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-session "sess_42" "idle")}))]
    (try
      (let [client  (oai/client {:api-key "k" :base-url (base-url port)})
            session (agents/sessions-retrieve client "sess_42")]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_42" (:path @captured)))
        (is (= "idle" (get session "status"))))
      (finally (stop!)))))

(deftest sessions-list-sends-query-params
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"object\":\"list\",\"data\":[],\"has_more\":false}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/sessions-list client {"limit" 20 "order" "desc"})
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions" (:path @captured)))
        (is (= {"limit" "20" "order" "desc"} (parse-query (:query @captured)))))
      (finally (stop!)))))

(deftest sessions-list-encodes-keyword-query-values-via-name-not-print-form
  ;; Regression: a keyword VALUE must encode the same way a keyword KEY does
  ;; (via `name`) — encoding it via `str` would send a literal leading colon
  ;; (":desc" -> "%3Adesc"), a garbage value OpenAI would receive silently.
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"object\":\"list\",\"data\":[],\"has_more\":false}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/sessions-list client {"limit" 20 "order" :desc})
        (is (= {"limit" "20" "order" "desc"} (parse-query (:query @captured)))))
      (finally (stop!)))))

(deftest sessions-list-with-no-params-sends-no-query-string
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"object\":\"list\",\"data\":[],\"has_more\":false}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/sessions-list client)
        (is (nil? (:query @captured))))
      (finally (stop!)))))

(deftest sessions-delete-sends-delete
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"id\":\"sess_1\",\"object\":\"agent.session.deleted\",\"deleted\":true}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (agents/sessions-delete client "sess_1")]
        (is (= "DELETE" (:method @captured)))
        (is (true? (get result "deleted"))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; saved agents: agents-create / -retrieve / -update / -list / -delete
;; Fixtures follow the API reference's example responses.
;; ---------------------------------------------------------------------------

(defn- canned-agent [id name]
  (str "{\"id\":\"" id "\",\"object\":\"agent\",\"created_at\":1789413451,\"updated_at\":1789413451,"
       "\"model\":\"gpt-6-astra\",\"name\":" (if name (str "\"" name "\"") "null") ","
       "\"instructions\":null,\"metadata\":{\"team\":\"docs\"},"
       "\"multi_agent\":{\"enabled\":false,\"max_concurrent_subagents\":null},"
       "\"reasoning\":{\"effort\":\"medium\",\"summary\":null},\"service_tier\":\"auto\","
       "\"text\":{\"format\":{\"type\":\"text\"},\"verbosity\":\"medium\"},\"tools\":[]}"))

(deftest agents-create-posts-to-agents-with-beta-header-and-body
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-agent "agent_1" "helper")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            agent  (agents/agents-create client {"model" "gpt-6-astra" "name" "helper"
                                                 "metadata" {"team" "docs"}
                                                 "reasoning" {"effort" "medium"}})]
        (is (= "agent_1" (get agent "id")))
        (is (= "agent" (get agent "object")))
        (is (= "docs" (get-in agent ["metadata" "team"])))
        (let [req @captured]
          (is (= "POST" (:method req)))
          (is (= "/v1/agents" (:path req)))
          (is (nil? (:query req)))
          (is (= "agents=v1" (get (:headers req) "openai-beta")))
          (is (= "application/json" (get (:headers req) "content-type")))
          (is (str/includes? (:body req) "\"model\":\"gpt-6-astra\""))
          (is (str/includes? (:body req) "\"name\":\"helper\""))
          (is (str/includes? (:body req) "\"metadata\":{\"team\":\"docs\"}"))
          (is (str/includes? (:body req) "\"reasoning\":{\"effort\":\"medium\"}"))))
      (finally (stop!)))))

(deftest agents-retrieve-gets-by-id
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-agent "agent_42" nil)}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            agent  (agents/agents-retrieve client "agent_42")]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/agent_42" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (= "agent_42" (get agent "id")))
        (is (nil? (get agent "name"))))
      (finally (stop!)))))

(deftest agents-update-posts-to-the-agent-and-sends-null-to-clear
  ;; nil must reach the wire as JSON null: the reference defines null as
  ;; "clear" for name/instructions/metadata, distinct from omitting the key.
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-agent "agent_1" "renamed")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            agent  (agents/agents-update client "agent_1" {"name" "renamed" "instructions" nil})]
        (is (= "POST" (:method @captured)))
        (is (= "/v1/agents/agent_1" (:path @captured)))
        (is (str/includes? (:body @captured) "\"name\":\"renamed\""))
        (is (str/includes? (:body @captured) "\"instructions\":null"))
        (is (not (str/includes? (:body @captured) "\"model\"")))
        (is (= "renamed" (get agent "name"))))
      (finally (stop!)))))

(deftest agents-list-sends-cursor-params-and-decodes-the-page
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req)
                                  {:status 200
                                   :body (str "{\"object\":\"list\",\"data\":[" (canned-agent "agent_2" "b") ","
                                              (canned-agent "agent_3" "c") "],"
                                              "\"first_id\":\"agent_2\",\"last_id\":\"agent_3\",\"has_more\":true}")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            page   (agents/agents-list client {"after" "agent_1" "limit" 2 "order" :asc})]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents" (:path @captured)))
        (is (= {"after" "agent_1" "limit" "2" "order" "asc"} (parse-query (:query @captured))))
        (is (= ["agent_2" "agent_3"] (mapv #(get % "id") (get page "data"))))
        (is (true? (get page "has_more")))
        (is (= "agent_3" (get page "last_id"))))
      (finally (stop!)))))

(deftest agents-list-with-no-params-sends-no-query-string
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"object\":\"list\",\"data\":[],\"first_id\":null,\"last_id\":null,\"has_more\":false}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            page   (agents/agents-list client)]
        (is (= "/v1/agents" (:path @captured)))
        (is (nil? (:query @captured)))
        (is (= [] (get page "data"))))
      (finally (stop!)))))

(deftest agents-delete-sends-delete
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"id\":\"agent_1\",\"deleted\":true,\"object\":\"agent.deleted\"}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (agents/agents-delete client "agent_1")]
        (is (= "DELETE" (:method @captured)))
        (is (= "/v1/agents/agent_1" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (true? (get result "deleted")))
        (is (= "agent.deleted" (get result "object"))))
      (finally (stop!)))))

(deftest agents-retrieve-404-maps-to-not-found
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents"
                                (fn [_] {:status 404 :body "{\"error\":{\"message\":\"No such agent\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e (try (agents/agents-retrieve client "agent_missing") nil (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (str/starts-with? (str (ex-message e)) "tools.agents.openai.agents/agents-retrieve: HTTP 404 No such agent")))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; events: send-message / cancel-turn / send-tool-result
;; ---------------------------------------------------------------------------

(deftest send-message-posts-the-input-message-event
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/events"
                                (fn [req] (reset! captured req) {:status 200 :body "{\"accepted\":true}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/send-message client "sess_1" "List the files in the current directory.")
        (is (= "POST" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/events" (:path @captured)))
        (is (str/includes? (:body @captured) "\"type\":\"agent.session.input.message\""))
        (is (str/includes? (:body @captured) "\"type\":\"input_text\""))
        (is (str/includes? (:body @captured) "\"text\":\"List the files in the current directory.\"")))
      (finally (stop!)))))

(deftest cancel-turn-posts-the-input-cancel-event
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/events"
                                (fn [req] (reset! captured req) {:status 200 :body "{\"accepted\":true}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/cancel-turn client "sess_1")
        (is (= "{\"events\":[{\"type\":\"agent.session.input.cancel\"}]}" (:body @captured))))
      (finally (stop!)))))

(deftest send-tool-result-success-shape
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/events"
                                (fn [req] (reset! captured req) {:status 200 :body "{\"accepted\":true}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/send-tool-result client "sess_1"
          {:turn-id "turn_1" :call-id "call_1" :success true :output "{\"found\":true}"})
        (let [body (:body @captured)]
          (is (str/includes? body "\"type\":\"agent.session.input.tool_result\""))
          (is (str/includes? body "\"turn_id\":\"turn_1\""))
          (is (str/includes? body "\"call_id\":\"call_1\""))
          (is (str/includes? body "\"success\":true"))
          (is (str/includes? body "\"output\":\"{\\\"found\\\":true}\""))
          (is (not (str/includes? body "\"error\"")))))
      (finally (stop!)))))

(deftest send-tool-result-failure-shape
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/events"
                                (fn [req] (reset! captured req) {:status 200 :body "{\"accepted\":true}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]
        (agents/send-tool-result client "sess_1"
          {:turn-id "turn_1" :call-id "call_1" :success false :error "customer not found"})
        (let [body (:body @captured)]
          (is (str/includes? body "\"success\":false"))
          (is (str/includes? body "\"error\":\"customer not found\""))
          (is (not (str/includes? body "\"output\"")))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; sessions-items-list / items-output-text (end-to-end decode)
;; ---------------------------------------------------------------------------

(deftest sessions-items-list-sends-query-and-decodes
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/items"
                                (fn [req] (reset! captured req) {:status 200 :body (canned-items "tree printed")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            items  (agents/sessions-items-list client "sess_1" {"order" "asc" "limit" 100})]
        (is (= "/v1/agents/sessions/sess_1/items" (:path @captured)))
        (is (= {"order" "asc" "limit" "100"} (parse-query (:query @captured))))
        (is (= "tree printed" (agents/items-output-text items))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; sessions-turns-list / sessions-turns-retrieve
;; ---------------------------------------------------------------------------

(deftest sessions-turns-list-sends-query-and-decodes-the-failed-turn
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/turns"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body (canned-turns [(canned-turn "turn_2" "failed" credit-error)
                                                                    (canned-turn "turn_1" "completed" nil)])}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            turns  (agents/sessions-turns-list client "sess_1" {"limit" 2})
            turn   (agents/latest-root-turn turns)]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/turns" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (= {"limit" "2"} (parse-query (:query @captured))))
        (is (= "turn_2" (get turn "id")))
        (is (agents/turn-finished? turn))
        (is (= "credit_balance_exhausted" (get-in turn ["error" "code"]))))
      (finally (stop!)))))

(deftest sessions-turns-retrieve-gets-by-id
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/turns/turn_1"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body (canned-turn "turn_1" "in_progress" nil)}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            turn   (agents/sessions-turns-retrieve client "sess_1" "turn_1")]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/turns/turn_1" (:path @captured)))
        (is (= "in_progress" (get turn "status")))
        (is (not (agents/turn-finished? turn))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; poll-root-turn
;; ---------------------------------------------------------------------------

(defn- with-turns-server
  "Serve GET /v1/agents/sessions/sess_1/turns with (canned-turns (pages n))
   on the nth hit (1-based, the last page repeating), then call
   (f client hits)."
  [pages f]
  (let [hits (atom 0)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/turns"
                                (fn [_] (let [n (swap! hits inc)]
                                          {:status 200 :body (canned-turns (nth pages (dec (min n (count pages)))))})))]
    (try
      (f (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0}) hits)
      (finally (stop!)))))

(def ^:private no-sleep {:interval-ms 1 :sleep-fn (fn [_] nil)})

;; With an injected clock the request is still real, and its timeout is what is
;; left of the deadline: the tests below leave tens of seconds, never a few ms.
(defn- poll-thrown [client opts]
  (try (agents/poll-root-turn client "sess_1" opts) nil
       (catch Exception e (ex-data e))))

(def ^:private internal-error-turn
  ;; Live shape (art/switchyard#77): failed, internal_error, null usage.
  (str "{\"id\":\"turn_1\",\"object\":\"agent.session.turn\",\"session_id\":\"sess_1\","
       "\"subagent_id\":null,\"status\":\"failed\",\"usage\":null,"
       "\"error\":{\"code\":\"internal_error\",\"message\":\"An internal error occurred.\"}}"))

(deftest poll-root-turn-returns-the-completed-turn
  (with-turns-server [[] [(canned-turn "turn_1" "queued" nil)] [(canned-turn "turn_1" "in_progress" nil)]
                      [(canned-turn "turn_1" "completed" nil)]]
    (fn [client hits]
      (let [turn (agents/poll-root-turn client "sess_1" no-sleep)]
        (is (= "turn_1" (get turn "id")))
        (is (= "completed" (get turn "status")))
        (is (= 4 @hits))))))

(deftest poll-root-turn-failed-internal-error-with-null-usage-throws-turn-failed
  (with-turns-server [[(canned-turn "turn_1" "in_progress" nil)] [internal-error-turn]]
    (fn [client _]
      (let [data (poll-thrown client no-sleep)]
        (is (= :tools.agents.openai/turn-failed (:type data)))
        (is (= "internal_error" (get-in data [:error "code"])))
        (is (= "failed" (get-in data [:turn "status"])))
        (is (contains? (:turn data) "usage"))
        (is (nil? (get-in data [:turn "usage"])))
        (is (= [nil nil] [(:status data) (:body data)]))))))

(deftest poll-root-turn-throws-the-same-ex-data-as-await-root-turn
  (with-turns-server [[internal-error-turn] [(canned-turn "turn_1" "cancelled" nil)]]
    (fn [client _]
      (doseq [[event-type kw] [["agent.session.turn.failed" :tools.agents.openai/turn-failed]
                               ["agent.session.turn.cancelled" :tools.agents.openai/turn-cancelled]]]
        (let [polled   (poll-thrown client no-sleep)
              streamed (try (agents/await-root-turn [{"type" event-type "turn" (:turn polled)}]) nil
                            (catch Exception e (ex-data e)))]
          (is (= kw (:type polled)))
          (is (= polled (dissoc streamed :event))))))))

(deftest poll-root-turn-cancelled-throws-turn-cancelled
  (with-turns-server [[(canned-turn "turn_1" "cancelled" nil)]]
    (fn [client _]
      (let [data (poll-thrown client no-sleep)]
        (is (= :tools.agents.openai/turn-cancelled (:type data)))
        (is (= "turn_1" (get-in data [:turn "id"])))))))

(deftest poll-root-turn-returns-a-waiting-turn-as-is
  (with-turns-server [[(canned-turn "turn_1" "in_progress" nil)] [(canned-turn "turn_1" "waiting" nil)]]
    (fn [client hits]
      (let [turn (agents/poll-root-turn client "sess_1" no-sleep)]
        (is (= "waiting" (get turn "status")))
        (is (= 2 @hits))))))

(deftest poll-root-turn-after-skips-the-finished-earlier-turn
  ;; Right after send-message the previous, finished turn is still the latest.
  (let [t1 (canned-turn "turn_1" "completed" nil)]
    (with-turns-server [[t1] [t1] [(canned-turn "turn_2" "in_progress" nil) t1]
                        [(canned-turn "turn_2" "completed" nil) t1]]
      (fn [client hits]
        (let [turn (agents/poll-root-turn client "sess_1" (assoc no-sleep :after "turn_1"))]
          (is (= "turn_2" (get turn "id")))
          (is (= 4 @hits)))))))

(deftest poll-root-turn-times-out-with-the-last-turn-seen
  (with-turns-server [[(canned-turn "turn_1" "in_progress" nil)]]
    (fn [client hits]
      (let [clock  (atom 0)
            sleeps (atom [])
            data   (poll-thrown client {:interval-ms 100000 :timeout-ms 250000
                                        :sleep-fn (fn [ms] (swap! sleeps conj ms) (swap! clock + ms))
                                        :now-fn   #(deref clock)})]
        (is (= :tools.agents.openai/poll-timeout (:type data)))
        (is (= "in_progress" (get-in data [:turn "status"])))
        (is (= 250000 (:timeout-ms data)))
        (is (= [100000 100000 50000] @sleeps) "the last sleep is cut to what is left")
        (is (= 3 @hits))))))

(deftest poll-root-turn-timeout-defaults-to-the-client-and-nil-is-none
  (with-turns-server [[(canned-turn "turn_1" "in_progress" nil)]]
    (fn [client _]
      (let [clock (atom 0)
            opts  {:interval-ms 100000 :sleep-fn #(swap! clock + %) :now-fn #(deref clock)}]
        (is (= 600000 (:timeout-ms (poll-thrown client opts))))
        (is (= 50000 (:timeout-ms (poll-thrown (assoc client :timeout-ms 50000) opts))))
        (is (= 600000 (:timeout-ms (poll-thrown (dissoc client :timeout-ms) opts))) "a client map without the key")
        (testing ":timeout-ms nil keeps polling past the client's deadline"
          (let [n    (atom 0)
                stop (fn [_] (when (> (swap! n inc) 10) (throw (ex-info "stop" {:type ::stopped}))))]
            (is (= ::stopped (:type (poll-thrown (assoc client :timeout-ms 50000)
                                                 (assoc opts :timeout-ms nil
                                                             :sleep-fn #(do (stop %) (swap! clock + %)))))))))))))

(deftest poll-root-turn-after-with-no-newer-turn-times-out-with-nil-turn
  (with-turns-server [[(canned-turn "turn_1" "completed" nil)]]
    (fn [client hits]
      (let [clock (atom 0)
            data  (poll-thrown client {:after "turn_1" :interval-ms 70000 :timeout-ms 140000
                                       :sleep-fn #(swap! clock + %) :now-fn #(deref clock)})]
        (is (= :tools.agents.openai/poll-timeout (:type data)))
        (is (nil? (:turn data)))
        (is (= 2 @hits) "both requests were answered")))))

;; ---------------------------------------------------------------------------
;; environments-retrieve
;; ---------------------------------------------------------------------------

(deftest environments-retrieve-gets-by-id
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/environments/ccarenv_1"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body "{\"id\":\"ccarenv_1\",\"status\":\"connected\"}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            env    (agents/environments-retrieve client "ccarenv_1")]
        (is (= "/v1/agents/environments/ccarenv_1" (:path @captured)))
        (is (= "connected" (get env "status"))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; Error paths — same status->type table as tools.agents.openai
;; ---------------------------------------------------------------------------

(deftest non-2xx-throws-with-status-and-extracted-message
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [_] {:status 429
                                         :body "{\"error\":{\"message\":\"Rate limit reached\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e (try (agents/sessions-create client {"environment" {"type" "none"} "input" "hi"})
                   nil (catch Exception e e))]
        (is (some? e))
        (is (= :tools.agents.openai/rate-limit-error (:type (ex-data e))))
        (is (= 429 (:status (ex-data e))))
        (is (str/includes? (str (ex-message e)) "HTTP 429 Rate limit reached"))
        (is (str/starts-with? (str (ex-message e)) "tools.agents.openai.agents/sessions-create: ")))
      (finally (stop!)))))

(deftest sessions-retrieve-404-maps-to-not-found
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_missing"
                                (fn [_] {:status 404 :body "{\"error\":{\"message\":\"No such session\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e (try (agents/sessions-retrieve client "sess_missing") nil (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e)))))
      (finally (stop!)))))

(deftest malformed-json-response-throws-catchable-parse-error
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [_] {:status 200 :body "{not valid json"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            e (try (agents/sessions-create client {"environment" {"type" "none"} "input" "hi"})
                   nil (catch Exception e e))]
        (is (some? e))
        ;; Inherited verbatim from tools.agents.openai/read-json — see the ns
        ;; docstring's note on why this is NOT a `.agents`-suffixed type.
        (is (= :tools.agents.openai/json-parse-error (:type (ex-data e)))))
      (finally (stop!)))))

(deftest connection-failure-is-typed-not-leaked
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1") :max-retries 0})
        e (try (agents/sessions-retrieve client "sess_1") nil (catch Exception e e))]
    (is (some? e))
    (is (= :tools.agents.openai/api-connection-error (:type (ex-data e))))
    (is (nil? (:status (ex-data e))))
    (is (= 0 (:retries-taken (ex-data e))))))

(deftest missing-api-key-throws-before-any-network-activity
  ;; A hand-built client map bypassing tools.agents.openai/client (which would
  ;; itself throw first) — this namespace's own guard must still catch it.
  ;; Nothing listens on the closed port: if a network call were ever attempted
  ;; this would fail with a connection error instead.
  (let [client {:base-url (str "http://127.0.0.1:" (closed-port) "/v1")}
        e (try (agents/sessions-retrieve client "sess_1") nil (catch Exception e e))]
    (is (some? e))
    (is (= :tools.agents.openai/missing-credentials (:type (ex-data e))))))

;; ---------------------------------------------------------------------------
;; Retry loop — reuses tools.agents.openai's should-retry?/retry-delay-ms
;; verbatim; this just confirms the wiring through the new transport leaf.
;; ---------------------------------------------------------------------------

(deftest retries-a-429-then-succeeds
  (let [hits (atom 0)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [_]
                                  (if (< (swap! hits inc) 3)
                                    {:status 429 :headers {"retry-after-ms" "1"} :body "{}"}
                                    {:status 200 :body (canned-session "sess_1" "in_progress")})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})]  ;; default 2 retries
        (is (= "sess_1" (get (agents/sessions-create client {"environment" {"type" "none"} "input" "hi"}) "id")))
        (is (= 3 @hits)))
      (finally (stop!)))))

(deftest retries-are-exhausted-then-the-status-error-surfaces
  (let [hits (atom 0)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [_] (swap! hits inc)
                                  {:status 503 :headers {"retry-after-ms" "1"} :body "{}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            e (try (agents/sessions-create client {"environment" {"type" "none"} "input" "hi"})
                   nil (catch Exception e e))]
        (is (= :tools.agents.openai/internal-server-error (:type (ex-data e))))
        (is (= 2 (:retries-taken (ex-data e))))
        (is (= 3 @hits)))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; examples/*.clj wired end-to-end against the mock server
;; ---------------------------------------------------------------------------

(deftest example-sandbox-task-runs-against-mock-server
  (let [turn-hits (atom 0)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [{:keys [method path]}]
            (cond
              (and (= method "POST") (= path "/v1/agents/sessions"))
              {:status 200 :body (canned-session "sess_1" "in_progress")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1"))
              {:status 200 :body (canned-session "sess_1" "idle")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/items"))
              {:status 200 :body (canned-items "here is your directory tree")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/turns"))
              (let [n (swap! turn-hits inc)]
                {:status 200 :body (canned-turns [(canned-turn "turn_1" (if (< n 3) "in_progress" "completed") nil)])})

              :else {:status 404 :body "{}"})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (ex-task/run-example client {:interval-ms 1 :sleep-fn (fn [_] nil)})]
        (is (= "idle" (:status result)))
        (is (= "completed" (get-in result [:turn "status"])))
        (is (= "here is your directory tree" (:output result)))
        (is (= 3 @turn-hits)))
      (finally (stop!)))))

(deftest example-sandbox-task-surfaces-a-failed-turn-behind-an-idle-session
  ;; The live no-credits shape: session back to "idle" with no error, items
  ;; holding only the user's input — the failure is only on the turn.
  (let [{:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [{:keys [method path]}]
            (cond
              (and (= method "POST") (= path "/v1/agents/sessions"))
              {:status 200 :body (canned-session "sess_1" "in_progress")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1"))
              {:status 200 :body (canned-session "sess_1" "idle")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/items"))
              {:status 200 :body (str "{\"object\":\"list\",\"data\":[{\"type\":\"message\",\"role\":\"user\","
                                      "\"content\":[{\"type\":\"input_text\",\"text\":\"task\"}]}],\"has_more\":false}")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/turns"))
              {:status 200 :body (canned-turns [(canned-turn "turn_1" "failed" credit-error)])}

              :else {:status 404 :body "{}"})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (ex-task/run-example client {:interval-ms 1 :sleep-fn (fn [_] nil)})]
        (is (= "idle" (:status result)))
        (is (= "" (:output result)))
        (is (= "failed" (get-in result [:turn "status"])))
        (is (= "credit_balance_exhausted" (get-in result [:turn "error" "code"]))))
      (finally (stop!)))))

(deftest example-sandbox-task-waits-for-the-turn-when-the-session-settles-first
  ;; Session already "idle", but the turn list is empty, then in progress,
  ;; then failed — polling must not stop on the session status alone.
  (let [turn-hits (atom 0)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [{:keys [method path]}]
            (cond
              (and (= method "POST") (= path "/v1/agents/sessions"))
              {:status 200 :body (canned-session "sess_1" "in_progress")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1"))
              {:status 200 :body (canned-session "sess_1" "idle")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/turns"))
              {:status 200 :body (canned-turns (case (swap! turn-hits inc)
                                                 1 []
                                                 2 [(canned-turn "turn_1" "in_progress" nil)]
                                                 [(canned-turn "turn_1" "failed" credit-error)]))}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/items"))
              {:status 200 :body "{\"object\":\"list\",\"data\":[],\"has_more\":false}"}

              :else {:status 404 :body "{}"})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (ex-task/run-example client {:interval-ms 1 :sleep-fn (fn [_] nil)})]
        (is (= 3 @turn-hits))
        (is (= "turn_1" (get-in result [:turn "id"])))
        (is (= "failed" (get-in result [:turn "status"]))))
      (finally (stop!)))))

(deftest example-sandbox-task-poll-timeout-throws
  (let [{:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [{:keys [method path]}]
            (cond
              (and (= method "POST") (= path "/v1/agents/sessions"))
              {:status 200 :body (canned-session "sess_1" "in_progress")}

              (and (= method "GET") (= path "/v1/agents/sessions/sess_1/turns"))
              {:status 200 :body (canned-turns [(canned-turn "turn_1" "in_progress" nil)])}  ;; never finishes

              :else {:status 404 :body "{}"})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            clock  (atom 0)
            e (try (ex-task/run-example client {:interval-ms 60000 :timeout-ms 180000
                                                :sleep-fn #(swap! clock + %) :now-fn #(deref clock)})
                   nil (catch Exception e e))]
        (is (some? e))
        (is (= :tools.agents.openai/poll-timeout (:type (ex-data e))))
        (is (= "in_progress" (get-in (ex-data e) [:turn "status"]))))
      (finally (stop!)))))

(deftest example-self-hosted-runs-against-mock-server
  (let [captured (atom nil)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [req] (reset! captured req)
            {:status 200
             :body (canned-session "sess_1" "requires_action"
                     "{\"type\":\"self_hosted\",\"id\":\"ccarenv_1\",\"remote_url\":\"https://api.openai.com/v1/agents/api\"}")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            {:keys [session-id executor-command]} (ex-self-hosted/run-example client)]
        (is (= "sess_1" session-id))
        (is (str/includes? (:body @captured) "\"type\":\"self_hosted\""))
        (is (= ["codex" "exec-server" "--remote" "https://api.openai.com/v1/agents/api"
                "--environment-id" "ccarenv_1"]
               executor-command)))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; session artifacts
;; ---------------------------------------------------------------------------

(defn- canned-artifact [id path]
  (str "{\"id\":\"" id "\",\"object\":\"agent.session.artifact\",\"created_at\":1757900000,"
       "\"environment_id\":\"ccarenv_1\",\"path\":\"" path "\",\"session_id\":\"sess_1\","
       "\"size_bytes\":8,\"turn_id\":\"turn_1\"}"))

;; Every byte value, then a lone continuation byte, a truncated 2-byte lead
;; and an overlong NUL — none of which survives a UTF-8 String round trip.
(def ^:private non-utf8-bytes
  (byte-array (map unchecked-byte (concat (range 256) [0x80 0xc3 0x28 0xc0 0x80 0xff 0x00]))))

(deftest sessions-artifacts-list-sends-cursor-query-and-decodes
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts"
                                (fn [req] (reset! captured req)
                                  {:status 200
                                   :body (str "{\"object\":\"list\",\"data\":["
                                              (canned-artifact "art_1" "/workspace/outputs/p.bin")
                                              "],\"first_id\":\"art_1\",\"last_id\":\"art_1\",\"has_more\":false}")}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            page   (agents/sessions-artifacts-list client "sess_1" {"after" "art_0" "limit" 10
                                                                     "order" "asc" "environment_id" "ccarenv_1"})]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/artifacts" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (= {"after" "art_0" "limit" "10" "order" "asc" "environment_id" "ccarenv_1"}
               (parse-query (:query @captured))))
        (is (= "/workspace/outputs/p.bin" (get-in page ["data" 0 "path"])))
        (is (= "art_1" (get page "last_id")))
        (agents/sessions-artifacts-list client "sess_1")
        (is (nil? (:query @captured)) "no params, no query string"))
      (finally (stop!)))))

(deftest sessions-artifacts-retrieve-gets-by-id
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts/art_1"
                                (fn [req] (reset! captured req)
                                  {:status 200 :body (canned-artifact "art_1" "/workspace/outputs/p.bin")}))]
    (try
      (let [client   (oai/client {:api-key "k" :base-url (base-url port)})
            artifact (agents/sessions-artifacts-retrieve client "sess_1" "art_1")]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/artifacts/art_1" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (= "turn_1" (get artifact "turn_id")))
        (is (= 8 (get artifact "size_bytes"))))
      (finally (stop!)))))

(deftest sessions-artifacts-content-round-trips-non-utf8-bytes
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts/art_1/content"
                                (fn [req] (reset! captured req)
                                  {:status 200 :headers {"content-type" "application/octet-stream"}
                                   :body non-utf8-bytes}))]
    (try
      (let [client  (oai/client {:api-key "k" :base-url (base-url port)})
            content (agents/sessions-artifacts-content client "sess_1" "art_1")]
        (is (= "GET" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/artifacts/art_1/content" (:path @captured)))
        (is (= "application/octet-stream" (get-in @captured [:headers "accept"])))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (bytes? content))
        (is (java.util.Arrays/equals ^bytes non-utf8-bytes ^bytes content))
        (is (not (java.util.Arrays/equals ^bytes non-utf8-bytes
                                          (.getBytes (String. ^bytes non-utf8-bytes "UTF-8") "UTF-8")))
            "fixture really is not UTF-8 safe"))
      (finally (stop!)))))

(deftest sessions-artifacts-content-404-is-typed-with-decoded-message
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts"
                                (fn [_] {:status 404 :body "{\"error\":{\"message\":\"No such artifact\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e      (try (agents/sessions-artifacts-content client "sess_1" "art_missing") nil
                        (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (string? (:body (ex-data e))))
        (is (str/starts-with? (str (ex-message e))
                              "tools.agents.openai.agents/sessions-artifacts-content: HTTP 404 No such artifact")))
      (finally (stop!)))))

(deftest sessions-artifacts-content-does-not-follow-a-redirect
  ;; Pins the documented behaviour: the shared java.net.http client keeps
  ;; Redirect.NEVER, so a 3xx surfaces as a typed error rather than a silent
  ;; follow (which would forward the bearer token to the Location host).
  (let [hits (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts"
                                (fn [{:keys [path]}]
                                  (swap! hits conj path)
                                  {:status 302 :headers {"location" "/v1/signed/blob"} :body ""}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e      (try (agents/sessions-artifacts-content client "sess_1" "art_1") nil
                        (catch Exception e e))]
        (is (= :tools.agents.openai/api-status-error (:type (ex-data e))))
        (is (= 302 (:status (ex-data e))))
        (is (= ["/v1/agents/sessions/sess_1/artifacts/art_1/content"] @hits)))
      (finally (stop!)))))

(deftest sessions-artifacts-delete-sends-delete
  (let [captured (atom nil)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions/sess_1/artifacts/art_1"
                                (fn [req] (reset! captured req)
                                  {:status 200
                                   :body "{\"id\":\"art_1\",\"deleted\":true,\"object\":\"agent.session.artifact.deleted\"}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            result (agents/sessions-artifacts-delete client "sess_1" "art_1")]
        (is (= "DELETE" (:method @captured)))
        (is (= "/v1/agents/sessions/sess_1/artifacts/art_1" (:path @captured)))
        (is (= "agents=v1" (get-in @captured [:headers "openai-beta"])))
        (is (true? (get result "deleted")))
        (is (= "agent.session.artifact.deleted" (get result "object"))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; environment files
;; ---------------------------------------------------------------------------

(defn- canned-env-file [path size]
  (str "{\"environment_id\":\"ccarenv_1\",\"object\":\"agent.environment.file\",\"path\":\"" path
       "\",\"size_bytes\":" size "}"))

(deftest environments-files-list-follows-page-next-tokens
  (let [queries (atom [])
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/environments/ccarenv_1/files"
          (fn [{:keys [method path query]}]
            ;; JVM's .getQuery decodes %2F, httpkit's does not: decode here.
            (swap! queries conj [method path (update-vals (parse-query query)
                                                          #(java.net.URLDecoder/decode ^String % "UTF-8"))])
            (if (= "tok_2" (get (parse-query query) "page"))
              {:status 200 :body (str "{\"object\":\"page\",\"data\":[" (canned-env-file "/workspace/a.txt" 1)
                                      "],\"has_more\":false,\"next\":null}")}
              {:status 200 :body (str "{\"object\":\"page\",\"data\":[" (canned-env-file "/workspace/b.txt" 2)
                                      "],\"has_more\":true,\"next\":\"tok_2\"}")})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            params {"limit" 1 "path" "/workspace" "order" "desc"}
            pages  (loop [resp (agents/environments-files-list client "ccarenv_1" params)
                          acc  [resp]]
                     (if (get resp "has_more")
                       (let [nxt (agents/environments-files-list client "ccarenv_1"
                                                                 (assoc params "page" (get resp "next")))]
                         (recur nxt (conj acc nxt)))
                       acc))]
        (is (= 2 (count pages)))
        (is (= ["/workspace/b.txt" "/workspace/a.txt"]
               (mapv #(get-in % ["data" 0 "path"]) pages)))
        (is (every? #(= "page" (get % "object")) pages))
        (is (= [["GET" "/v1/agents/environments/ccarenv_1/files"
                 {"limit" "1" "path" "/workspace" "order" "desc"}]
                ["GET" "/v1/agents/environments/ccarenv_1/files"
                 {"limit" "1" "path" "/workspace" "order" "desc" "page" "tok_2"}]]
               @queries)))
      (finally (stop!)))))

(deftest environments-files-list-404-maps-to-not-found
  (let [{:keys [port stop!]} (start-server! 0 "/v1/agents/environments"
                                (fn [_] {:status 404 :body "{\"error\":{\"message\":\"No such environment\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            e      (try (agents/environments-files-list client "ccarenv_missing") nil (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (str/includes? (str (ex-message e)) "environments-files-list: HTTP 404 No such environment")))
      (finally (stop!)))))

(defn- decode-b64 ^bytes [^String s] (.decode (java.util.Base64/getDecoder) s))

(deftest environments-files-create-sends-json-body-with-base64-data
  (let [captured (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1/agents/environments/ccarenv_1/files"
                                (fn [req] (swap! captured conj req)
                                  {:status 200 :body (canned-env-file "/workspace/in.bin" 5)}))
        tmp (temp-file "clj-tools-agents-env-file" ".bin")]
    (try
      (java.nio.file.Files/write (.toPath tmp) ^bytes non-utf8-bytes
                                 ^"[Ljava.nio.file.OpenOption;" (into-array java.nio.file.OpenOption []))
      (let [client  (oai/client {:api-key "k" :base-url (base-url port)})
            created (agents/environments-files-create client "ccarenv_1"
                      {"type" "inline" "path" "/workspace/in.txt" "data" "aGVsbG8="})]
        (is (= "agent.environment.file" (get created "object")))
        (agents/environments-files-create client "ccarenv_1"
          {"type" "inline" "path" "/workspace/in.bin" "data" non-utf8-bytes})
        (agents/environments-files-create client "ccarenv_1"
          {"type" "inline" "path" "/workspace/in.bin" "data" tmp})
        (agents/environments-files-create client "ccarenv_1"
          {"type" "inline" "path" "/workspace/in.bin" "data" (.toPath tmp)})
        (agents/environments-files-create client "ccarenv_1"
          {"type" "file_id" "path" "/workspace/in.pdf" "file_id" "file-abc"})
        (let [[as-string as-bytes as-file as-path as-file-id] @captured
              body (fn [req] (oai/read-json (:body req)))]
          (is (= "POST" (:method as-string)))
          (is (= "/v1/agents/environments/ccarenv_1/files" (:path as-string)))
          (is (= "agents=v1" (get-in as-string [:headers "openai-beta"])))
          (is (str/starts-with? (str (get-in as-string [:headers "content-type"])) "application/json"))
          (is (= {"type" "inline" "path" "/workspace/in.txt" "data" "aGVsbG8="} (body as-string))
              "a String is sent verbatim")
          (doseq [req [as-bytes as-file as-path]]
            (is (java.util.Arrays/equals ^bytes non-utf8-bytes (decode-b64 (get (body req) "data")))))
          (is (= {"type" "file_id" "path" "/workspace/in.pdf" "file_id" "file-abc"} (body as-file-id))
              "no \"data\" key is added")))
      (finally (stop!)))))

(deftest environments-files-create-rejects-unsupported-data-before-network
  ;; Nothing listens on the closed port: an attempted request would be a connection error.
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1") :max-retries 0})
        e      (try (agents/environments-files-create client "ccarenv_1"
                      {"type" "inline" "path" "/workspace/x" "data" 42})
                    nil (catch Exception e e))]
    (is (= :tools.agents.openai/invalid-request (:type (ex-data e))))
    (is (str/includes? (str (ex-message e)) "java.lang.Long"))))

;; ---------------------------------------------------------------------------
;; Event streaming (#25): sessions-events-stream, sessions-create-stream,
;; root-turn-finished?, await-root-turn.
;; ---------------------------------------------------------------------------

(def ^:private sse-headers {"content-type" "text/event-stream"})

(def ^:private turn-fixture (slurp "test/resources/sse/agents-turn.sse"))

(defn- fixture-frames
  "The fixture's `data: ...` frames, each with its trailing blank line."
  []
  (mapv #(str % "\n\n") (re-seq #"(?m)^data: .*$" turn-fixture)))

(defn- fixture-events [] (mapv (comp oai/read-json :data) (sse/parse-string turn-fixture)))

(defn- until-gone!
  "Streaming-body helper: SSE comments every 10 ms until the client
   disconnects, then deliver `gone` true (false after ~5 s)."
  [send! gone]
  (loop [i 0]
    (cond
      (not (send! ": keep-alive\n\n")) (deliver gone true)
      (> i 500)                        (deliver gone false)
      :else                            (do (Thread/sleep 10) (recur (inc i))))))

(defn- turn-event [type status subagent-id & {:as extra}]
  (merge {"type" type "event_id" "evt_x" "session_id" "sess_1" "turn_id" "turn_9"
          "turn" {"id" "turn_9" "object" "agent.session.turn" "subagent_id" subagent-id
                  "status" status "error" (get extra "error")}}
         (dissoc extra "error")))

(deftest sessions-events-stream-gets-with-accept-and-stream-query-and-delivers-incrementally
  (let [captured   (atom nil)
        seen-first (promise)
        server-saw (promise)
        frames     (fixture-frames)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [req]
            (reset! captured req)
            {:status 200 :headers sse-headers
             :body (fn [send!]
                     (send! (first frames))
                     ;; The rest goes out only once the reducer has seen event 1.
                     (deliver server-saw (deref seen-first 5000 :timeout))
                     (doseq [f (rest frames)] (send! f)))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-events-stream client "sess_1" {"limit" 5})
            events (reduce (fn [acc ev]
                             (deliver seen-first :seen)
                             (conj acc ev))
                           [] s)]
        (is (= :seen @server-saw) "event 1 reached the reducer while the server was still blocked")
        (let [req @captured]
          (is (= "GET" (:method req)))
          (is (= "/v1/agents/sessions/sess_1/events" (:path req)))
          (is (= {"stream" "true" "limit" "5"} (parse-query (:query req))))
          (is (= "text/event-stream" (get (:headers req) "accept")))
          (is (= "agents=v1" (get (:headers req) "openai-beta")))
          (is (= "Bearer k" (get (:headers req) "authorization"))))
        (is (= (fixture-events) events) "decoded JSON maps, verbatim")
        (is (= 12 (count events)))
        (let [by-type (group-by #(get % "type") events)]
          (is (= "in_progress" (get-in (first (by-type "agent.session.in_progress")) ["session" "status"])))
          (is (= "queued" (get-in (first (by-type "agent.session.turn.created")) ["turn" "status"])))
          (is (= "message" (get-in (first (by-type "agent.session.turn.item.added")) ["item" "type"])))
          (is (= ["Acme competes" " on price and distribution."]
                 (map #(get % "delta") (by-type "agent.session.turn.output_text.delta"))))
          (is (= "Acme competes on price and distribution."
                 (get (first (by-type "agent.session.turn.output_text.done")) "text")))
          (is (= 821 (get-in (first (by-type "agent.session.turn.completed")) ["usage" "total_tokens"]))))
        (is (= "message" (:tools.agents.sse/event (meta (first events)))) "SSE frame name kept as metadata")
        (is (= :eof (stream/outcome s)))
        (is (= 200 (:status (stream/response s)))))
      (finally (deliver seen-first :cleanup) (stop!)))))

(deftest sessions-events-stream-tolerates-event-lines-keep-alives-and-done
  (let [{:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [_] {:status 200 :headers sse-headers
                   :body (fn [send!]
                           (send! ": comment\n\n")
                           (send! "event: agent.session.idle\nid: 7\ndata: {\"type\":\"agent.session.idle\",\"event_id\":\"evt_1\"}\n\n")
                           (send! "data:\n\n")
                           (send! "data: [DONE]\n\n")
                           (send! "data: {\"type\":\"never\"}\n\n"))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-events-stream client "sess_1")
            events (into [] s)]
        (is (= [{"type" "agent.session.idle" "event_id" "evt_1"}] events))
        (is (= {:tools.agents.sse/event "agent.session.idle" :tools.agents.sse/id "7"} (meta (first events))))
        (is (= :done (stream/outcome s)) "[DONE] ends the stream without reaching the decoder"))
      (finally (stop!)))))

(deftest sessions-events-stream-early-termination-closes-the-connection
  (let [gone   (promise)
        frames (fixture-frames)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [_] {:status 200 :headers sse-headers
                   :body (fn [send!]
                           (doseq [f (take 3 frames)] (send! f))
                           (until-gone! send! gone))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-events-stream client "sess_1")]
        (is (= ["agent.session.in_progress" "agent.session.turn.created"]
               (into [] (comp (take 2) (map #(get % "type"))) s)))
        (is (true? (deref gone 5000 :timeout)) "server saw the client disconnect")
        (is (= :reduced (stream/outcome s)))
        (is (= :tools.agents.stream/consumed
               (:type (ex-data (try (run! identity s) nil (catch Exception e e)))))))
      (finally (stop!)))))

(deftest sessions-events-stream-http-error-before-the-stream-is-typed
  (let [hits (atom 0)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_missing/events"
          (fn [_] (swap! hits inc)
            {:status 404 :headers {"content-type" "application/json"}
             :body "{\"error\":{\"message\":\"No session found\",\"type\":\"invalid_request_error\"}}"}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            e      (try (agents/sessions-events-stream client "sess_missing") nil (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (str/includes? (:body (ex-data e)) "No session found"))
        (is (str/includes? (ex-message e) "tools.agents.openai.agents/sessions-events-stream: HTTP 404 No session found"))
        (is (= 1 @hits) "a 404 is not retried"))
      (finally (stop!)))))

(deftest sessions-events-stream-retries-a-503-before-the-first-byte
  (let [hits (atom 0)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [_]
            (if (= 1 (swap! hits inc))
              {:status 503 :headers {"retry-after-ms" "1"} :body "{\"error\":{\"message\":\"busy\"}}"}
              {:status 200 :headers sse-headers :body (apply str (fixture-frames))})))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 1})
            events (into [] (agents/sessions-events-stream client "sess_1"))]
        (is (= 2 @hits))
        (is (= (fixture-events) events)))
      (finally (stop!)))))

(deftest sessions-events-stream-mid-stream-abort-is-a-connection-error
  (let [{:keys [port stop!]}
        (start-abort-server! 0 {:headers sse-headers :chunks (take 2 (fixture-frames))})]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0})
            seen   (atom [])
            e      (try (reduce (fn [_ ev] (swap! seen conj (get ev "type"))) nil
                                (agents/sessions-events-stream client "sess_1"))
                        nil (catch Exception e e))]
        (is (= ["agent.session.in_progress" "agent.session.turn.created"] @seen))
        (is (= :tools.agents.openai/api-connection-error (:type (ex-data e))))
        (is (instance? java.io.IOException (ex-cause e))))
      (finally (stop!)))))

(def ^:private error-event
  {"type" "error" "event_id" "evt_e" "session_id" "sess_1"
   "error" {"code" "credit_balance_exhausted" "message" "You have no credits remaining."
            "param" nil "type" "insufficient_quota"}})

(deftest sessions-events-stream-error-event-throws-after-earlier-events-and-closes
  ;; openai-python streams this endpoint through the generic Stream, whose
  ;; __stream__ raises APIError on data with a truthy top-level "error".
  (let [hits   (atom 0)
        gone   (promise)
        frames (fixture-frames)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [_] (swap! hits inc)
            {:status 200 :headers sse-headers
             :body (fn [send!]
                     (doseq [f (take 2 frames)] (send! f))
                     (send! (str "event: error\ndata: " (oai/write-json error-event) "\n\n"))
                     (doseq [f (drop 2 frames)] (send! f))
                     (until-gone! send! gone))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-events-stream client "sess_1")
            seen   (atom [])
            e      (try (run! #(swap! seen conj (get % "type")) s) nil (catch Exception e e))
            data   (ex-data e)]
        (is (= ["agent.session.in_progress" "agent.session.turn.created"] @seen)
            "events before the error are delivered, none after")
        (is (= :tools.agents.openai/stream-error (:type data)))
        (is (nil? (:status data)))
        (is (= (get error-event "error") (:error data)))
        (is (= error-event (:event data)))
        (is (= (oai/write-json error-event) (:body data)))
        (is (= "tools.agents.openai.agents/sessions-events-stream: stream error: You have no credits remaining."
               (ex-message e)))
        (is (= :failed (stream/outcome s)))
        (is (true? (deref gone 5000 :timeout)) "the server observed the disconnect")
        (is (= 1 @hits) "nothing is retried once the stream has started"))
      (finally (stop!)))))

(deftest await-root-turn-over-sessions-create-stream-error-event-throws-stream-error
  (let [gone   (promise)
        frames (fixture-frames)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [_]
            {:status 200 :headers sse-headers
             :body (fn [send!]
                     (doseq [f (take 6 frames)] (send! f))
                     (send! (str "data: " (oai/write-json error-event) "\n\n"))
                     (doseq [f (drop 6 frames)] (send! f))
                     (until-gone! send! gone))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-create-stream client {"input" "hi"})
            deltas (atom [])
            seen   (atom 0)
            e      (try (agents/await-root-turn s {:on-event (fn [ev]
                                                               (swap! seen inc)
                                                               (some->> (get ev "delta") (swap! deltas conj)))})
                        nil (catch Exception e e))]
        (is (= :tools.agents.openai/stream-error (:type (ex-data e))))
        (is (= error-event (:event (ex-data e))))
        (is (= 6 @seen) ":on-event saw the events before the error, not the error")
        (is (= ["Acme competes"] @deltas))
        (is (= :failed (stream/outcome s)))
        (is (true? (deref gone 5000 :timeout)) "the server observed the disconnect"))
      (finally (stop!)))))

(deftest sessions-create-stream-posts-stream-true-and-awaits-the-root-turn
  (let [captured (atom nil)
        gone     (promise)
        frames   (fixture-frames)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions"
          (fn [req]
            (reset! captured req)
            {:status 200 :headers sse-headers
             :body (fn [send!]
                     ;; Everything through turn.completed, then hold the
                     ;; connection open: await-root-turn must close it.
                     (doseq [f (take 11 frames)] (send! f))
                     (until-gone! send! gone))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-create-stream client {"environment" {"type" "none"} "input" "hi"
                                                          :stream false})
            deltas (atom [])
            done   (agents/await-root-turn s {:on-event #(some->> (get % "delta") (swap! deltas conj))})]
        (let [req @captured]
          (is (= "POST" (:method req)))
          (is (= "/v1/agents/sessions" (:path req)))
          (is (= "text/event-stream" (get (:headers req) "accept")))
          (is (= "agents=v1" (get (:headers req) "openai-beta")))
          (is (= {"environment" {"type" "none"} "input" "hi" "stream" true} (oai/read-json (:body req)))))
        (is (= "agent.session.turn.completed" (get done "type")))
        (is (= "completed" (get-in done ["turn" "status"])))
        (is (agents/turn-finished? (get done "turn")))
        (is (= ["Acme competes" " on price and distribution."] @deltas))
        (is (true? (deref gone 5000 :timeout)) "the stream closed after the root turn completed")
        (is (= :reduced (stream/outcome s))))
      (finally (stop!)))))

(deftest await-root-turn-over-a-truncated-stream-throws-stream-truncated
  (let [{:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [_] {:status 200 :headers sse-headers :body (apply str (take 8 (fixture-frames)))}))]
    (try
      (let [client (oai/client {:api-key "k" :base-url (base-url port)})
            s      (agents/sessions-events-stream client "sess_1")
            e      (try (agents/await-root-turn s) nil (catch Exception e e))]
        (is (= :tools.agents.openai/stream-truncated (:type (ex-data e))))
        (is (= :eof (:outcome (ex-data e))))
        (is (= :eof (stream/outcome s))))
      (finally (stop!)))))

(deftest sessions-create-stream-still-leaves-sessions-create-refusing-stream
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1")})
        e      (try (agents/sessions-create client {"input" "hi" "stream" true}) nil (catch Exception e e))]
    (is (= :tools.agents.openai/streaming-unsupported (:type (ex-data e))))
    (is (str/includes? (ex-message e) "sessions-create-stream"))))

(deftest root-turn-finished?-only-for-root-terminal-turn-events
  (is (agents/root-turn-finished? (turn-event "agent.session.turn.completed" "completed" nil)))
  (is (agents/root-turn-finished? (turn-event "agent.session.turn.failed" "failed" nil)))
  (is (agents/root-turn-finished? (turn-event "agent.session.turn.cancelled" "cancelled" nil)))
  (is (not (agents/root-turn-finished? (turn-event "agent.session.turn.completed" "completed" "sub_1"))))
  (is (not (agents/root-turn-finished? (turn-event "agent.session.turn.in_progress" "in_progress" nil))))
  (is (not (agents/root-turn-finished? {"type" "agent.session.idle"})))
  (is (not (agents/root-turn-finished? nil)))
  (is (= [false false false false false false false false false false true false]
         (mapv agents/root-turn-finished? (fixture-events)))))

(deftest await-root-turn-pure-rules
  (let [events   (fixture-events)
        sub-done (turn-event "agent.session.turn.completed" "completed" "sub_1")
        thrown   (fn [evs] (try (agents/await-root-turn evs) nil (catch Exception e (ex-data e))))]
    (testing "returns the root turn.completed event; later events are not read"
      (let [seen (atom 0)]
        (is (= (nth events 10) (agents/await-root-turn events {:on-event (fn [_] (swap! seen inc))})))
        (is (= 11 @seen))))
    (testing "idle and subagent turn events do not end the wait"
      (is (= :tools.agents.openai/stream-truncated
             (:type (thrown [{"type" "agent.session.idle"} sub-done
                             (turn-event "agent.session.turn.failed" "failed" "sub_1")]))))
      (is (nil? (:outcome (thrown [sub-done]))) "a plain collection has no stream outcome")
      (is (= "completed" (get-in (agents/await-root-turn (into [sub-done] events)) ["turn" "status"]))))
    (testing "root turn failed"
      (let [err  {"code" "credit_balance_exhausted" "message" "You have no credits remaining."}
            data (thrown [(turn-event "agent.session.turn.failed" "failed" nil "error" err)])]
        (is (= :tools.agents.openai/turn-failed (:type data)))
        (is (= err (:error data)))
        (is (= "failed" (get-in data [:turn "status"])))))
    (testing "root turn cancelled"
      (is (= :tools.agents.openai/turn-cancelled
             (:type (thrown [(turn-event "agent.session.turn.cancelled" "cancelled" nil)])))))
    (testing "session and environment failures"
      (is (= :tools.agents.openai/session-failed
             (:type (thrown [{"type" "agent.session.failed" "session" {"status" "failed" "error" "boom"}}]))))
      (let [data (thrown [{"type" "agent.session.environment.failed" "session_id" "sess_1"
                           "environment" {"id" "env_1" "status" "failed"
                                          "error" {"code" "sandbox_error" "message" "no capacity" "type" "x"}}}])]
        (is (= :tools.agents.openai/session-failed (:type data)))
        (is (= "sandbox_error" (get-in data [:error "code"])))))
    (testing "error event"
      (let [data (thrown [{"type" "error" "event_id" "evt_e" "session_id" "sess_1"
                           "error" {"code" nil "message" "internal" "param" nil "type" "server_error"}}])]
        (is (= :tools.agents.openai/stream-error (:type data)))
        (is (= "internal" (get-in data [:error "message"])))
        (is (= "evt_e" (get-in data [:event "event_id"])))))
    (testing "any event with a truthy top-level error, as the stream decides"
      (is (= :tools.agents.openai/stream-error
             (:type (thrown [{"type" "agent.session.new_type" "error" {"message" "x"}}]))))
      (is (= "completed" (get-in (agents/await-root-turn (into [{"type" "x" "error" nil}] events))
                                 ["turn" "status"]))
          "a null top-level error is not an error"))))

;; ---------------------------------------------------------------------------
;; Resources added in #49. Every server binds port 0 (OS-assigned) and
;; answers every path under /v1 with `respond`, recording each request.
;; Fixtures follow the API reference's example responses.
;; ---------------------------------------------------------------------------

(defn- with-recording-server
  "Start a port-0 mock answering every /v1 path with (respond req), call
   (f client calls) with a client on it (:max-retries 0) and the atom of
   recorded requests, and stop the server afterwards."
  [respond f]
  (let [calls (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1" (fn [req] (swap! calls conj req) (respond req)))]
    (try
      (f (oai/client {:api-key "k" :base-url (base-url port) :max-retries 0}) calls)
      (finally (stop!)))))

(defn- ok [body] (constantly {:status 200 :body body}))

(defn- wire
  "[method path parsed-query body-map] of a recorded request."
  [req]
  [(:method req) (:path req) (when (:query req) (parse-query (:query req)))
   (when (seq (:body req)) (oai/read-json (:body req)))])

(defn- list-page [& item-jsons]
  (str "{\"object\":\"list\",\"data\":[" (str/join "," item-jsons) "],"
       "\"first_id\":\"a\",\"last_id\":\"b\",\"has_more\":true}"))

;; --- subagents ----------------------------------------------------------------

(def ^:private canned-subagent
  (str "{\"id\":\"subagent_1\",\"object\":\"agent.session.subagent\",\"session_id\":\"sess_1\","
       "\"parent_agent_id\":\"agent_root\",\"name\":\"Hume\",\"status\":\"active\",\"opened_at\":0,"
       "\"closed_at\":null,\"instructions\":[{\"type\":\"output_text\",\"text\":\"review A\"}]}"))

(def ^:private canned-subagent-turn
  (str "{\"id\":\"turn_7\",\"object\":\"agent.session.turn\",\"session_id\":\"sess_1\","
       "\"agent_id\":\"agent_1\",\"subagent_id\":\"subagent_1\",\"status\":\"completed\",\"error\":null}"))

(def ^:private canned-assistant-item
  "{\"id\":\"item_1\",\"type\":\"message\",\"role\":\"assistant\",\"turn_id\":\"turn_7\",\"content\":[{\"type\":\"output_text\",\"text\":\"A adds date filters.\"}]}")

(deftest sessions-subagents-methods-paths-queries-and-responses
  (with-recording-server
    (fn [{:keys [path]}]
      {:status 200
       :body (condp re-matches path
               #".*/subagents"             (list-page canned-subagent)
               #".*/subagents/[^/]+"       canned-subagent
               #".*/items"                 (list-page canned-assistant-item)
               #".*/turns"                 (list-page canned-subagent-turn)
               #".*/turns/[^/]+"           canned-subagent-turn)})
    (fn [client calls]
      (let [page {"after" "x_0" "limit" 3 "order" "asc"}
            q    {"after" "x_0" "limit" "3" "order" "asc"}]
        (is (= "agent.session.subagent" (get-in (agents/sessions-subagents-list client "sess_1" page) ["data" 0 "object"])))
        (agents/sessions-subagents-list client "sess_1")
        (is (= "active" (get (agents/sessions-subagents-retrieve client "sess_1" "subagent_1") "status")))
        (is (= "A adds date filters."
               (agents/items-output-text (agents/sessions-subagents-items-list client "sess_1" "subagent_1" page))))
        (agents/sessions-subagents-items-list client "sess_1" "subagent_1")
        (is (= "subagent_1" (get-in (agents/sessions-subagents-turns-list client "sess_1" "subagent_1" page)
                                    ["data" 0 "subagent_id"])))
        (agents/sessions-subagents-turns-list client "sess_1" "subagent_1")
        (is (agents/turn-finished? (agents/sessions-subagents-turns-retrieve client "sess_1" "subagent_1" "turn_7")))
        (is (= "item_1" (get-in (agents/sessions-subagents-turns-items-list client "sess_1" "subagent_1" "turn_7" page)
                                ["data" 0 "id"])))
        (agents/sessions-subagents-turns-items-list client "sess_1" "subagent_1" "turn_7")
        (is (= [["GET" "/v1/agents/sessions/sess_1/subagents" q nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents" nil nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1" nil nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/items" q nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/items" nil nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/turns" q nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/turns" nil nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/turns/turn_7" nil nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/turns/turn_7/items" q nil]
                ["GET" "/v1/agents/sessions/sess_1/subagents/subagent_1/turns/turn_7/items" nil nil]]
               (mapv wire @calls)))
        (is (every? #(= "agents=v1" (get-in % [:headers "openai-beta"])) @calls))))))

(deftest sessions-subagents-retrieve-404-maps-to-not-found
  (with-recording-server
    (constantly {:status 404 :body "{\"error\":{\"message\":\"No such subagent\"}}"})
    (fn [client _]
      (let [e (try (agents/sessions-subagents-retrieve client "sess_1" "subagent_missing") nil
                   (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (str/includes? (ex-message e) "sessions-subagents-retrieve: HTTP 404 No such subagent"))))))

;; --- sessions-update ----------------------------------------------------------

(deftest sessions-update-posts-metadata-to-the-session
  (with-recording-server
    (ok "{\"id\":\"sess_1\",\"object\":\"agent.session\",\"status\":\"idle\",\"metadata\":{\"ticket\":\"T-1\"}}")
    (fn [client calls]
      (is (= {"ticket" "T-1"} (get (agents/sessions-update client "sess_1" {"metadata" {"ticket" "T-1"}}) "metadata")))
      (agents/sessions-update client "sess_1" {"metadata" nil})
      (is (= [["POST" "/v1/agents/sessions/sess_1" nil {"metadata" {"ticket" "T-1"}}]
              ["POST" "/v1/agents/sessions/sess_1" nil {"metadata" nil}]]
             (mapv wire @calls))
          "nil reaches the wire as JSON null, which clears metadata")
      (is (str/includes? (:body (second @calls)) "\"metadata\":null"))
      (is (every? #(= "agents=v1" (get-in % [:headers "openai-beta"])) @calls)))))

(deftest sessions-update-rejects-stream-true-before-network
  ;; Nothing listens on the closed port: an attempted request would be a connection error.
  (let [client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port) "/v1") :max-retries 0})
        e      (try (agents/sessions-update client "sess_1" {"stream" true}) nil (catch Exception e e))]
    (is (= :tools.agents.openai/streaming-unsupported (:type (ex-data e))))))

;; --- environment templates --------------------------------------------------

(def ^:private canned-template
  (str "{\"id\":\"envtpl_1\",\"object\":\"agent.environment.template\",\"created_at\":0,\"updated_at\":0,"
       "\"name\":\"py\",\"capability_directories\":[],"
       "\"files\":[{\"type\":\"inline\",\"path\":\"/workspace/a.txt\",\"size_bytes\":5}],"
       "\"network\":{\"access\":\"restricted\",\"allowed_domains\":[\"pypi.org\"]},"
       "\"packages\":{\"npm\":[],\"python\":[\"requests\"],\"system\":[]},\"plugins\":[],\"skills\":[]}"))

(deftest environments-templates-crud-paths-bodies-and-responses
  (with-recording-server
    (fn [{:keys [method path]}]
      {:status 200
       :body (cond
               (= "DELETE" method)
               "{\"id\":\"envtpl_1\",\"deleted\":true,\"object\":\"agent.environment.template.deleted\"}"
               (and (= "GET" method) (= "/v1/agents/environments/templates" path)) (list-page canned-template)
               :else canned-template)})
    (fn [client calls]
      (let [create {"name" "py"
                    "env" {"TOKEN_NAME" "placeholder"}
                    "files" [{"type" "inline" "path" "/workspace/a.txt" "data" "aGVsbG8="}]
                    "network" {"access" "restricted" "allowed_domains" ["pypi.org"]}
                    "packages" {"python" ["requests"]}
                    "setup_commands" [{"command" "pip list" "cwd" "/workspace"}]}
            tpl    (agents/environments-templates-create client create)]
        (is (= "agent.environment.template" (get tpl "object")))
        (is (not (contains? tpl "env")) "confidential fields are not returned")
        (agents/environments-templates-create client)
        (is (= "envtpl_1" (get (agents/environments-templates-retrieve client "envtpl_1") "id")))
        (agents/environments-templates-update client "envtpl_1" {"name" nil "packages" {"python" []}})
        (is (true? (get (agents/environments-templates-list client {"after" "envtpl_0" "limit" 2 "order" "asc"})
                        "has_more")))
        (agents/environments-templates-list client)
        (is (= "agent.environment.template.deleted"
               (get (agents/environments-templates-delete client "envtpl_1") "object")))
        (is (= [["POST" "/v1/agents/environments/templates" nil create]
                ["POST" "/v1/agents/environments/templates" nil nil]
                ["GET" "/v1/agents/environments/templates/envtpl_1" nil nil]
                ["POST" "/v1/agents/environments/templates/envtpl_1" nil {"name" nil "packages" {"python" []}}]
                ["GET" "/v1/agents/environments/templates" {"after" "envtpl_0" "limit" "2" "order" "asc"} nil]
                ["GET" "/v1/agents/environments/templates" nil nil]
                ["DELETE" "/v1/agents/environments/templates/envtpl_1" nil nil]]
               (mapv wire @calls)))
        (is (every? #(= "agents=v1" (get-in % [:headers "openai-beta"])) @calls))))))

(deftest environments-templates-retrieve-404-maps-to-not-found
  (with-recording-server
    (constantly {:status 404 :body "{\"error\":{\"message\":\"No such template\"}}"})
    (fn [client _]
      (let [e (try (agents/environments-templates-retrieve client "envtpl_missing") nil (catch Exception e e))]
        (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))
        (is (str/includes? (ex-message e) "environments-templates-retrieve: HTTP 404 No such template"))))))

;; --- vaults and credentials -------------------------------------------------

(def ^:private canned-vault
  "{\"id\":\"vault_1\",\"object\":\"vault\",\"created_at\":0,\"name\":\"team\",\"metadata\":{\"app\":\"docs\"}}")

(def ^:private canned-credential
  (str "{\"id\":\"cred_1\",\"object\":\"vault.credential\",\"vault_id\":\"vault_1\",\"name\":\"gh\","
       "\"created_at\":0,\"updated_at\":0,"
       "\"auth\":{\"type\":\"static_bearer\",\"mcp_server_url\":\"https://mcp.example.com/mcp\"}}"))

(deftest vaults-crud-hits-root-vaults-paths-with-beta-header
  ;; /vaults is at the API root, not under /agents, although the SDK nests it
  ;; at client.beta.agents.vaults — pin it against a future /agents prefix.
  (with-recording-server
    (fn [{:keys [method path]}]
      {:status 200
       :body (cond
               (= "DELETE" method)   "{\"id\":\"vault_1\",\"deleted\":true,\"object\":\"vault.deleted\"}"
               (= "/v1/vaults" path) (if (= "GET" method) (list-page canned-vault) canned-vault)
               :else                 canned-vault)})
    (fn [client calls]
      (is (= "vault_1" (get (agents/vaults-create client {"name" "team" "metadata" {"app" "docs"}}) "id")))
      (is (= "vault" (get (agents/vaults-create client) "object")))
      (is (= "team" (get (agents/vaults-retrieve client "vault_1") "name")))
      (is (= "b" (get (agents/vaults-list client {"after" "vault_0" "limit" 5 "order" :asc}) "last_id")))
      (agents/vaults-list client)
      (is (= "vault.deleted" (get (agents/vaults-delete client "vault_1") "object")))
      (is (= [["POST" "/v1/vaults" nil {"name" "team" "metadata" {"app" "docs"}}]
              ["POST" "/v1/vaults" nil nil]
              ["GET" "/v1/vaults/vault_1" nil nil]
              ["GET" "/v1/vaults" {"after" "vault_0" "limit" "5" "order" "asc"} nil]
              ["GET" "/v1/vaults" nil nil]
              ["DELETE" "/v1/vaults/vault_1" nil nil]]
             (mapv wire @calls)))
      (is (every? #(= "agents=v1" (get-in % [:headers "openai-beta"])) @calls)))))

(deftest vaults-list-sends-a-status-vector-as-bracketed-repeats
  ;; The reference: `status=active` or `status[]=active&status[]=archived`.
  ;; parse-query would collapse the repeats, so compare the raw query.
  (with-recording-server
    (ok (list-page))
    (fn [client calls]
      (agents/vaults-list client {"status" ["active" "archived"]})
      (agents/vaults-credentials-list client "vault_1" {"status" "archived"})
      (let [[vaults creds] @calls
            decode #(java.net.URLDecoder/decode ^String % "UTF-8")]
        (is (= "status[]=active&status[]=archived" (decode (:query vaults))))
        (is (= "/v1/vaults/vault_1/credentials" (:path creds)))
        (is (= "status=archived" (decode (:query creds))))))))

(deftest vaults-credentials-crud-paths-bodies-and-responses
  (with-recording-server
    (fn [{:keys [method path]}]
      {:status 200
       :body (cond
               (= "DELETE" method)
               "{\"id\":\"cred_1\",\"deleted\":true,\"object\":\"vault.credential.deleted\"}"
               (and (= "GET" method) (str/ends-with? path "/credentials"))
               (list-page canned-credential)
               :else canned-credential)})
    (fn [client calls]
      (let [create-auth {"type" "mcp_oauth" "mcp_server_url" "https://mcp.example.com/mcp"
                         "access_token" "placeholder-access"
                         "refresh" {"client_id" "client" "refresh_token" "placeholder-refresh"
                                    "token_endpoint" "https://auth.example.com/token"
                                    "token_endpoint_auth" {"type" "client_secret_post"
                                                           "client_secret" "placeholder-secret"}}}
            rotate-auth {"type" "mcp_oauth" "expires_at" nil
                         "refresh" {"refresh_token" nil "scope" "read"}}]
        (is (= "vault.credential" (get (agents/vaults-credentials-create client "vault_1"
                                         {"name" "gh" "auth" create-auth}) "object")))
        (is (= "gh" (get (agents/vaults-credentials-retrieve client "vault_1" "cred_1") "name")))
        (is (= "cred_1" (get (agents/vaults-credentials-update client "vault_1" "cred_1"
                               {"auth" rotate-auth}) "id")))
        (let [page (agents/vaults-credentials-list client "vault_1" {"limit" 1})]
          (is (= "gh" (get-in page ["data" 0 "name"])))
          (is (= "b" (get page "last_id")))
          (is (true? (get page "has_more"))))
        (agents/vaults-credentials-list client "vault_1")
        (is (true? (get (agents/vaults-credentials-delete client "vault_1" "cred_1") "deleted")))
        (is (= [["POST" "/v1/vaults/vault_1/credentials" nil {"name" "gh" "auth" create-auth}]
                ["GET" "/v1/vaults/vault_1/credentials/cred_1" nil nil]
                ["POST" "/v1/vaults/vault_1/credentials/cred_1" nil {"auth" rotate-auth}]
                ["GET" "/v1/vaults/vault_1/credentials" {"limit" "1"} nil]
                ["GET" "/v1/vaults/vault_1/credentials" nil nil]
                ["DELETE" "/v1/vaults/vault_1/credentials/cred_1" nil nil]]
               (mapv wire @calls))
            "nil in the rotate body reaches the wire as JSON null (clear/keep semantics)")
        (is (every? #(= "agents=v1" (get-in % [:headers "openai-beta"])) @calls))))))

(deftest vaults-credentials-errors-never-carry-the-request-secret
  (with-recording-server
    (constantly {:status 400 :body "{\"error\":{\"message\":\"mcp_server_url must be HTTPS\"}}"})
    (fn [client calls]
      (let [secret "placeholder-bearer-value"
            e      (try (agents/vaults-credentials-create client "vault_1"
                          {"name" "x" "auth" {"type" "static_bearer" "token" secret
                                              "mcp_server_url" "http://insecure"}})
                        nil (catch Exception e e))]
        (is (str/includes? (:body (first @calls)) secret) "the secret was sent")
        (is (= :tools.agents.openai/bad-request-error (:type (ex-data e))))
        (is (str/includes? (ex-message e) "vaults-credentials-create: HTTP 400 mcp_server_url must be HTTPS"))
        (is (not (str/includes? (str (ex-message e) (pr-str (ex-data e))) secret)))))))

;; ---------------------------------------------------------------------------
;; REAL-API saved-agent CRUD round trip — the one test in this file that
;; talks to OpenAI. Skipped (a single passing assertion) unless both
;; OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY are set, so a key merely present in
;; the environment never makes the regular suite hit the network. Agent CRUD runs no inference, so it costs no model
;; tokens. Base URL defaults to https://api.openai.com/v1 regardless of
;; OPENAI_BASE_URL (which script/live_check.clj points at a gateway without
;; /agents); override with OPENAI_AGENTS_BASE_URL. Model: OPENAI_AGENTS_MODEL.
;; ---------------------------------------------------------------------------

(defn- env [k default] (let [v (System/getenv k)] (if (seq v) v default)))

(defn- live-poll
  "Call `f` every `interval-ms` until it returns truthy, up to `timeout-ms`."
  [f interval-ms timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (or (f)
          (if (< (System/currentTimeMillis) deadline)
            (do (Thread/sleep (long interval-ms)) (recur))
            (throw (ex-info "live probe: poll timed out" {:timeout-ms timeout-ms})))))))

(deftest agents-crud-round-trip-against-the-real-api
  (if-let [api-key (and (= "1" (System/getenv "OPENAI_AGENTS_LIVE"))
                       (not-empty (System/getenv "OPENAI_API_KEY")))]
    (let [client  (oai/client {:api-key api-key
                               :base-url (env "OPENAI_AGENTS_BASE_URL" "https://api.openai.com/v1")})
          model   (env "OPENAI_AGENTS_MODEL" "gpt-5.5")
          created (agents/agents-create client {"model" model "name" "clj-tools-agents-live-test"
                                                "metadata" {"probe" "1"}})
          id      (get created "id")]
      (try
        (is (string? id))
        (is (= "agent" (get created "object")))
        (is (= "clj-tools-agents-live-test" (get created "name")))
        (is (= id (get (agents/agents-retrieve client id) "id")))
        (let [updated (agents/agents-update client id {"name" "clj-tools-agents-live-test-2"})]
          (is (= "clj-tools-agents-live-test-2" (get updated "name")))
          (is (= model (get updated "model")) "omitted fields are left unchanged"))
        ;; listing is eventually consistent: a fresh agent shows up after a few seconds
        (let [page (live-poll #(let [p (agents/agents-list client {"limit" 100})]
                                 (when (some (fn [a] (= id (get a "id"))) (get p "data")) p))
                              1000 60000)]
          (is (= "list" (get page "object")))
          (is (some #(= id (get % "id")) (get page "data"))))
        (let [deleted (agents/agents-delete client id)]
          (is (true? (get deleted "deleted")))
          (is (= "agent.deleted" (get deleted "object"))))
        (let [e (try (agents/agents-retrieve client id) nil (catch Exception e e))]
          (is (= :tools.agents.openai/not-found-error (:type (ex-data e)))))
        (catch Exception e
          ;; best-effort cleanup when a step before delete threw
          (try (agents/agents-delete client id) (catch Exception _ nil))
          (throw e))))
    (skipped-live-test "set OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY")))

;; ---------------------------------------------------------------------------
;; REAL-API probe P1 (#19): artifacts and environment files. Same gate and
;; env overrides as the CRUD round trip above. COSTS MONEY: one openai_hosted
;; session and one short turn. Cleanup (cancel + delete, retrying a 409) runs
;; in `finally`. Findings to record in docs/openai-agents.md: whether content
;; arrives inline or as a 3xx (this client does not follow redirects), bytes
;; intact, env-file create on the live environment, token paging.
;; ---------------------------------------------------------------------------

(defn- live-cleanup-session! [client session-id]
  (try (agents/cancel-turn client session-id) (catch Exception _ nil))
  (loop [attempt 1]
    (let [outcome (try (agents/sessions-delete client session-id) :deleted
                       (catch Exception e (:type (ex-data e))))]
      (when (and (= outcome :tools.agents.openai/conflict-error) (< attempt 5))
        (Thread/sleep 2000)
        (recur (inc attempt))))))

(deftest artifacts-and-environment-files-probe-against-the-real-api
  (if-let [api-key (and (= "1" (System/getenv "OPENAI_AGENTS_LIVE"))
                       (not-empty (System/getenv "OPENAI_API_KEY")))]
    (let [client     (oai/client {:api-key api-key
                                  :base-url (env "OPENAI_AGENTS_BASE_URL" "https://api.openai.com/v1")})
          model      (env "OPENAI_AGENTS_MODEL" "gpt-5.5")
          expected   (byte-array (map unchecked-byte [0x70 0x72 0x6f 0x62 0x65 0x2d 0x00 0xff]))
          session    (agents/sessions-create client
                       {"agent" {"model" model "instructions" "Do exactly what is asked; no extra work."}
                        "environment" {"type" "openai_hosted"}
                        "input" (str "Run: mkdir -p /workspace/outputs && "
                                     "printf 'probe-\\000\\377' > /workspace/outputs/p.bin. Reply OK.")})
          session-id (get session "id")]
      (try
        (is (string? session-id))
        (let [env-id (live-poll #(get-in (agents/sessions-retrieve client session-id) ["environment" "id"])
                                1000 120000)]
          ;; Env files need a connected environment: do them while the turn runs.
          (live-poll #(contains? #{"connected" "disconnected" "failed" "expired"}
                                 (get (agents/environments-retrieve client env-id) "status"))
                     1000 180000)
          (let [created (agents/environments-files-create client env-id
                          {"type" "inline" "path" "/workspace/in.txt" "data" (.getBytes "hello" "UTF-8")})]
            (is (= "agent.environment.file" (get created "object")))
            (is (= 5 (get created "size_bytes"))))
          (let [params {"limit" 1 "path" "/workspace"}
                page1  (agents/environments-files-list client env-id params)]
            (is (= "page" (get page1 "object")))
            (is (<= (count (get page1 "data")) 1))
            (when (get page1 "has_more")
              (is (string? (get page1 "next")))
              (let [page2 (agents/environments-files-list client env-id (assoc params "page" (get page1 "next")))]
                (is (= "page" (get page2 "object")))
                (is (not= (get page1 "data") (get page2 "data")))))))
        (let [turn (live-poll #(let [t (agents/latest-root-turn (agents/sessions-turns-list client session-id))]
                                 (when (agents/turn-finished? t) t))
                              2000 300000)]
          (is (= "completed" (get turn "status")) (pr-str (get turn "error")))
          (let [listed   (agents/sessions-artifacts-list client session-id)
                artifact (some #(when (and (= "/workspace/outputs/p.bin" (get % "path"))
                                           (= (get turn "id") (get % "turn_id")))
                                  %)
                               (get listed "data"))
                aid      (get artifact "id")]
            (is (= "list" (get listed "object")))
            (is (some? artifact) (pr-str listed))
            (when aid
              (is (= 8 (get artifact "size_bytes")))
              (is (= artifact (agents/sessions-artifacts-retrieve client session-id aid)))
              ;; A 3xx here (api-status-error) means the API redirects: record it.
              (let [content (agents/sessions-artifacts-content client session-id aid)]
                (is (java.util.Arrays/equals ^bytes expected ^bytes content) (pr-str (vec content))))
              (is (true? (get (agents/sessions-artifacts-delete client session-id aid) "deleted")))
              (let [e (try (agents/sessions-artifacts-retrieve client session-id aid) nil
                           (catch Exception e e))]
                (is (= :tools.agents.openai/not-found-error (:type (ex-data e))))))))
        (finally
          (when session-id (live-cleanup-session! client session-id)))))
    (skipped-live-test "set OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY")))

;; ---------------------------------------------------------------------------
;; :credential-source (#34) — inherited from the openai client
;; ---------------------------------------------------------------------------

(deftest sessions-create-with-credential-source-refreshes-on-401
  (let [auths (atom [])
        {:keys [source fetches]} (rotating-token-cache)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req]
                                  (swap! auths conj [(get (:headers req) "authorization")
                                                     (get (:headers req) "openai-beta")])
                                  (if (= 1 (count @auths))
                                    {:status 401 :body "{\"error\":{\"message\":\"expired\"}}"}
                                    {:status 200 :body (canned-session "sess_1" "in_progress")})))]
    (try
      (let [client  (oai/client {:credential-source source :base-url (base-url port) :max-retries 0})
            session (agents/sessions-create client {"agent" {"model" "m"} "input" "hi"})]
        (is (= "sess_1" (get session "id")))
        (is (= [["Bearer tok-1" "agents=v1"] ["Bearer tok-2" "agents=v1"]] @auths))
        (is (= 2 @fetches)))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; REAL-API streaming probe (#25, P3). Same gate and env overrides as above.
;; COSTS MONEY: one `environment: none` session and two short turns. Covers
;; sessions-create-stream (first turn in the POST response) and
;; sessions-events-stream opened before send-message (the guide's order).
;; ---------------------------------------------------------------------------

(deftest session-event-streaming-against-the-real-api
  (if-let [api-key (and (= "1" (System/getenv "OPENAI_AGENTS_LIVE"))
                       (not-empty (System/getenv "OPENAI_API_KEY")))]
    (let [client     (oai/client {:api-key api-key
                                  :base-url (env "OPENAI_AGENTS_BASE_URL" "https://api.openai.com/v1")})
          model      (env "OPENAI_AGENTS_MODEL" "gpt-5.5")
          session-id (atom nil)]
      (try
        (let [s    (agents/sessions-create-stream client
                     {"agent" {"model" model "instructions" "Reply with exactly: OK"}
                      "environment" {"type" "none"}
                      "input" "Say OK."})
              ;; capture the id from whichever event carries it first, so cleanup never leaks a paid session
              done (agents/await-root-turn s {:on-event #(when-let [id (or (get-in % ["session" "id"])
                                                                            (get % "session_id"))]
                                                           (compare-and-set! session-id nil id))})]
          (is (string? @session-id))
          (is (= "completed" (get-in done ["turn" "status"])) (pr-str done)))
        (when @session-id
          (let [s    (agents/sessions-events-stream client @session-id)
                _    (agents/send-message client @session-id "Say OK again.")
                text (StringBuilder.)
                done (agents/await-root-turn s {:on-event #(some->> (get % "delta") (.append text))})]
            (is (= "completed" (get-in done ["turn" "status"])) (pr-str done))
            (is (str/includes? (str text) "OK") (str text))))
        (finally
          (when @session-id (live-cleanup-session! client @session-id)))))
    (skipped-live-test "set OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY")))

;; ---------------------------------------------------------------------------
;; callable :api-key (#37) — inherited from the openai client, streaming open
;; included. OS-assigned ports.
;; ---------------------------------------------------------------------------

(deftest sessions-create-with-api-key-fn-calls-it-per-attempt
  (let [auths (atom [])
        calls (atom 0)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [req]
                                  (swap! auths conj [(get (:headers req) "authorization")
                                                     (get (:headers req) "openai-beta")])
                                  (if (= 1 (count @auths))
                                    {:status 503 :headers {"retry-after-ms" "1"} :body "{}"}
                                    {:status 200 :body (canned-session "sess_1" "in_progress")})))]
    (try
      (let [client  (oai/client {:api-key #(str "entra-" (swap! calls inc)) :base-url (base-url port)})
            session (agents/sessions-create client {"agent" {"model" "m"} "input" "hi"})]
        (is (= "sess_1" (get session "id")))
        (is (= [["Bearer entra-1" "agents=v1"] ["Bearer entra-2" "agents=v1"]] @auths)))
      (finally (stop!)))))

(deftest sessions-events-stream-open-calls-api-key-fn-per-attempt
  (let [auths (atom [])
        calls (atom 0)
        {:keys [port stop!]}
        (start-server! 0 "/v1/agents/sessions/sess_1/events"
          (fn [req]
            (swap! auths conj (get (:headers req) "authorization"))
            (if (= 1 (count @auths))
              {:status 429 :headers {"retry-after-ms" "1"} :body "{}"}
              {:status 200 :headers sse-headers
               :body (fn [send!] (doseq [f (fixture-frames)] (send! f)))})))]
    (try
      (let [client (oai/client {:api-key #(str "entra-" (swap! calls inc)) :base-url (base-url port)})
            events (into [] (agents/sessions-events-stream client "sess_1"))]
        (is (seq events))
        (is (= ["Bearer entra-1" "Bearer entra-2"] @auths))
        (is (= 2 @calls)))
      (finally (stop!)))))

(deftest sessions-create-with-api-key-fn-401-is-not-retried
  (let [hits  (atom 0)
        calls (atom 0)
        {:keys [port stop!]} (start-server! 0 "/v1/agents/sessions"
                                (fn [_] (swap! hits inc) {:status 401 :body "{}"}))]
    (try
      (let [client (oai/client {:api-key #(str "entra-" (swap! calls inc)) :base-url (base-url port)})
            e      (try (agents/sessions-create client {"agent" {"model" "m"} "input" "hi"}) nil
                        (catch Exception e e))]
        (is (= :tools.agents.openai/authentication-error (:type (ex-data e))))
        (is (= [1 1] [@hits @calls])))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; REAL-API vault CRUD round trip (#49). Same gate and base-URL override as
;; `agents-crud-round-trip-against-the-real-api`; no inference, no model
;; tokens, no credential (so no secret leaves this process). Not yet run.
;; ---------------------------------------------------------------------------

(deftest vaults-crud-round-trip-against-the-real-api
  (if-let [api-key (and (= "1" (System/getenv "OPENAI_AGENTS_LIVE"))
                       (not-empty (System/getenv "OPENAI_API_KEY")))]
    (let [client  (oai/client {:api-key api-key
                               :base-url (env "OPENAI_AGENTS_BASE_URL" "https://api.openai.com/v1")})
          created (agents/vaults-create client {"name" "clj-tools-agents-live-test" "metadata" {"probe" "1"}})
          id      (get created "id")]
      (try
        (is (string? id))
        (is (= "vault" (get created "object")))
        (is (= "clj-tools-agents-live-test" (get created "name")))
        (is (= id (get (agents/vaults-retrieve client id) "id")))
        ;; list consistency is unverified for vaults; poll as agents-list needs
        (let [page (live-poll #(let [p (agents/vaults-list client {"limit" 100 "status" ["active" "archived"]})]
                                 (when (some (fn [v] (= id (get v "id"))) (get p "data")) p))
                              1000 60000)]
          (is (= "list" (get page "object"))))
        (is (= [] (get (agents/vaults-credentials-list client id) "data")))
        (let [deleted (agents/vaults-delete client id)]
          (is (true? (get deleted "deleted")))
          (is (= "vault.deleted" (get deleted "object"))))
        (let [e (try (agents/vaults-retrieve client id) nil (catch Exception e e))]
          (is (= :tools.agents.openai/not-found-error (:type (ex-data e)))))
        (catch Exception e
          (try (agents/vaults-delete client id) (catch Exception _ nil))
          (throw e))))
    (skipped-live-test "set OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY")))

;; ---------------------------------------------------------------------------
;; REAL-API environment template CRUD round trip (#49). Same gate; creates
;; only a template (no session, no environment provisioned, no inference).
;; Not yet run.
;; ---------------------------------------------------------------------------

(deftest environments-templates-crud-round-trip-against-the-real-api
  (if-let [api-key (and (= "1" (System/getenv "OPENAI_AGENTS_LIVE"))
                       (not-empty (System/getenv "OPENAI_API_KEY")))]
    (let [client  (oai/client {:api-key api-key
                               :base-url (env "OPENAI_AGENTS_BASE_URL" "https://api.openai.com/v1")})
          created (agents/environments-templates-create client {"name" "clj-tools-agents-live-test"
                                                                "network" {"access" "disabled"}})
          id      (get created "id")]
      (try
        (is (string? id))
        (is (= "agent.environment.template" (get created "object")))
        (is (= "disabled" (get-in created ["network" "access"])))
        (is (= id (get (agents/environments-templates-retrieve client id) "id")))
        (is (= "clj-tools-agents-live-test-2"
               (get (agents/environments-templates-update client id {"name" "clj-tools-agents-live-test-2"}) "name")))
        (let [page (live-poll #(let [p (agents/environments-templates-list client {"limit" 100})]
                                 (when (some (fn [t] (= id (get t "id"))) (get p "data")) p))
                              1000 60000)]
          (is (= "list" (get page "object"))))
        (let [deleted (agents/environments-templates-delete client id)]
          (is (true? (get deleted "deleted")))
          (is (= "agent.environment.template.deleted" (get deleted "object"))))
        (catch Exception e
          (try (agents/environments-templates-delete client id) (catch Exception _ nil))
          (throw e))))
    (skipped-live-test "set OPENAI_AGENTS_LIVE=1 and OPENAI_API_KEY")))
