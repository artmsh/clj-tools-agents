(ns tools.agents.anthropic.agents-test
  "tools.agents.anthropic.agents against the shared mock server: method,
   path, query, body and beta header of every resource function, paging,
   the event-send helpers and error typing. Identical assertions on both
   runtimes; no live calls (no Managed Agents access exists yet)."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.test-support :refer [closed-port start-server!]]))

(defn- with-mock
  "Start the mock (route \"/v1\": the JDK server prefix-matches) with
   handler, call (f client captured), stop. captured holds every request."
  ([handler f] (with-mock {} handler f))
  ([client-opts handler f]
   (let [captured (atom [])
         {:keys [port stop!]} (start-server! 0 "/v1" (fn [req] (swap! captured conj req) (handler req)))]
     (try
       (f (a/client (merge {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0}
                           client-opts))
          captured)
       (finally (stop!))))))

(defn- ok [body] (fn [_] {:status 200 :body body}))

(defn- query-pairs
  "Raw query string -> vector of decoded [k v] pairs, in wire order."
  [q]
  (vec (for [kv (when (seq q) (str/split q #"&"))]
         (mapv #(java.net.URLDecoder/decode ^String % "UTF-8") (str/split kv #"=" 2)))))

(defn- query-map [q] (into {} (query-pairs q)))

(defn- ex-of [thunk] (try (thunk) nil (catch Exception e e)))

(defn- body-of [req] (when (seq (:body req)) (a/read-json (:body req))))

;; ---------------------------------------------------------------------------
;; Headers: the beta flag joins the client's own flags
;; ---------------------------------------------------------------------------

(deftest every-request-carries-the-managed-agents-beta-and-version
  (with-mock (ok "{\"id\":\"agent_1\",\"type\":\"agent\",\"version\":1}")
    (fn [client captured]
      (is (= "agent_1" (:id (ma/agents-create client {"name" "n" "model" "claude-opus-5-5"}))))
      (let [h (:headers (first @captured))]
        (is (= "managed-agents-2026-04-01" (get h "anthropic-beta")))
        (is (= "2023-06-01" (get h "anthropic-version")))
        (is (= "test-key" (get h "x-api-key")))))))

(deftest beta-is-comma-joined-with-client-betas-and-the-oauth-flag
  (testing "api key client with its own :betas"
    (with-mock {:betas ["files-api-2025-04-14"]} (ok "{}")
      (fn [client captured]
        (ma/sessions-retrieve client "sesn_1")
        (is (= "files-api-2025-04-14,managed-agents-2026-04-01"
               (get-in (first @captured) [:headers "anthropic-beta"]))))))
  (testing "bearer client keeps oauth-2025-04-20"
    (with-mock {:api-key nil :auth-token "tok"} (ok "{}")
      (fn [client captured]
        (ma/sessions-retrieve client "sesn_1")
        (let [h (:headers (first @captured))]
          (is (= "Bearer tok" (get h "authorization")))
          (is (= "oauth-2025-04-20,managed-agents-2026-04-01" (get h "anthropic-beta")))))))
  (testing "a client that already lists the flag sends it once"
    (with-mock {:betas ["managed-agents-2026-04-01"]} (ok "{}")
      (fn [client captured]
        (ma/agents-list client)
        (is (= "managed-agents-2026-04-01" (get-in (first @captured) [:headers "anthropic-beta"])))))))

;; ---------------------------------------------------------------------------
;; Resources: method, path, query, body
;; ---------------------------------------------------------------------------

(deftest cookbook-agent-accepts-kebab-case-fields-and-returns-keywords
  (let [wire {"name" "cookbook-operate"
              "metadata" {"anthropic_cookbook" "claude-cookbooks/cma-operate-in-production"}
              "model" "claude-sonnet-5-5"
              "system" "You navigate GitHub repositories on behalf of the logged-in user."
              "mcp_servers" [{"type" "url" "name" "github" "url" "https://api.githubcopilot.com/mcp/"}]
              "tools" [{"type" "mcp_toolset" "mcp_server_name" "github"
                        "default_config" {"enabled" true "permission_policy" {"type" "always_allow"}}}]}
        response (assoc wire "id" "agent_demo" "created_at" "2026-10-27T06:54:34Z")
        expected {:id "agent_demo" :created-at "2026-10-27T06:54:34Z" :name "cookbook-operate"
                  :metadata {"anthropic_cookbook" "claude-cookbooks/cma-operate-in-production"}
                  :model "claude-sonnet-5-5"
                  :system "You navigate GitHub repositories on behalf of the logged-in user."
                  :mcp-servers [{:type "url" :name "github" :url "https://api.githubcopilot.com/mcp/"}]
                  :tools [{:type "mcp_toolset" :mcp-server-name "github"
                           :default-config {:enabled true :permission-policy {:type "always_allow"}}}]}]
    (with-mock
      (fn [_] {:status 200 :headers {"request-id" "req_agent"} :body (a/write-json response)})
      (fn [client captured]
        (let [result (ma/agents-create client
                       {:name "cookbook-operate"
                        :metadata {"anthropic_cookbook" "claude-cookbooks/cma-operate-in-production"}
                        :model "claude-sonnet-5-5"
                        :system "You navigate GitHub repositories on behalf of the logged-in user."
                        :mcp-servers [{"type" "url" "name" "github" "url" "https://api.githubcopilot.com/mcp/"}]
                        :tools [{"type" "mcp_toolset" "mcp_server_name" "github"
                                 "default_config" {"enabled" true "permission_policy" {"type" "always_allow"}}}]})]
          (is (= wire (body-of (first @captured))))
          (is (= expected result))
          (is (= "req_agent" (a/request-id result))))
        ;; Equivalent all-keyword nested options also work on updates.
        (ma/agents-update client "agent_demo"
          {:mcp-servers [{:type "url" :name "github" :url "https://api.githubcopilot.com/mcp/"}]
           :tools [{:type "mcp_toolset" :mcp-server-name "github"
                    :default-config {:enabled true :permission-policy {:type "always_allow"}}}]})
        (is (= (select-keys wire ["mcp_servers" "tools"]) (body-of (last @captured))))))))

(deftest agent-tool-schema-and-metadata-keys-remain-literal
  (let [schema {"type" "object"
                "properties" {"repo-name" {"type" "string"} "issue_id" {"type" "integer"}}
                "required" ["repo-name" "issue_id"]}
        wire {"metadata" {"team-name" "engineering"}
              "tools" [{"type" "custom" "name" "lookup" "description" "Find an issue"
                        "input_schema" schema}]}]
    (with-mock (ok (a/write-json wire))
      (fn [client captured]
        (let [result (ma/agents-update client "agent_1"
                       {:metadata {:team-name "engineering"}
                        :tools [{:type "custom" :name "lookup" :description "Find an issue"
                                 :input-schema {:type "object"
                                                :properties {:repo-name {:type "string"}
                                                             :issue_id {:type "integer"}}
                                                :required ["repo-name" "issue_id"]}}]})]
          (is (= wire (body-of (first @captured))))
          (is (= {"team-name" "engineering"} (:metadata result)))
          (is (= schema (get-in result [:tools 0 :input-schema]))))))))

(deftest agent-and-version-pagination-keeps-keyword-results-and-filters
  (doseq [[f path] [[#(ma/agents-list-all % {:include-archived false :limit 1}) "/v1/agents"]
                    [#(ma/agents-versions-list-all % "agent_1" {:limit 1}) "/v1/agents/agent_1/versions"]]]
    (with-mock
      (fn [req]
        {:status 200 :body (if (= "p2" (get (query-map (:query req)) "page"))
                            "{\"data\":[{\"id\":\"agent_2\",\"created_at\":\"later\"}]}"
                            "{\"data\":[{\"id\":\"agent_1\",\"created_at\":\"earlier\"}],\"next_page\":\"p2\"}")})
      (fn [client captured]
        (let [items (f client)]
          (is (empty? @captured))
          (is (= {:id "agent_1" :created-at "earlier"} (first items)))
          (is (= 1 (count @captured)))
          (is (= [{:id "agent_1" :created-at "earlier"} {:id "agent_2" :created-at "later"}] (vec items)))
          (is (= 2 (count @captured)))
          (is (every? #(= path (:path %)) @captured))
          (is (= "p2" (get (query-map (:query (last @captured))) "page")))
          (when (= "/v1/agents" path)
            (is (every? #(= "false" (get (query-map (:query %)) "include_archived")) @captured))))))))

(deftest session-create-converts-keywords-and-preserves-metadata
  (let [wire {"environment_id" "env_1"
              "agent" {"type" "agent" "id" "agent_1" "version" 2}
              "vault_ids" ["vlt_1"] "title" "Operate demo"
              "metadata" {"internal_user_id" "u_demo_001" "team-name" "engineering"}
              "initial_events" [{"type" "user.message" "content" [{"type" "text" "text" "Hello"}]}]
              "budget" {"type" "limit" "max_list_cost" {"amount" "125" "currency" "USD"}}}]
    (with-mock
      (fn [_] {:status 200 :headers {"request-id" "req_session"}
               :body (a/write-json (assoc wire "id" "sesn_1" "status" "running" "created_at" "now"))})
      (fn [client captured]
        (let [result (ma/sessions-create client
                       {:environment-id "env_1"
                        :agent {"type" "agent" "id" "agent_1" "version" 2}
                        :vault-ids ["vlt_1"] :title "Operate demo"
                        :metadata {"internal_user_id" "u_demo_001" :team-name "engineering"}
                        :initial-events [{:type "user.message" :content [{:type "text" :text "Hello"}]}]
                        :budget {:type "limit" :max-list-cost {:amount "125" :currency "USD"}}})]
          (is (= wire (body-of (first @captured))))
          (is (= {:id "sesn_1" :status "running" :created-at "now"
                  :environment-id "env_1" :vault-ids ["vlt_1"] :title "Operate demo"
                  :agent {:type "agent" :id "agent_1" :version 2}
                  :metadata (get wire "metadata")
                  :initial-events [{:type "user.message" :content [{:type "text" :text "Hello"}]}]
                  :budget {:type "limit" :max-list-cost {:amount "125" :currency "USD"}}}
                 result))
          (is (= "req_session" (a/request-id result))))))))

(deftest session-agent-overrides-convert-fields-and-preserve-tool-schemas
  (let [schema {"type" "object" "properties" {"repo-name" {"type" "string"}}
                "required" ["repo-name"]}
        wire {"agent" {"mcp_servers" [{"type" "url" "name" "github" "url" "https://example.com/mcp"}]
                       "tools" [{"type" "custom" "name" "lookup" "input_schema" schema "output_schema" schema}]}}]
    (with-mock (ok (a/write-json wire))
      (fn [client captured]
        (let [result (ma/sessions-update client "sesn_1"
                       {:agent {:mcp-servers [{:type "url" :name "github" :url "https://example.com/mcp"}]
                                :tools [{:type "custom" :name "lookup"
                                         :input-schema schema :output-schema schema}]}})]
          (is (= wire (body-of (first @captured))))
          (is (= "github" (get-in result [:agent :mcp-servers 0 :name])))
          (is (= schema (get-in result [:agent :tools 0 :input-schema])))
          (is (= schema (get-in result [:agent :tools 0 :output-schema]))))))))

(deftest resource-functions-hit-the-documented-endpoints
  (let [cases
        [["agents-create"        #(ma/agents-create % {"name" "n" "model" "claude-opus-5-5"})
          "POST" "/v1/agents" nil {"name" "n" "model" "claude-opus-5-5"}]
         ["agents-retrieve"      #(ma/agents-retrieve % "agent_1")
          "GET" "/v1/agents/agent_1" nil nil]
         ["agents-retrieve v"    #(ma/agents-retrieve % "agent_1" {"version" 2})
          "GET" "/v1/agents/agent_1" {"version" "2"} nil]
         ["agents-update"        #(ma/agents-update % "agent_1" {"version" 1 "system" "s"})
          "POST" "/v1/agents/agent_1" nil {"version" 1 "system" "s"}]
         ["agents-list"          #(ma/agents-list % {"limit" 5 "include_archived" true})
          "GET" "/v1/agents" {"limit" "5" "include_archived" "true"} nil]
         ["agents-versions-list" #(ma/agents-versions-list % "agent_1")
          "GET" "/v1/agents/agent_1/versions" nil nil]
         ["agents-archive"       #(ma/agents-archive % "agent_1")
          "POST" "/v1/agents/agent_1/archive" nil nil]
         ["environments-create"  #(ma/environments-create % {"name" "e" "config" {"type" "cloud"}})
          "POST" "/v1/environments" nil {"name" "e" "config" {"type" "cloud"}}]
         ["environments-retrieve" #(ma/environments-retrieve % "env_1")
          "GET" "/v1/environments/env_1" nil nil]
         ["environments-update"  #(ma/environments-update % "env_1" {"name" "e2"})
          "POST" "/v1/environments/env_1" nil {"name" "e2"}]
         ["environments-list"    #(ma/environments-list % {"limit" 1})
          "GET" "/v1/environments" {"limit" "1"} nil]
         ["environments-delete"  #(ma/environments-delete % "env_1")
          "DELETE" "/v1/environments/env_1" nil nil]
         ["environments-archive" #(ma/environments-archive % "env_1")
          "POST" "/v1/environments/env_1/archive" nil nil]
         ["sessions-create"      #(ma/sessions-create % {"agent" "agent_1" "environment_id" "env_1"})
          "POST" "/v1/sessions" nil {"agent" "agent_1" "environment_id" "env_1"}]
         ["sessions-retrieve"    #(ma/sessions-retrieve % "sesn_1")
          "GET" "/v1/sessions/sesn_1" nil nil]
         ["sessions-update"      #(ma/sessions-update % "sesn_1" {"budget" nil})
          "POST" "/v1/sessions/sesn_1" nil {"budget" nil}]
         ["sessions-list"        #(ma/sessions-list % {"agent_id" "agent_1" "limit" 1})
          "GET" "/v1/sessions" {"agent_id" "agent_1" "limit" "1"} nil]
         ["sessions-archive"     #(ma/sessions-archive % "sesn_1")
          "POST" "/v1/sessions/sesn_1/archive" nil nil]
         ["sessions-delete"      #(ma/sessions-delete % "sesn_1")
          "DELETE" "/v1/sessions/sesn_1" nil nil]
         ["sessions-events-list" #(ma/sessions-events-list % "sesn_1")
          "GET" "/v1/sessions/sesn_1/events" {"beta" "true"} nil]
         ["sessions-events-send" #(ma/sessions-events-send % "sesn_1" {"events" [{"type" "user.interrupt"}]})
          "POST" "/v1/sessions/sesn_1/events" {"beta" "true"} {"events" [{"type" "user.interrupt"}]}]]]
    (doseq [[label f method path query body] cases]
      (testing label
        (with-mock (ok "{\"id\":\"x\"}")
          (fn [client captured]
            (is (= (if (or (str/starts-with? label "agents-")
                           (and (str/starts-with? label "sessions-")
                                (not (str/starts-with? label "sessions-events-"))))
                     {:id "x"} {"id" "x"})
                   (f client)))
            (let [req (first @captured)]
              (is (= 1 (count @captured)))
              (is (= method (:method req)))
              (is (= path (:path req)))
              (is (= query (when (:query req) (query-map (:query req)))))
              (is (= body (body-of req)))
              (is (= "managed-agents-2026-04-01" (get-in req [:headers "anthropic-beta"]))))))))))

(deftest events-list-sends-types-as-bracket-array
  (with-mock (ok "{\"data\":[],\"next_page\":null}")
    (fn [client captured]
      (ma/sessions-events-list client "sesn_1" {"types" ["agent.tool_use" "agent.tool_result"] "order" "desc"})
      (let [pairs (query-pairs (:query (first @captured)))]
        (is (= [["types[]" "agent.tool_use"] ["types[]" "agent.tool_result"]]
               (filterv #(= "types[]" (first %)) pairs)))
        (is (= {"order" "desc" "beta" "true"} (dissoc (into {} pairs) "types[]")))))))

(deftest sessions-list-sends-statuses-as-bracket-array
  (with-mock (ok "{\"data\":[],\"next_page\":null}")
    (fn [client captured]
      (ma/sessions-list client {"statuses" ["idle" "running"]})
      (is (= [["statuses[]" "idle"] ["statuses[]" "running"]] (query-pairs (:query (first @captured))))))))

(deftest ids-are-url-encoded-into-one-path-segment
  (with-mock (ok "{}")
    (fn [client captured]
      (ma/sessions-retrieve client "a/b?c d")
      (let [req (first @captured)]
        ;; httpkit reports the raw path, the JDK server the decoded one
        (is (contains? #{"/v1/sessions/a%2Fb%3Fc%20d" "/v1/sessions/a/b?c d"} (:path req)))
        (is (nil? (:query req)) "a ? in the id never starts a query string")))))

(deftest empty-or-non-string-id-throws-before-any-request
  (let [client (a/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port))})]
    (doseq [[label thunk] [["agents-retrieve ''"     #(ma/agents-retrieve client "")]
                           ["environments-delete nil" #(ma/environments-delete client nil)]
                           ["sessions-delete 42"     #(ma/sessions-delete client 42)]
                           ["send-message ''"        #(ma/send-message client "" "hi")]]]
      (testing label
        (let [e (ex-of thunk)]
          (is (= :tools.agents.anthropic.error/invalid-argument (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/")))))))

(deftest http-errors-are-typed-by-the-anthropic-transport
  (with-mock (fn [_] {:status 404 :body "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"no such session\"}}"})
    (fn [client _]
      (let [e (ex-of #(ma/sessions-retrieve client "sesn_x"))]
        (is (= :tools.agents.anthropic.error/not-found (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/sessions-retrieve: HTTP 404"))
        (is (str/includes? (ex-message e) "no such session"))))))

;; ---------------------------------------------------------------------------
;; Paging: next_page -> page
;; ---------------------------------------------------------------------------

(deftest list-all-follows-next-page-lazily
  (with-mock
    (fn [req]
      (case (get (query-map (:query req)) "page")
        nil      {:status 200 :body "{\"data\":[{\"id\":\"s1\"},{\"id\":\"s2\"}],\"next_page\":\"p2\"}"}
        "p2"     {:status 200 :body "{\"data\":[{\"id\":\"s3\"}],\"next_page\":null}"}))
    (fn [client captured]
      (let [s (ma/sessions-list-all client {:limit 2 :agent-id "agent_1" :include-archived false})]
        (is (empty? @captured) "nothing is fetched until realized")
        (is (= ["s1"] (map :id (take 1 s))))
        (is (= 1 (count @captured)))
        (is (= ["s1" "s2" "s3"] (map :id s)))
        (is (= 2 (count @captured)))
        (is (= {"limit" "2" "agent_id" "agent_1" "include_archived" "false"}
               (query-map (:query (first @captured)))))
        (is (= {"limit" "2" "agent_id" "agent_1" "include_archived" "false" "page" "p2"}
               (query-map (:query (second @captured)))))))))

(deftest events-list-all-keeps-beta-and-filters-on-every-page
  (with-mock
    (fn [req]
      (if (= "c1" (get (query-map (:query req)) "page"))
        {:status 200 :body "{\"data\":[{\"id\":\"e2\"}]}"}
        {:status 200 :body "{\"data\":[{\"id\":\"e1\"}],\"next_page\":\"c1\"}"}))
    (fn [client captured]
      (is (= ["e1" "e2"] (map #(get % "id") (ma/sessions-events-list-all client "sesn_1" {"order" "asc"}))))
      (is (= {"order" "asc" "page" "c1" "beta" "true"} (query-map (:query (second @captured))))))))

(deftest list-all-stops-on-an-empty-page-even-with-a-cursor
  (with-mock (ok "{\"data\":[],\"next_page\":\"again\"}")
    (fn [client captured]
      (is (empty? (ma/agents-list-all client)))
      (is (= 1 (count @captured))))))

(deftest list-all-ends-on-a-page-without-a-next-page-key
  ;; Seen live (llm-gateway.example, 2026-10-20): agents and sessions pages carry no
  ;; "next_page" key at all, environments send "next_page" null.
  (with-mock (ok "{\"data\":[{\"id\":\"agent_011CZz4CXTFNuadzTau7z2qn\",\"type\":\"agent\",\"version\":2}]}")
    (fn [client captured]
      (is (= ["agent_011CZz4CXTFNuadzTau7z2qn"] (map :id (ma/agents-list-all client {"limit" 2}))))
      (is (= 1 (count @captured))))))

(deftest every-list-all-pages-its-own-endpoint
  (doseq [[label f path expected] [["agents"       #(ma/agents-list-all %)                    "/v1/agents" [{:id "x"}]]
                                   ["versions"     #(ma/agents-versions-list-all % "agent_1") "/v1/agents/agent_1/versions" [{:id "x"}]]
                                   ["environments" #(ma/environments-list-all %)              "/v1/environments" [{"id" "x"}]]]]
    (testing label
      (with-mock (ok "{\"data\":[{\"id\":\"x\"}],\"next_page\":null}")
        (fn [client captured]
          (is (= expected (f client)))
          (is (= path (:path (first @captured)))))))))

;; ---------------------------------------------------------------------------
;; Event-send helpers
;; ---------------------------------------------------------------------------

(defn- sent-events [helper]
  (let [out (atom nil)]
    (with-mock (ok "{\"data\":[]}")
      (fn [client captured]
        (helper client)
        (let [req (first @captured)]
          (is (= "/v1/sessions/sesn_1/events" (:path req)))
          (is (= {"beta" "true"} (query-map (:query req))))
          (reset! out (get (body-of req) "events")))))
    @out))

(deftest send-message-wraps-text-in-a-text-block
  (is (= [{"type" "user.message" "content" [{"type" "text" "text" "hi"}]}]
         (sent-events #(ma/send-message % "sesn_1" "hi"))))
  (is (= [{"type" "user.message" "content" [{"type" "image" "source" {"type" "url" "url" "u"}}]}]
         (sent-events #(ma/send-message % "sesn_1" [{"type" "image" "source" {"type" "url" "url" "u"}}])))
      "content blocks pass through"))

(deftest interrupt-alone-or-with-a-redirect
  (is (= [{"type" "user.interrupt"}] (sent-events #(ma/interrupt % "sesn_1"))))
  (is (= [{"type" "user.interrupt"}
          {"type" "user.message" "content" [{"type" "text" "text" "Instead, fix line 42."}]}]
         (sent-events #(ma/interrupt % "sesn_1" "Instead, fix line 42.")))))

(deftest send-custom-tool-result-shapes
  (is (= [{"type" "user.custom_tool_result" "custom_tool_use_id" "sevt_1"
           "content" [{"type" "text" "text" "42"}]}]
         (sent-events #(ma/send-custom-tool-result % "sesn_1" {:custom-tool-use-id "sevt_1" :content "42"}))))
  (is (= [{"type" "user.custom_tool_result" "custom_tool_use_id" "sevt_2"
           "content" [{"type" "text" "text" "boom"}] "is_error" true}]
         (sent-events #(ma/send-custom-tool-result % "sesn_1" {:custom-tool-use-id "sevt_2" :content "boom"
                                                               :is-error true}))))
  (is (= [{"type" "user.custom_tool_result" "custom_tool_use_id" "sevt_3"}]
         (sent-events #(ma/send-custom-tool-result % "sesn_1" {:custom-tool-use-id "sevt_3"})))))

(deftest confirm-tool-allow-by-default-and-deny-with-message
  (is (= [{"type" "user.tool_confirmation" "tool_use_id" "sevt_1" "result" "allow"}]
         (sent-events #(ma/confirm-tool % "sesn_1" {:tool-use-id "sevt_1"}))))
  (is (= [{"type" "user.tool_confirmation" "tool_use_id" "sevt_2" "result" "deny" "deny_message" "not in prod"}]
         (sent-events #(ma/confirm-tool % "sesn_1" {:tool-use-id "sevt_2" :result :deny :deny-message "not in prod"})))))
