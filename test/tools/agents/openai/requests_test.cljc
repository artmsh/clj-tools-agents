(ns tools.agents.openai.requests-test
  "What reaches the API and what comes back, for request! and the resource
   functions built on it: bodies, methods, status errors, retries by status.
   A fake :http where the request map is enough, a loopback server where the
   bytes matter."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.credentials :as creds]
            [tools.agents.openai.embeddings :as embeddings]
            [tools.agents.openai.files :as files]
            [tools.agents.openai.fine-tuning :as ft]
            [tools.agents.openai.images :as images]
            [tools.agents.openai.realtime :as realtime]
            [tools.agents.test-support :refer [closed-port recording-http start-abort-server! start-raw-server! start-server!]]
            [tools.agents.token :as token]))

(defn- caught [f] (try (f) nil (catch Exception e e)))

(defn- fake
  "{:client :calls}: a client whose every answer is `answer`, a response map
   or a fn of the request. An exported OPENAI_ORG_ID must not leak in."
  [answer & {:as opts}]
  (let [{:keys [http calls]} (recording-http (if (map? answer) (constantly answer) answer))]
    {:calls  calls
     :client (with-redefs [oai/getenv (constantly nil)]
               (oai/client (merge {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 0} opts)))}))

(def ^:private ok {:status 200 :headers {} :body "{}"})

