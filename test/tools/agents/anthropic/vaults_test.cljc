(ns tools.agents.anthropic.vaults-test
  "Vaults SDK wire contract, exercised on both runtimes with local HTTP."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as v]
            [tools.agents.token :as token]
            [tools.agents.test-support :refer [start-server!]]))

(defn- with-mock [handler f]
  (let [captured (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1" (fn [req]
                                                     (swap! captured conj req)
                                                     (handler req)))]
    (try
      (f (a/client {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0})
         captured)
      (finally (stop!)))))

(defn- query-map [q]
  (into {} (for [kv (when (seq q) (str/split q #"&"))]
             (mapv #(java.net.URLDecoder/decode ^String % "UTF-8") (str/split kv #"=" 2)))))

(defn- ex-of [f] (try (f) nil (catch Exception e e)))

(def vault {"id" "vlt_1" "type" "vault" "display_name" "Tools" "metadata" {}})
(def credential {"id" "vcrd_1" "type" "vault_credential" "vault_id" "vlt_1"
                 "auth" {"type" "static_bearer" "mcp_server_url" "https://mcp.example"}})
(def validation {"type" "vault_credential_validation" "credential_id" "vcrd_1" "vault_id" "vlt_1"
                 "status" "invalid" "has_refresh_token" false "mcp_probe" nil "refresh" nil
                 "validated_at" "2026-10-26T20:00:00Z"})

(def vault-result {:id "vlt_1" :type "vault" :display-name "Tools" :metadata {}})
(def credential-result {:id "vcrd_1" :type "vault_credential" :vault-id "vlt_1"
                        :auth {:type "static_bearer" :mcp-server-url "https://mcp.example"}})
(def validation-result {:type "vault_credential_validation" :credential-id "vcrd_1" :vault-id "vlt_1"
                        :status "invalid" :has-refresh-token false :mcp-probe nil :refresh nil
                        :validated-at "2026-10-26T20:00:00Z"})

(def endpoint-cases
  ;; method/path/body/response read from resources/beta/vaults/*.py at the
  ;; pinned SDK revision in docs/anthropic-vaults.md, not derived from the
  ;; implementation's paths. All thirteen SDK operations are represented.
  [[v/vaults-create [{"display_name" "Tools"}] "POST" "/v1/vaults" {}
    {"display_name" "Tools"} vault vault-result]
   [v/vaults-retrieve ["vlt_1"] "GET" "/v1/vaults/vlt_1" {} nil vault vault-result]
   [v/vaults-update ["vlt_1" {"display_name" nil "metadata" {"remove" nil "keep" "yes"}}]
    "POST" "/v1/vaults/vlt_1" {} {"display_name" nil "metadata" {"remove" nil "keep" "yes"}} vault vault-result]
   [v/vaults-list [{"limit" 2 "page" "p1" "include_archived" false}]
    "GET" "/v1/vaults" {"limit" "2" "page" "p1" "include_archived" "false"} nil
    {"data" [vault] "next_page" nil} {:data [vault-result] :next-page nil}]
   [v/vaults-delete ["vlt_1"] "DELETE" "/v1/vaults/vlt_1" {} nil
    {"id" "vlt_1" "type" "vault_deleted"} {:id "vlt_1" :type "vault_deleted"}]
   [v/vaults-archive ["vlt_1"] "POST" "/v1/vaults/vlt_1/archive" {} nil vault vault-result]
   [v/vaults-credentials-create ["vlt_1" {"auth" {"type" "static_bearer" "token" "secret"
                                                "mcp_server_url" "https://mcp.example"}}]
    "POST" "/v1/vaults/vlt_1/credentials" {}
    {"auth" {"type" "static_bearer" "token" "secret" "mcp_server_url" "https://mcp.example"}} credential credential-result]
   [v/vaults-credentials-retrieve ["vlt_1" "vcrd_1"] "GET" "/v1/vaults/vlt_1/credentials/vcrd_1" {} nil credential credential-result]
   [v/vaults-credentials-update ["vlt_1" "vcrd_1" {"metadata" {"remove" nil}}]
    "POST" "/v1/vaults/vlt_1/credentials/vcrd_1" {} {"metadata" {"remove" nil}} credential credential-result]
   [v/vaults-credentials-list ["vlt_1" {"limit" 3 "include_archived" true}]
    "GET" "/v1/vaults/vlt_1/credentials" {"limit" "3" "include_archived" "true"} nil
    {"data" [credential] "next_page" "p2"} {:data [credential-result] :next-page "p2"}]
   [v/vaults-credentials-delete ["vlt_1" "vcrd_1"] "DELETE" "/v1/vaults/vlt_1/credentials/vcrd_1" {} nil
    {"id" "vcrd_1" "type" "vault_credential_deleted"} {:id "vcrd_1" :type "vault_credential_deleted"}]
   [v/vaults-credentials-archive ["vlt_1" "vcrd_1"] "POST" "/v1/vaults/vlt_1/credentials/vcrd_1/archive" {} nil credential credential-result]
   [v/vaults-credentials-mcp-oauth-validate ["vlt_1" "vcrd_1"] "POST"
    "/v1/vaults/vlt_1/credentials/vcrd_1/mcp_oauth_validate" {} nil validation validation-result]])

(deftest all-sdk-endpoints-with-and-without-request-options
  (let [reply (atom nil)]
    (with-mock
      (fn [_] {:status 200 :headers {"request-id" "req-vault"} :body (a/write-json @reply)})
      (fn [client captured]
        (doseq [[f args method path query body response expected] endpoint-cases
                opts [nil {:workspace-id "wrkspc_1" :headers {"x-extra" "yes"} :query {"extra" "q"}}]]
          (testing (str method " " path " " opts)
            ;; Invalid OAuth verdicts and deletion confirmations are data.
            (reset! reply response)
            (let [result (apply f client (cond-> args opts (conj opts)))
                  req (last @captured)]
              (is (= expected result))
              (is (= "req-vault" (a/request-id result)))
              (is (= method (:method req)))
              (is (= path (:path req)))
              (is (= (merge query (:query opts)) (query-map (:query req))))
              (is (= body (when (seq (:body req)) (a/read-json (:body req)))))
              (is (= v/beta (get-in req [:headers "anthropic-beta"])))
              (is (= "test-key" (get-in req [:headers "x-api-key"])))
              (is (= "2023-06-01" (get-in req [:headers "anthropic-version"])))
              (is (= (:workspace-id opts) (get-in req [:headers "anthropic-workspace-id"])))
              (is (= (get-in opts [:headers "x-extra"]) (get-in req [:headers "x-extra"]))))))))))

(deftest beta-flags-and-workspace-headers-compose
  (with-mock (fn [_] {:status 200 :body "{}"})
    (fn [client captured]
      (doseq [c [client (-> client (dissoc :api-key) (assoc :auth-token "oauth-token"))]]
        (let [c (assoc c :betas ["caller-beta" v/beta]
                       :credential-headers {"anthropic-workspace-id" "profile-workspace"})]
          (v/vaults-list c)
          (is (= "profile-workspace" (get-in (last @captured) [:headers "anthropic-workspace-id"])))
          (v/vaults-list c nil {:workspace-id "selected-workspace"})
          (is (= "selected-workspace" (get-in (last @captured) [:headers "anthropic-workspace-id"])))
          (is (= (str (when (:auth-token c) "oauth-2025-04-20,") "caller-beta," v/beta)
                 (get-in (last @captured) [:headers "anthropic-beta"])))
          (is (= ["caller-beta" v/beta] (:betas c))))))))

(deftest kebab-case-keywords-use-api-field-names-and-preserve-metadata
  (with-mock (fn [_] {:status 200 :body "{}"})
    (fn [client captured]
      ;; The reported create-vault! input, checked after a real HTTP round trip.
      (v/vaults-create client {:display-name "Cookbook demo user"
                              :metadata {"internal_user_id" "u_demo_001" "team" "engineering"}})
      (is (= {"display_name" "Cookbook demo user"
              "metadata" {"internal_user_id" "u_demo_001" "team" "engineering"}}
             (a/read-json (:body (last @captured)))))
      (v/vaults-update client "vlt_1" {:display-name nil
                                      :metadata {:team-name "tools" "old-key" nil}})
      (is (= {"display_name" nil "metadata" {"team-name" "tools" "old-key" nil}}
             (a/read-json (:body (last @captured)))))
      (v/vaults-credentials-create client "vlt_1"
        {:display-name "OAuth" :auth {:type "mcp_oauth" :mcp-server-url "https://mcp.example"
                                     :access-token "secret" :expires-at nil
                                     :refresh {:refresh-token "refresh" :token-endpoint "https://auth.example/token"
                                               :token-endpoint-auth {:type "none"}}}
         "metadata" {:user-label "literal-key"}})
      (is (= {"display_name" "OAuth"
              "auth" {"type" "mcp_oauth" "mcp_server_url" "https://mcp.example"
                      "access_token" "secret" "expires_at" nil
                      "refresh" {"refresh_token" "refresh" "token_endpoint" "https://auth.example/token"
                                 "token_endpoint_auth" {"type" "none"}}}
              "metadata" {"user-label" "literal-key"}}
             (a/read-json (:body (last @captured)))))
      (v/vaults-credentials-update client "vlt_1" "vcrd_1"
        {:auth {:type "environment_variable" :secret-name "TOKEN" :secret-value "secret"
                :networking {:type "limited" :allowed-hosts ["api.example"]}}})
      (is (= {"auth" {"type" "environment_variable" "secret_name" "TOKEN" "secret_value" "secret"
                      "networking" {"type" "limited" "allowed_hosts" ["api.example"]}}}
             (a/read-json (:body (last @captured))))))))

(deftest create-vault-returns-keyword-fields-with-literal-metadata
  (let [wire {"archived_at" nil "created_at" "2026-10-27T06:45:39.661045Z"
              "display_name" "Cookbook demo user" "id" "vlt_demo"
              "metadata" {"internal_user_id" "u_demo_001" "team" "engineering"}
              "type" "vault" "updated_at" "2026-10-27T06:45:39.661045Z"}]
    (with-mock
      (fn [_] {:status 200 :headers {"request-id" "req_demo"} :body (a/write-json wire)})
      (fn [client _]
        (let [result (v/vaults-create client {:display-name "Cookbook demo user"
                                             :metadata {"internal_user_id" "u_demo_001"
                                                        "team" "engineering"}})]
          (is (= {:archived-at nil :created-at "2026-10-27T06:45:39.661045Z"
                  :display-name "Cookbook demo user" :id "vlt_demo"
                  :metadata {"internal_user_id" "u_demo_001" "team" "engineering"}
                  :type "vault" :updated-at "2026-10-27T06:45:39.661045Z"}
                 result))
          (is (= "req_demo" (a/request-id result))))
        (is (= wire (a/read-json (:body (v/vaults-retrieve client "vlt_demo" {:as :response})))))))))

(deftest both-list-all-helpers-page-lazily-and-retain-options
  (doseq [[f path] [[#(v/vaults-list-all %1 %2 %3) "/v1/vaults"]
                    [#(v/vaults-credentials-list-all %1 "vlt_1" %2 %3) "/v1/vaults/vlt_1/credentials"]]
          last-page [{"data" [{"id" "second"}] "next_page" nil}
                     {"data" [{"id" "second"}]}
                     {"data" [] "next_page" "ignored"}]]
    (with-mock
      (fn [req]
        {:status 200 :body (a/write-json
                           (if (= "p2" (get (query-map (:query req)) "page"))
                             last-page {"data" [{"id" "first"}] "next_page" "p2"}))})
      (fn [client captured]
        (let [items (f client {:limit 1 :include-archived true :page "start"}
                       {:workspace-id "w" :query {"page" "override" :include-archived false "extra" "filter"}
                        :as :response})]
          (is (empty? @captured))
          (is (= {:id "first"} (first items)))
          (is (= 1 (count @captured)))
          (is (= (cond-> [{:id "first"}] (seq (get last-page "data")) (conj {:id "second"}))
                 (vec items)))
          (is (= 2 (count @captured)))
          (is (= ["override" "p2"] (mapv #(get (query-map (:query %)) "page") @captured)))
          (doseq [req @captured]
            (is (= path (:path req)))
            (is (= 4 (count (str/split (:query req) #"&"))) "only one page cursor is sent")
            (is (= "false" (get (query-map (:query req)) "include_archived")))
            (is (= "filter" (get (query-map (:query req)) "extra")))
            (is (= "w" (get-in req [:headers "anthropic-workspace-id"])))))))))

(deftest ids-are-encoded-and-invalid-ids-fail-before-transport
  (let [requests (atom [])
        client (with-redefs [a/getenv (constantly nil)] ; an exported ANTHROPIC_BASE_URL must not leak in
                 (a/client {:api-key "k" :http (fn [req] (swap! requests conj req) {:status 200 :body "{}"})}))]
    (v/vaults-credentials-retrieve client "v /?#é" "c /?#é")
    (is (= "https://api.anthropic.com/v1/vaults/v%20%2F%3F%23%C3%A9/credentials/c%20%2F%3F%23%C3%A9"
           (:url (first @requests))))
    (reset! requests [])
    (doseq [[f args] [[v/vaults-retrieve ["v"]] [v/vaults-update ["v" {}]]
                      [v/vaults-delete ["v"]] [v/vaults-archive ["v"]]
                      [v/vaults-credentials-create ["v" {}]] [v/vaults-credentials-list ["v"]]
                      [v/vaults-credentials-retrieve ["v" "c"]]
                      [v/vaults-credentials-update ["v" "c" {}]]
                      [v/vaults-credentials-delete ["v" "c"]]
                      [v/vaults-credentials-archive ["v" "c"]]
                      [v/vaults-credentials-mcp-oauth-validate ["v" "c"]]]
            idx (keep-indexed #(when (string? %2) %1) args)
            bad [nil "" 42 :id]]
      (let [e (ex-of #(apply f client (assoc args idx bad)))]
        (is (= :tools.agents.anthropic.error/invalid-argument (:type (ex-data e))))))
    (is (empty? @requests))))

(deftest auth-variants-and-nulls-pass-through-the-clients-codec
  (let [written (atom []) read-count (atom 0) requests (atom [])
        c (a/client {:api-key "k"
                     :json {:write #(do (swap! written conj %) (a/write-json %))
                            :read #(do (swap! read-count inc) (a/read-json %))}
                     :http (fn [req] (swap! requests conj req) {:status 200 :body (a/write-json credential)})})]
    (doseq [auth [{"type" "static_bearer" "token" "secret" "mcp_server_url" "https://mcp.example"}
                  {"type" "mcp_oauth" "access_token" "secret" "mcp_server_url" "https://mcp.example"
                   "expires_at" nil "refresh" nil}
                  {"type" "environment_variable" "secret_name" "TOKEN" "secret_value" "secret"
                   "networking" {"type" "limited" "allowed_hosts" ["api.example"]}}]]
      (is (= credential-result (v/vaults-credentials-create c "v" {"auth" auth})))
      (is (= {"auth" auth} (last @written))))
    (v/vaults-credentials-update c "v" "c" {"display_name" nil "metadata" nil})
    (is (= {"display_name" nil "metadata" nil} (a/read-json (:body (last @requests)))))
    (is (= 4 @read-count))
    (is (= 4 (count @written)))))

(deftest retry-and-refresh-use-the-shared-transport
  (let [n (atom 0) fetches (atom 0)
        src (token/token-cache {:fetch! #(hash-map :token (str "token-" (swap! fetches inc)))})]
    (with-mock
      (fn [_]
        (case (swap! n inc)
          1 {:status 401 :body "{}"}
          2 {:status 429 :headers {"retry-after" "0"} :body "{}"}
          {:status 200 :body (a/write-json vault)}))
      (fn [client captured]
        (is (= vault-result (v/vaults-create (-> client (dissoc :api-key)
                                        (assoc :credential-source src :max-retries 1))
                                      {"display_name" "Tools"} {:workspace-id "w"})))
        (is (= ["Bearer token-1" "Bearer token-2" "Bearer token-2"]
               (mapv #(get-in % [:headers "authorization"]) @captured)))
        (is (= 1 (count (distinct (map :body @captured)))))
        (doseq [req @captured]
          (is (= "w" (get-in req [:headers "anthropic-workspace-id"])))
          (is (= (str "oauth-2025-04-20," v/beta) (get-in req [:headers "anthropic-beta"]))))))))

(deftest raw-stream-timeouts-and-errors-follow-request-contract
  (let [requests (atom [])
        c (a/client {:api-key "k" :max-retries 0
                     :http (fn [req] (swap! requests conj req)
                             {:status 200 :headers {"request-id" "req"} :body "{}"})})]
    (is (= "{}" (:body (v/vaults-retrieve c "v" {:as :response :timeout-ms nil :connect-timeout-ms 123}))))
    (is (nil? (:timeout-ms (last @requests))))
    (is (= 123 (:connect-timeout-ms (last @requests))))
    (with-open [in ^java.io.InputStream (:body (v/vaults-retrieve c "v" {:as :stream}))]
      (is (= "{}" (String. (.readAllBytes in) "UTF-8"))))
    (let [e (ex-of #(v/vaults-credentials-retrieve
                    (assoc c :http (fn [_] {:status 404 :headers {"request-id" "bad"}
                                           :body "{\"error\":{\"message\":\"missing credential\"}}"})) "v" "c"))]
      (is (= :tools.agents.anthropic.error/not-found (:type (ex-data e))))
      (is (= 404 (:status (ex-data e))))
      (is (= "bad" (get-in (ex-data e) [:headers "request-id"])))
      (is (str/starts-with? (ex-message e) "tools.agents.anthropic.agents/vaults-credentials-retrieve:")))))
