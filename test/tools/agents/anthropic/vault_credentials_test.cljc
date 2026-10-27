(ns tools.agents.anthropic.vault-credentials-test
  "Vault credential SDK contract against a local HTTP server on both runtimes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.test-support :refer [start-server!]]))

(defn- with-mock [client-opts handler f]
  (let [captured (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1" (fn [req] (swap! captured conj req) (handler req)))]
    (try
      (f (a/client (merge {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0}
                          client-opts)) captured)
      (finally (stop!)))))

(defn- query-map [q]
  (into {} (for [kv (when (seq q) (str/split q #"&"))]
             (mapv #(java.net.URLDecoder/decode ^String % "UTF-8") (str/split kv #"=" 2)))))

(defn- ex-of [thunk] (try (thunk) nil (catch Exception e e)))

(def ^:private credential
  {"id" "vcrd_1" "vault_id" "vlt_1" "type" "vault_credential"
   "auth" {"type" "static_bearer" "mcp_server_url" "https://mcp.example.com"}
   "display_name" nil "metadata" {} "archived_at" nil})

(def ^:private auths
  [{"type" "static_bearer" "token" "test-token" "mcp_server_url" "https://mcp.example.com"}
   {"type" "mcp_oauth" "access_token" "test-access" "mcp_server_url" "https://mcp.example.com"
    "refresh" {"client_id" "test-client" "refresh_token" "test-refresh"
               "token_endpoint" "https://auth.example.com/token" "token_endpoint_auth" {"type" "none"}}}
   {"type" "environment_variable" "secret_name" "TEST_KEY" "secret_value" "test-secret"
    "networking" {"type" "limited" "allowed_hosts" ["api.example.com"]}}])

(def ^:private credential-result
  {:id "vcrd_1" :vault-id "vlt_1" :type "vault_credential"
   :auth {:type "static_bearer" :mcp-server-url "https://mcp.example.com"}
   :display-name nil :metadata {} :archived-at nil})

(defn- resource-cases [opts]
  [["create" #(ma/vaults-credentials-create % "vlt_1" {"auth" (first auths) "display_name" "test"} opts)
    "POST" "" nil {"auth" (first auths) "display_name" "test"} credential credential-result]
   ["retrieve" #(ma/vaults-credentials-retrieve % "vlt_1" "vcrd_1" opts)
    "GET" "/vcrd_1" nil nil credential credential-result]
   ["update" #(ma/vaults-credentials-update % "vlt_1" "vcrd_1"
                                           {"display_name" nil "metadata" {"old" nil "new" "value"}} opts)
    "POST" "/vcrd_1" nil {"display_name" nil "metadata" {"old" nil "new" "value"}} credential credential-result]
   ["list" #(ma/vaults-credentials-list % "vlt_1" {"include_archived" false "limit" 2 "page" "cursor"} opts)
    "GET" "" {"include_archived" "false" "limit" "2" "page" "cursor"} nil
    {"data" [credential] "next_page" nil} {:data [credential-result] :next-page nil}]
   ["delete" #(ma/vaults-credentials-delete % "vlt_1" "vcrd_1" opts)
    "DELETE" "/vcrd_1" nil nil {"id" "vcrd_1" "type" "vault_credential_deleted"}
    {:id "vcrd_1" :type "vault_credential_deleted"}]
   ["archive" #(ma/vaults-credentials-archive % "vlt_1" "vcrd_1" opts)
    "POST" "/vcrd_1/archive" nil nil (assoc credential "archived_at" "2026-10-26T18:00:00Z")
    (assoc credential-result :archived-at "2026-10-26T18:00:00Z")]
   ["mcp-oauth-validate" #(ma/vaults-credentials-mcp-oauth-validate % "vlt_1" "vcrd_1" opts)
    "POST" "/vcrd_1/mcp_oauth_validate" nil nil
    {"type" "vault_credential_validation" "credential_id" "vcrd_1" "vault_id" "vlt_1"
     "has_refresh_token" true "status" "valid" "mcp_probe" nil "refresh" nil
     "validated_at" "2026-10-26T18:00:00Z"}
    {:type "vault_credential_validation" :credential-id "vcrd_1" :vault-id "vlt_1"
     :has-refresh-token true :status "valid" :mcp-probe nil :refresh nil
     :validated-at "2026-10-26T18:00:00Z"}]])

(deftest resource-contracts-and-workspace-selection
  (doseq [opts [nil {:workspace-id "wrkspc_selected"}]
          [label call method suffix query body response expected] (resource-cases opts)]
    (testing (str label " " opts)
      (with-mock {}
        (fn [_] {:status 200 :headers {"request-id" "req_vault"} :body (a/write-json response)})
        (fn [client captured]
          ;; credential-headers normally comes from the profile; set it on
          ;; the record explicitly, as client doesn't accept it as an option.
          (let [result (call (assoc client :credential-headers {"anthropic-workspace-id" "wrkspc_profile"}))
                req (first @captured)]
            (is (= expected result))
            (is (= "req_vault" (a/request-id result)))
            (is (= 1 (count @captured)))
            (is (= method (:method req)))
            (is (= (str "/v1/vaults/vlt_1/credentials" suffix) (:path req)))
            (is (= query (when (:query req) (query-map (:query req)))))
            (is (= body (when (seq (:body req)) (a/read-json (:body req)))))
            (is (= "managed-agents-2026-04-01" (get-in req [:headers "anthropic-beta"])))
            (is (= "2023-06-01" (get-in req [:headers "anthropic-version"])))
            (is (= "test-key" (get-in req [:headers "x-api-key"])))
            (is (= (or (:workspace-id opts) "wrkspc_profile")
                   (get-in req [:headers "anthropic-workspace-id"])))))))))

(deftest auth-configurations-pass-through-create-and-update
  (with-mock {} (fn [_] {:status 200 :body (a/write-json credential)})
    (fn [client captured]
      (doseq [auth auths
              call [#(ma/vaults-credentials-create client "vlt_1" %)
                    #(ma/vaults-credentials-update client "vlt_1" "vcrd_1" %)]]
        (call {"auth" auth})
        (is (= {"auth" auth} (a/read-json (:body (last @captured)))))))))

(deftest defaults-keep-oauth-and-caller-betas-without-adding-a-workspace
  (with-mock {:api-key nil :auth-token "test-bearer"
              :betas ["other-beta" ma/beta]} (fn [_] {:status 200 :body "{}"})
    (fn [client captured]
      (ma/vaults-credentials-retrieve client "vlt_1" "vcrd_1")
      (let [headers (:headers (first @captured))]
        (is (= "Bearer test-bearer" (get headers "authorization")))
        (is (= "oauth-2025-04-20,other-beta,managed-agents-2026-04-01" (get headers "anthropic-beta")))
        (is (nil? (get headers "anthropic-workspace-id")))))))

(deftest credential-pagination-is-lazy-and-preserves-filters-and-workspace
  (with-mock {}
    (fn [req]
      {:status 200 :body (a/write-json
                         (if (= "next cursor" (get (query-map (:query req)) "page"))
                           {"data" [(assoc credential "id" "vcrd_2")]} ; missing next_page ends paging
                           {"data" [credential] "next_page" "next cursor"}))})
    (fn [client captured]
      (let [items (ma/vaults-credentials-list-all client "vlt_1"
                                                {:page "start" :include_archived true :limit 1}
                                                {:workspace-id "wrkspc_selected"})]
        (is (empty? @captured))
        (is (= [credential-result] (vec (take 1 items))))
        (is (= 1 (count @captured)))
        (is (= ["vcrd_1" "vcrd_2"] (mapv :id items))))
      (is (= 2 (count @captured)))
      (is (= [{"page" "start" "include_archived" "true" "limit" "1"}
              {"page" "next cursor" "include_archived" "true" "limit" "1"}]
             (mapv #(query-map (:query %)) @captured)))
      (is (every? #(= "/v1/vaults/vlt_1/credentials" (:path %)) @captured))
      (is (every? #(= "wrkspc_selected" (get-in % [:headers "anthropic-workspace-id"])) @captured)))))

(deftest list-defaults-and-empty-page-termination
  (with-mock {} (fn [_] {:status 200 :body "{\"data\":[],\"next_page\":\"again\"}"})
    (fn [client captured]
      (is (= {:data [] :next-page "again"} (ma/vaults-credentials-list client "vlt_1")))
      (is (empty? (ma/vaults-credentials-list-all client "vlt_1")))
      (is (= 2 (count @captured)))
      (is (every? #(nil? (:query %)) @captured)))))

(deftest both-ids-are-encoded-as-single-path-segments
  (with-mock {} (fn [_] {:status 200 :body "{}"})
    (fn [client captured]
      (ma/vaults-credentials-retrieve client "v/a? b" "c/d? e")
      (let [req (first @captured)]
        ;; httpkit reports the raw path; the JDK server reports the decoded one.
        (is (contains? #{"/v1/vaults/v%2Fa%3F%20b/credentials/c%2Fd%3F%20e"
                         "/v1/vaults/v/a? b/credentials/c/d? e"} (:path req)))
        (is (nil? (:query req)))))))

(deftest invalid-ids-fail-before-http-for-every-resource
  (let [requests (atom [])
        client (a/client {:api-key "test-key" :http #(do (swap! requests conj %) {:status 200 :body "{}"})})]
    (doseq [bad [nil "" 42]
            [label call] [["create vault" #(ma/vaults-credentials-create client bad {})]
                          ["list vault" #(ma/vaults-credentials-list client bad)]
                          ["retrieve vault" #(ma/vaults-credentials-retrieve client bad "c")]
                          ["retrieve credential" #(ma/vaults-credentials-retrieve client "v" bad)]
                          ["update vault" #(ma/vaults-credentials-update client bad "c" {})]
                          ["update credential" #(ma/vaults-credentials-update client "v" bad {})]
                          ["delete vault" #(ma/vaults-credentials-delete client bad "c")]
                          ["delete credential" #(ma/vaults-credentials-delete client "v" bad)]
                          ["archive vault" #(ma/vaults-credentials-archive client bad "c")]
                          ["archive credential" #(ma/vaults-credentials-archive client "v" bad)]
                          ["validate vault" #(ma/vaults-credentials-mcp-oauth-validate client bad "c")]
                          ["validate credential" #(ma/vaults-credentials-mcp-oauth-validate client "v" bad)]]]
      (testing (str label " " (pr-str bad))
        (let [e (ex-of call)]
          (is (= :tools.agents.anthropic.error/invalid-argument (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/vaults-credentials-")))))
    (is (empty? @requests))))

(deftest http-errors-use-the-anthropic-contract
  (with-mock {} (fn [_] {:status 404 :body "{\"error\":{\"message\":\"no such credential\"}}"})
    (fn [client _]
      (let [e (ex-of #(ma/vaults-credentials-retrieve client "vlt_1" "missing"))]
        (is (= :tools.agents.anthropic.error/not-found (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/vaults-credentials-retrieve: HTTP 404"))
        (is (str/includes? (ex-message e) "no such credential"))))))