(defn- with-server
  "(f client) against a loopback server; `handler` as in start-server!."
  [handler f]
  (let [{:keys [port stop!]} (start-server! 0 "/" handler)]
    (try (f (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 0}))
         (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; Bodies
;; ---------------------------------------------------------------------------

(deftest the-body-is-sent-as-given
  (let [{:keys [client calls]} (fake ok)]
    (oai/responses-create client {"model" "m" :input nil :max-output-tokens 5 :unknown_field {:a [1 {"b" nil}]}
                                  "tools" [] "store" false})
    (is (= {"model" "m" "input" nil "max-output-tokens" 5 "unknown_field" {"a" [1 {"b" nil}]} "tools" [] "store" false}
           (oai/read-json (:body (first @calls)))))))

(def ^:private body-fns
  "Every function that sends a request body and does not stream, as
   (f client extra) with extra merged into the body."
  (let [bs (byte-array [1])]
    {"responses-create"               #(oai/responses-create %1 %2)
     "chat-completions-create"        #(oai/chat-completions-create %1 %2)
     "decisions-create"               #(oai/decisions-create %1 %2)
     "embeddings-create"              #(embeddings/embeddings-create %1 (merge {"encoding_format" "float"} %2))
     "realtime-client-secrets-create" #(realtime/realtime-client-secrets-create %1 %2)
     "batches-create"                 #(batches/batches-create %1 %2)
     "files-create"                   #(files/files-create %1 (merge {"purpose" "batch" "file" {:content bs :filename "a"}} %2))
     "images-generate"                #(images/images-generate %1 (merge {"prompt" "p"} %2))
     "images-edit"                    #(images/images-edit %1 (merge {"prompt" "p" "image" {:content bs :filename "a.png"}} %2))
     "images-create-variation"        #(images/images-create-variation %1 (merge {"image" {:content bs :filename "a.png"}} %2))
     "jobs-create"                    #(ft/jobs-create %1 %2)
     "checkpoints-permissions-create" #(ft/checkpoints-permissions-create %1 "c" %2)
     "agents-create"                  #(agents/agents-create %1 %2)
     "agents-update"                  #(agents/agents-update %1 "a" %2)
     "sessions-create"                #(agents/sessions-create %1 %2)
     "sessions-update"                #(agents/sessions-update %1 "s" %2)
     "sessions-events-create"         #(agents/sessions-events-create %1 "s" %2)
     "environments-files-create"      #(agents/environments-files-create %1 "e" %2)
     "environments-templates-create"  #(agents/environments-templates-create %1 %2)
     "environments-templates-update"  #(agents/environments-templates-update %1 "t" %2)
     "vaults-create"                  #(agents/vaults-create %1 %2)
     "vaults-credentials-create"      #(agents/vaults-credentials-create %1 "v" %2)
     "vaults-credentials-update"      #(agents/vaults-credentials-update %1 "v" "c" %2)}))

(deftest stream-true-is-refused-and-false-is-sent
  (doseq [[fname f] body-fns, k ["stream" :stream]]
    (testing (str fname " " (pr-str k))
      (let [{:keys [client calls]} (fake ok)
            e (caught #(f client {k true}))]
        (is (= :tools.agents.openai/streaming-unsupported (:type (ex-data e))))
        (is (= [] @calls))
        (is (nil? (caught #(f client {k false}))))
        (let [{:keys [body multipart]} (first @calls)]
          (is (= "false" (if multipart
                           (some #(when (= "stream" (:name %)) (:content %)) multipart)
                           (str (get (oai/read-json body) "stream"))))))))))

;; ---------------------------------------------------------------------------
;; request!
;; ---------------------------------------------------------------------------

(deftest request-sends-method-query-and-headers
  (let [seen (atom nil)]
    (with-server
      (fn [req] (reset! seen req) {:status 200 :body "[1]"})
      (fn [client]
        (doseq [method [:get :post :put :patch :delete]]
          (is (= [1] (oai/request! client "x" {:method method :path "/things"
                                               :query {"a" {"b" "c"} "l" [1 2] "n" nil}
                                               :headers {"x-extra" "e"}}))
              "JSON that is no object is returned as it is")
          (is (= [(str/upper-case (name method)) "/v1/things" "e" "Bearer k"]
                 [(:method @seen) (:path @seen) (get-in @seen [:headers "x-extra"]) (get-in @seen [:headers "authorization"])]))
          (is (= #{"a[b]=c" "l[]=1" "l[]=2"}
                 (set (str/split (java.net.URLDecoder/decode ^String (:query @seen) "UTF-8") #"&")))))))))

(defn- with-header-lines
  "(f client header): (header n) is every value the last request had for the
   header n, one per line on the wire. The mock server of the JVM shows only
   the first line of a name."
  [f]
  (let [{:keys [port stop! heads]} (start-raw-server! "HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\n{}")]
    (try
      (f (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 0})
         (fn [n] (vec (for [line (peek @heads)
                            :let [[k v] (str/split line #":\s*" 2)]
                            :when (= n (str/lower-case k))]
                        v))))
      (finally (stop!)))))

(deftest an-extra-header-replaces-the-clients-own-in-any-letter-case
  ;; Review C3, R82: read from the wire, where both lines would arrive.
  (let [send! (fn [client headers] (oai/request! client {:path "/x" :body {} :headers headers}))]
    (with-header-lines
      (fn [client header]
        (let [client (assoc client :organization "org" :project "proj")]
          (doseq [[own other] {"authorization" "Bearer CALLER" "content-type" "application/x"
                               "openai-organization" "org-2" "openai-project" "proj-2"}
                  spelling    [own (str/upper-case own) (str/capitalize own) (keyword own) (keyword (str/upper-case own))]]
            (testing (pr-str spelling)
              (send! client {spelling other})
              (is (= [other] (header own)))
              (send! client {spelling nil})
              (is (= [] (header own)) "nil leaves the header out"))))))
    (testing "seen by an injected :http, one name each"
      (let [{:keys [client calls]} (fake ok)]
        (send! client {"Authorization" "Bearer CALLER" "X-Extra" ["a" "b"] :Accept "text/x"})
        (is (= {"authorization" "Bearer CALLER" "content-type" "application/json" "x-extra" ["a" "b"] "accept" "text/x"}
               (:headers (first @calls))))))
    (testing "a multipart body keeps one content-type"
      (let [{:keys [client calls]} (fake ok)]
        (oai/request! client {:path "/x" :multipart [{:name "a" :content "b"}] :headers {"Content-Type" "multipart/x"}})
        (is (= {"authorization" "Bearer k" "content-type" "multipart/x"} (:headers (first @calls))))))))

(deftest a-vector-value-is-one-header-line-per-element
  (with-header-lines
    (fn [client header]
      (oai/request! client {:path "/x" :headers {"X-Extra" ["a" "b"]}})
      (is (= ["a" "b"] (header "x-extra"))))))

(deftest the-agents-beta-flag-is-joined-with-a-callers-own
  (doseq [[given want] {{"OpenAI-Beta" "other=v1"}               "agents=v1,other=v1"
                        {"openai-beta" ["other=v1" "third=v2"]}  "agents=v1,other=v1,third=v2"
                        {:openai-beta "agents=v1, other=v1"}     "agents=v1,other=v1"
                        {"openai-beta" nil}                      "agents=v1"
                        nil                                      "agents=v1"}]
    (testing (pr-str given)
      (let [{:keys [client calls]} (fake ok)]
        (#'agents/send-request! client "x" :get "/agents" nil {:headers given})
        (is (= {"authorization" "Bearer k" "content-type" "application/json" "openai-beta" want}
               (:headers (first @calls))))))))

(deftest json-that-is-no-object-is-an-invalid-response
  ;; Review C6, R86. The functions that take ids are in path_ids_test.
  (doseq [[fname f] (merge (update-vals (dissoc body-fns "sessions-events-create") (fn [f] #(f % {})))
                           {"models-list" oai/models-list "files-list" files/files-list "batches-list" batches/batches-list
                            "jobs-list" ft/jobs-list "agents-list" agents/agents-list "sessions-list" agents/sessions-list
                            "environments-templates-list" agents/environments-templates-list "vaults-list" agents/vaults-list})
          body ["[]" "42" "\"s\"" "null" "true"]]
    (testing (str fname " " body)
      (let [{:keys [client calls]} (fake {:status 200 :headers {"x-request-id" "r1"} :body body} :max-retries 2)
            e (caught #(f client))]
        (is (= {:type :tools.agents.openai/invalid-response :status 200 :body body
                :headers {"x-request-id" "r1"} :request-id "r1" :retries-taken 0} (ex-data e)))
        (is (str/includes? (str (ex-message e)) (str "/" fname ": ")))
        (is (= 1 (count @calls)) "not asked again")))))

(deftest request-returns-what-it-decoded-unless-told-otherwise
  (doseq [[body value] {"[]" [] "42" 42 "null" nil "{}" {} "" nil}]
    (testing (pr-str body)
      (let [client (:client (fake {:status 200 :headers {} :body body}))]
        (is (= value (oai/request! client {:path "/x"})))
        (is (= (if (contains? #{"{}" ""} body) [value nil] [nil :tools.agents.openai/invalid-response])
               (try [(oai/request! client {:path "/x" :object? true}) nil]
                    (catch Exception e [nil (:type (ex-data e))])))
            "an empty body is still nil")
        (is (= body (oai/request! client {:path "/x" :as :string :object? true})))
        (is (= value (agents/sessions-events-create client "s" {"events" []})) "its document promises nothing")))))

(deftest request-refuses-what-it-cannot-do-before-any-request
  (doseq [[what type req] [["an unknown :as" :tools.agents.openai/invalid-request {:path "/x" :as :xml}]
                           ["a body JSON cannot hold" :tools.agents.openai/json-encode-error {:path "/x" :body {"a" (Object.)}}]]]
    (testing what
      (let [{:keys [client calls]} (fake ok :max-retries 2)]
        (is (= type (:type (ex-data (caught #(oai/request! client "x" req))))))
        (is (= [] @calls))))))

(deftest request-sends-a-malformed-answer-no-second-request
  (let [{:keys [client calls]} (fake {:status 200 :headers {} :body "{"} :max-retries 2)]
    (is (= :tools.agents.openai/json-parse-error (:type (ex-data (caught #(oai/request! client "x" {:path "/x"}))))))
    (is (= 1 (count @calls)))))

(deftest request-as-stream-gives-the-open-body-or-a-typed-error
  (with-server
    (fn [{:keys [path]}] (if (= "/v1/ok" path) {:status 200 :body "data"} {:status 404 :body "{\"error\":{\"message\":\"gone\"}}"}))
    (fn [client]
      (let [{:keys [status body]} (oai/request! client "x" {:method :get :path "/ok" :as :stream})]
        (with-open [^java.io.InputStream in body]
          (is (= [200 "data"] [status (slurp in)]))))
      (let [e (caught #(oai/request! client "x" {:method :get :path "/no" :as :stream}))]
        (is (= [:tools.agents.openai/not-found-error 404 "{\"error\":{\"message\":\"gone\"}}"]
               ((juxt :type :status :body) (ex-data e))))
        (is (str/ends-with? (ex-message e) "HTTP 404 gone"))))))

;; ---------------------------------------------------------------------------
;; Status errors and retries by status
;; ---------------------------------------------------------------------------

(deftest every-status-has-its-type
  (doseq [[status type] {302 :api-status-error 400 :bad-request-error 401 :authentication-error 403 :permission-denied-error
                         404 :not-found-error 408 :api-status-error 409 :conflict-error 418 :api-status-error
                         422 :unprocessable-entity-error 429 :rate-limit-error 500 :internal-server-error
                         503 :internal-server-error 529 :internal-server-error}]
    (testing (str status)
      (let [headers {"x-request-id" "req_1" "x-gateway" ["a" "b"]}
            {:keys [client]} (fake {:status status :headers headers :body "oops"})]
        (is (= {:type (keyword "tools.agents.openai" (name type)) :status status :body "oops" :headers headers
                :request-id "req_1" :retries-taken 0}
               (ex-data (caught #(oai/responses-create client {})))))))))

(deftest the-message-of-a-status-error
  (let [answer (atom nil)
        prefix "tools.agents.openai/responses-create: "]
    (with-server
      (fn [_] {:status 400 :body @answer})
      (fn [client]
        (doseq [[body message] [["{\"error\":{\"message\":\"bad\"}}" "HTTP 400 bad"]
                                ["{\"error\":\"text\"}" "HTTP 400 {\"error\":\"text\"}"]
                                ["{\"error\":{\"message\":42}}" "HTTP 400 {\"error\":{\"message\":42}}"]
                                ["<html>no</html>" "HTTP 400 <html>no</html>"]
                                ["" "HTTP 400"]]]
          (testing (pr-str body)
            (reset! answer body)
            (let [e (caught #(oai/responses-create client {}))]
              (is (= [:tools.agents.openai/bad-request-error body] ((juxt :type :body) (ex-data e))))
              (is (= (str prefix message) (ex-message e))))))
        (testing "bytes that are no UTF-8"
          (reset! answer (byte-array (map unchecked-byte [0xff 0xfe 0x41])))
          (let [e (caught #(oai/responses-create client {}))]
            (is (= :tools.agents.openai/bad-request-error (:type (ex-data e))))
            (is (str/ends-with? (:body (ex-data e)) "A"))))))))

(deftest which-answers-are-asked-for-again
  (doseq [[status headers requests] [[408 {} 3] [409 {} 3] [429 {} 3] [500 {} 3] [503 {} 3] [599 {} 3]
                                     [400 {} 1] [401 {} 1] [404 {} 1] [422 {} 1]
                                     [400 {"x-should-retry" "true"} 3] [503 {"x-should-retry" "false"} 1]
                                     [400 {"x-should-retry" "TRUE"} 1] [503 {"x-should-retry" ""} 3]
                                     [429 {"x-should-retry" "true" "retry-after" "300"} 1]
                                     [503 {"retry-after" "300"} 1]]]
    (testing (str status " " headers)
      (let [{:keys [client calls]} (fake {:status status :headers headers :body ""} :max-retries 2)
            e (with-redefs-fn {#'oai/sleep! (fn [_])} (fn [] (caught #(oai/responses-create client {}))))]
        (is (= status (:status (ex-data e))))
        (is (= requests (count @calls)))
        (is (= (dec requests) (:retries-taken (ex-data e))))))))

;; ---------------------------------------------------------------------------
;; Workload identity: failures of the exchange and of the metadata servers
;; ---------------------------------------------------------------------------

(deftest an-exchange-that-times-out-is-repeated-by-the-source-alone
  (doseq [[opts exchanges] [[{} 3] [{:max-retries 0} 1]]]
    (testing (pr-str opts)
      (let [n   (atom 0)
            src (creds/workload-identity-source
                 (merge {:identity-provider-id "idp" :service-account-id "sa"
                         :provider {:token-type :jwt :get-token (constantly "subject-SECRET")}
                         :http (fn [_] (swap! n inc) (throw (java.net.http.HttpTimeoutException. "request timed out")))}
                        opts))
            {:keys [http calls]} (recording-http (constantly ok))
            c   (oai/client {:credential-source src :http http :max-retries 2 :base-url "https://fake.example/v1"})
            e   (caught #(oai/responses-create c {}))]
        (is (= :tools.agents.openai/api-connection-error (:type (ex-data e))))
        (is (= [exchanges 0] [@n (count @calls)]) "the client does not repeat it, and sends nothing")))))

(deftest a-metadata-server-that-does-not-answer-is-typed
  (doseq [[label provider] {"azure" creds/azure-managed-identity-token-provider "gcp" creds/gcp-id-token-provider}]
    (testing label
      (let [src (creds/workload-identity-source
                 {:identity-provider-id "idp" :service-account-id "sa"
                  :provider (provider {:url (str "http://127.0.0.1:" (closed-port) "/token")})
                  :http (fn [_] (throw (Error. "no exchange without a subject token")))})]
        (is (= :tools.agents.openai/subject-token-provider-error (:type (ex-data (caught #(token/token! src))))))))))

;; ---------------------------------------------------------------------------
;; Files and artifacts
;; ---------------------------------------------------------------------------

(deftest a-file-name-cannot-add-a-header-or-a-part
  (let [seen (atom nil)
        e-acute (str (char 0xe9))]
    (with-server
      (fn [req] (reset! seen (:body req)) {:status 200 :body "{}"})
      (fn [client]
        (files/files-create client {"purpose" "batch"
                                    "file" {:content (.getBytes "x" "UTF-8")
                                            :filename (str "a\"; name=\"evil\r\nX-Evil: 1\r\n\r\n" e-acute ".txt")}})
        (is (= 2 (count (re-seq #"Content-Disposition: " @seen))))
        (is (not (re-find #"(?m)^X-Evil" @seen)))
        (is (str/includes? @seen (str "filename=\"a%22; name=%22evil%0D%0AX-Evil: 1%0D%0A%0D%0A" e-acute ".txt\"")))))))

(deftest content-is-empty-whole-or-an-error
  (doseq [[fname f] {"files-content" #(files/files-content % "f")
                     "sessions-artifacts-content" #(agents/sessions-artifacts-content % "s" "a")}]
    (testing (str fname ", empty")
      (with-server (fn [_] {:status 200 :body (byte-array 0)})
        (fn [client]
          (let [content (f client)]
            (is (bytes? content))
            (is (= 0 (count content)))))))
    (testing (str fname ", cut short")
      (let [{:keys [port stop!]} (start-abort-server! 0 {:chunks ["some of it"]})]
        (try
          (is (= :tools.agents.openai/api-connection-error
                 (:type (ex-data (caught #(f (oai/client {:api-key "k" :max-retries 0 :base-url (str "http://127.0.0.1:" port "/v1")})))))))
          (finally (stop!)))))))

;; ---------------------------------------------------------------------------
;; Agents
;; ---------------------------------------------------------------------------

(deftest the-session-events-are-exactly-the-documented-ones
  (doseq [[what f event]
          [["send-message" #(agents/send-message % "s" "hi")
            {"type" "agent.session.input.message" "input" [{"role" "user" "content" [{"type" "input_text" "text" "hi"}]}]}]
           ["cancel-turn" #(agents/cancel-turn % "s") {"type" "agent.session.input.cancel"}]
           ["a result" #(agents/send-tool-result % "s" {:turn-id "t" :call-id "c" :success true :output "o"})
            {"type" "agent.session.input.tool_result" "turn_id" "t" "call_id" "c" "success" true "output" "o"}]
           ["a failure" #(agents/send-tool-result % "s" {:turn-id "t" :call-id "c" :success false :error "e"})
            {"type" "agent.session.input.tool_result" "turn_id" "t" "call_id" "c" "success" false "error" "e"}]]]
    (testing what
      (let [{:keys [client calls]} (fake ok)]
        (f client)
        (is (= [{"events" [event]}] (map (comp oai/read-json :body) @calls)))))))

(deftest a-vault-secret-is-in-no-error
  (doseq [[what answer] {"400" {:status 400 :headers {} :body "{\"error\":{\"message\":\"bad\"}}"}
                         "500" {:status 500 :headers {} :body ""}
                         "409" {:status 409 :headers {} :body ""}
                         "a dropped connection" (fn [_] (throw (java.io.IOException. "connection reset")))
                         "an answer that is no JSON" {:status 200 :headers {} :body "<html>"}}
          [fname f] {"vaults-credentials-create" #(agents/vaults-credentials-create % "v" {"auth" {"token" "tok-MARKER"}})
                     "vaults-credentials-update" #(agents/vaults-credentials-update % "v" "c" {"auth" {"token" "tok-MARKER"}})}]
    (testing (str fname ", " what)
      (let [e (caught #(f (:client (fake answer))))]
        (is (= "tools.agents.openai" (namespace (:type (ex-data e)))))
        (loop [e e]
          (when e
            (is (not (str/includes? (str (ex-message e) (pr-str (ex-data e))) "MARKER")))
            (recur (ex-cause e))))))))
