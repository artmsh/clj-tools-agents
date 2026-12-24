(ns tools.agents.openai.credential-refusal-test
  "A credential that cannot be sent is refused with invalid-credentials
   before any request, is not retried, and does not appear in the exception,
   its ex-data or its causes, whichever way it reached the client."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.credentials :as creds]
            [tools.agents.token :as token]
            [tools.agents.test-support :refer [closed-port recording-http start-server!]]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

(defn- text-of
  "Everything an exception would print: messages and ex-data of the chain."
  [e]
  (loop [e e acc ""]
    (if e (recur (ex-cause e) (str acc (ex-message e) (pr-str (ex-data e)) "\n")) acc)))

(defn- token-source [v]
  (reify token/TokenSource
    (-token [_] v)
    (-invalidate [_ _] false)))

(defn- exchanged-token
  "A workload identity source whose exchange answers with access token v."
  [v]
  (creds/workload-identity-source
   {:identity-provider-id "idp" :service-account-id "sa"
    :provider {:token-type :jwt :get-token (constantly "subject")}
    :http     (fn [_] {:status 200 :headers {}
                       :body (oai/write-json {"access_token" v "token_type" "Bearer" "expires_in" 3600})})}))

(def ^:private ways
  "How a credential reaches a client: (f opts credential) -> client."
  {"the :api-key option"    (fn [opts k] (oai/client (assoc opts :api-key k)))
   "assoc on the client"    (fn [opts k] (assoc (oai/client (assoc opts :api-key "k")) :api-key k))
   "OPENAI_API_KEY"         (fn [opts k] (with-redefs-fn {#'oai/getenv {"OPENAI_API_KEY" k}} #(oai/client opts)))
   "a callable :api-key"    (fn [opts k] (oai/client (assoc opts :api-key (fn [] k))))
   "a :credential-source"   (fn [opts k] (oai/client (assoc opts :credential-source (token-source k))))
   "an exchanged token"     (fn [opts k] (oai/client (assoc opts :credential-source (exchanged-token k))))})

(defn- outcome
  "Build a client the given way and send one request through it."
  [make k]
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{\"id\":\"r\"}"}))
        e (thrown #(oai/responses-create (make {:base-url "https://fake.example/v1" :http http :max-retries 2} k)
                                         {"model" "m"}))]
    {:e e :type (:type (ex-data e)) :requests (count @calls)}))

(def ^:private refused-as
  "The exchange itself refuses such a token, so that it is not cached."
  {"an exchanged token" :tools.agents.openai/token-exchange-error})

(deftest a-credential-that-cannot-be-a-header-value-is-refused-unseen
  (doseq [[way make] ways
          [what end] {"a line feed" "\n" "a carriage return" "\r" "a tab" "\t" "NUL" (char 0) "DEL" (char 127)
                      "a character above U+00FF" (char 0x20ac) "a letter that is not ASCII" (char 0xe9)}]
    (testing (str way " with " what)
      (let [{:keys [e type requests]} (outcome make (str "sk-MARKER" end))]
        (is (= (get refused-as way :tools.agents.openai/invalid-credentials) type))
        (is (zero? requests))
        (is (not (str/includes? (text-of e) "MARKER")))))))

(deftest a-token-source-without-a-usable-token-sends-nothing
  (doseq [v [nil "" "  " 42 :k]]
    (testing (pr-str v)
      (let [{:keys [type requests]} (outcome (ways "a :credential-source") v)]
        (is (= :tools.agents.openai/invalid-credentials type))
        (is (zero? requests))))))

(deftest an-unusable-api-key-is-refused-when-the-client-is-built
  (doseq [k ["" "  " "sk-MARKER\n" 42]]
    (testing (pr-str k)
      (let [e (thrown #(oai/client {:api-key k}))]
        (is (= :tools.agents.openai/invalid-credentials (:type (ex-data e))))
        (is (not (str/includes? (text-of e) "MARKER")))))
    (testing (str "after assoc: " (pr-str k))
      (is (= [:tools.agents.openai/invalid-credentials 0]
             ((juxt :type :requests) (outcome (ways "assoc on the client") k)))))))

(def ^:private callers
  "One function per path to the API: JSON, a stream, the agents."
  {"responses-create"       #(oai/responses-create % {"model" "m"})
   "responses-stream"       #(oai/responses-stream % {"model" "m"})
   "sessions-events-stream" #(agents/sessions-events-stream % "s")
   "sessions-create"        #(agents/sessions-create % {"input" "hi"})})

(deftest a-usable-credential-is-in-no-error-of-a-request-that-failed
  (let [seen (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1"
                               (fn [{:keys [headers path]}]
                                 (swap! seen conj (get headers "authorization"))
                                 {:status (parse-long (second (re-find #"^/v1/(\d+)/" path)))
                                  :body   "{\"error\":{\"message\":\"no\"}}"}))
        refusing (str "http://127.0.0.1:" (closed-port) "/v1")]
    (try
      (with-redefs-fn {#'oai/sleep! (fn [_])}
        #(doseq [[way make] ways
                 [cname call] callers
                 [url type] (into [[refusing :tools.agents.openai/api-connection-error]]
                                  (map (fn [[status type]] [(str "http://127.0.0.1:" port "/v1/" status) type]))
                                  {400 :tools.agents.openai/bad-request-error
                                   401 :tools.agents.openai/authentication-error
                                   429 :tools.agents.openai/rate-limit-error
                                   500 :tools.agents.openai/internal-server-error})]
           (testing (str way ", " cname ", " url)
             (reset! seen [])
             (let [e (thrown (fn [] (call (make {:base-url url :max-retries 1} "sk-MARKER"))))]
               (is (= type (:type (ex-data e))))
               (is (every? #{"Bearer sk-MARKER"} @seen))
               (is (= (= url refusing) (empty? @seen)) "the key was sent wherever a server answered")
               (is (not (str/includes? (text-of e) "MARKER")))))))
      (finally (stop!)))))

(deftest a-usable-credential-is-sent-every-way
  (doseq [[way make] ways]
    (is (= [nil 1] ((juxt :type :requests) (outcome make "sk-ok"))) way)))
