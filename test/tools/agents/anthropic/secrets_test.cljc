(ns tools.agents.anthropic.secrets-test
  "No credential reaches an exception, a cause, or a host it was not meant
   for. The transport is an injected :http fn, so nothing here opens a
   socket."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            ;; Its public functions are looked up by name, see id-positions.
            tools.agents.anthropic.batches
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [ch default-source err-type expired-creds leaks? oauth-config profile-dir
                                                    recorder source thrown]]
            [tools.agents.token :as token]))

(def ^:private message-json "{\"id\":\"msg_1\",\"type\":\"message\",\"content\":[]}")

(defn- ok [_] {:status 200 :headers {} :body message-json})

(def ^:private operations
  {"messages-create" #(a/messages-create % {"model" "m"})
   "messages-stream" #(a/messages-stream % {"model" "m"})
   "count-tokens"    #(a/count-tokens % {"model" "m"})
   "request!"        #(a/request! % "t" {:method :get :path "/v1/x"})
   "agents"          #(ma/sessions-retrieve % "sesn_1")})

;; ---------------------------------------------------------------------------
;; A credential that cannot be a header value
;; ---------------------------------------------------------------------------

(deftest unusable-credential-is-refused-before-any-request
  (doseq [[op call]  operations
          bad        ["TOPSECRET\n" "TOPSECRET\r\nx: y" (str "TOPSECRET" (ch 0)) (str (ch 1) "TOPSECRET")]
          [kind opt] {"api key" {:api-key bad} "auth token" {:auth-token bad}
                      "source" {:credential-source (source bad)}}]
    (testing (str op ", " kind)
      (let [[http requests] (recorder ok)
            slept (atom 0)
            e     (binding [a/*sleep-fn* (fn [_] (swap! slept inc))]
                    (thrown #(call (a/client (merge {:http http :base-url "https://x.example"} opt)))))]
        (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
        (is (not (leaks? e "TOPSECRET")))
        (is (= [0 []] [@slept @requests]) "neither sent nor retried")))))

(deftest credential-set-on-a-built-client-is-checked-too
  (let [[http requests] (recorder ok)
        client (a/client {:api-key "good" :http http :base-url "https://x.example"})
        e      (thrown #(a/messages-create (assoc client :api-key "TOPSECRET\n") {}))]
    (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
    (is (not (leaks? e "TOPSECRET")))
    (is (= [] @requests))))

(deftest source-without-a-usable-token-sends-nothing
  (doseq [[op call] operations
          bad       [nil "" "  " 5 {:token "TOPSECRET"}]]
    (testing (str op " " (pr-str bad))
      (let [[http requests] (recorder ok)
            e (thrown #(call (a/client {:credential-source (source bad) :http http :base-url "https://x.example"})))]
        (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
        (is (not (leaks? e "TOPSECRET")))
        (is (= [] @requests))))))

(deftest source-token-is-checked-at-every-attempt
  (let [[http requests] (recorder (constantly {:status 500 :headers {} :body "{}"}))
        e (binding [a/*sleep-fn* (fn [_])]
            (thrown #(a/messages-create (a/client {:credential-source (source "good" "TOPSECRET\n") :http http
                                                   :base-url "https://x.example"})
                                        {})))]
    (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
    (is (not (leaks? e "TOPSECRET")))
    (is (= 1 (count @requests)))))

(deftest environment-credentials-are-checked-when-resolved
  (doseq [k ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN"]]
    (let [e (thrown #(a/resolve-credentials {} {k "TOPSECRET\n"}))]
      (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)) k)
      (is (not (leaks? e "TOPSECRET"))))))

(deftest blank-credentials
  (testing "an explicit one is refused, also next to a good one"
    (doseq [opts [{:api-key ""} {:api-key "  "} {:auth-token ""} {:api-key "" :auth-token "t"} {:api-key "k" :auth-token ""}]]
      (is (= :tools.agents.anthropic.error/invalid-credentials
             (err-type (thrown #(a/resolve-credentials opts {"ANTHROPIC_API_KEY" "env"}))))
          (pr-str opts))))
  (testing "in the environment it is unset"
    (is (= {:auth-token "t"} (a/resolve-credentials {} {"ANTHROPIC_API_KEY" " " "ANTHROPIC_AUTH_TOKEN" "t"})))
    (is (= :tools.agents.anthropic.error/missing-credentials
           (err-type (thrown #(a/resolve-credentials {} {"ANTHROPIC_API_KEY" "" "ANTHROPIC_AUTH_TOKEN" " "})))))))

;; ---------------------------------------------------------------------------
;; Hosts a credential may go to
;; ---------------------------------------------------------------------------

(def ^:private exchange-opts
  {:assertion "ASSERTIONSECRET" :federation-rule-id "fdrl_1" :organization-id "org"})

(def ^:private refused-urls
  ["http://localhost.evil.example" "http://127.0.0.1.evil.example" "http://localhost@evil.example"
   "http://localhostevil.example" "http://localhost:80@evil.example" "http://127.0.0.10x.example"
   "http://[::1].evil.example" "https://USR:PWSECRET@x.example" "http://USR:PWSECRET@localhost"
   "http://gateway.example" "" "https://"])

(def ^:private accepted-urls
  ["https://x.example" "http://localhost:1" "http://127.0.0.1:1" "http://127.1.2.3" "http://[::1]:1/base"])

(defn- token-reply [_]
  {:status 200 :headers {} :body "{\"access_token\":\"at-1\",\"token_type\":\"Bearer\",\"expires_in\":600}"})

(defn- profile-token
  "One token from the default profile below dir."
  [dir http]
  (token/token! (default-source dir http)))

(deftest token-exchange-goes-to-https-or-real-loopback-only
  (doseq [url refused-urls]
    (testing url
      (let [[http requests] (recorder token-reply)
            e (thrown #(creds/exchange-token! (assoc exchange-opts :base-url url :http-fn http)))]
        (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
        (is (not (or (leaks? e "PWSECRET") (leaks? e "ASSERTIONSECRET"))))
        (is (= [] @requests)))
      (is (= :tools.agents.anthropic.error/invalid-credentials
             (err-type (thrown #(creds/workload-identity-source
                                 {:federation-rule-id "r" :organization-id "o" :identity-token-fn (constantly "x")
                                  :base-url url})))))))
  (doseq [url accepted-urls]
    (let [[http requests] (recorder token-reply)]
      (is (= "at-1" (:token (creds/exchange-token! (assoc exchange-opts :base-url url :http-fn http)))) url)
      (is (= [(str url "/v1/oauth/token")] (mapv :url @requests))))))

(deftest refresh-goes-to-https-or-real-loopback-only
  (doseq [url (remove #{""} refused-urls)] ; an empty base_url in a config is absent
    (testing url
      (let [[http requests] (recorder token-reply)
            e (thrown #(profile-token (profile-dir (assoc oauth-config "base_url" url) expired-creds) http))]
        (is (= :tools.agents.anthropic.error/profile (err-type e)))
        (is (not (or (leaks? e "PWSECRET") (leaks? e "REFRESHSECRET"))))
        (is (= [] @requests)))))
  (doseq [url accepted-urls]
    (let [[http requests] (recorder token-reply)]
      (is (= "at-1" (profile-token (profile-dir (assoc oauth-config "base_url" url) expired-creds) http)) url)
      (is (= [(str url "/v1/oauth/token")] (mapv :url @requests))))))

(deftest client-base-url-with-user-information-is-refused
  (doseq [url  ["https://USR:PWSECRET@x.example" "http://USR:PWSECRET@localhost" "http://localhost@evil.example"]
          opts [{:api-key "k"} {:auth-token "t"} {:credential-source (source "t")}]]
    (let [e (thrown #(a/client (assoc opts :base-url url)))]
      (is (= [:tools.agents.anthropic.error/invalid-options :base-url] ((juxt :type :option) (ex-data e))) (pr-str url opts))
      (is (not (leaks? e "PWSECRET"))))))

;; ---------------------------------------------------------------------------
;; A 2xx token reply that cannot be used
;; ---------------------------------------------------------------------------

(def ^:private unusable-replies
  {"cut short"             "{\"access_token\":\"ATSECRET\",\"expires_in\":60"
   "form encoded"          "access_token=ATSECRET&expires_in=60"
   "a JSON string"         "\"ATSECRET\""
   "an array"              "[\"ATSECRET\"]"
   "no expires_in value"   "{\"access_token\":\"ATSECRET\",\"expires_in\":\"ATSECRET\"}"
   "token in error fields" "{\"error\":\"ATSECRET\",\"error_description\":\"ATSECRET\"}"
   "not a string"          "{\"access_token\":{\"v\":\"ATSECRET\"},\"expires_in\":60}"
   "control character"     "{\"access_token\":\"ATSECRET\\n\",\"expires_in\":60}"
   "blank"                 "{\"access_token\":\"  \",\"expires_in\":60}"})

(deftest unusable-token-reply-is-described-but-never-quoted
  (doseq [[what body] (assoc unusable-replies "token_type" "{\"access_token\":\"x\",\"expires_in\":60,\"token_type\":\"ATSECRET\"}")]
    (testing (str "jwt-bearer: " what)
      (let [e (thrown #(creds/exchange-token!
                        (assoc exchange-opts :http-fn (constantly {:status 200 :headers {"request-id" "req_1"} :body body}))))]
        (is (= [:tools.agents.anthropic.error/token-exchange 200 nil "req_1"]
               ((juxt :type :status :body :request-id) (ex-data e))))
        (is (str/includes? (str (ex-message e)) (str (count body) " bytes")))
        (is (not (leaks? e "ATSECRET"))))))
  (doseq [[what body] unusable-replies]
    (testing (str "refresh: " what)
      (let [e (thrown #(profile-token (profile-dir oauth-config expired-creds)
                                      (constantly {:status 200 :headers {} :body body})))]
        (is (= [:tools.agents.anthropic.error/token-exchange 200] ((juxt :type :status) (ex-data e))))
        (is (str/includes? (str (ex-message e)) (str (count body) " bytes")))
        (is (not (leaks? e "ATSECRET")))))))

;; ---------------------------------------------------------------------------
;; Path ids
;; ---------------------------------------------------------------------------

(def ^:private path-id-args
  '#{agent-id environment-id session-id vault-id credential-id message-batch-id model-id})

(defn- id-positions
  "[var args i] for every position i at which a public function takes a path
   id, with args that are otherwise good."
  [client]
  (for [ns-sym '[tools.agents.anthropic tools.agents.anthropic.agents tools.agents.anthropic.batches]
        v      (vals (ns-publics ns-sym))
        :let   [arglist (first (sort-by count (filter #(some path-id-args %) (:arglists (meta v)))))]
        :when  arglist
        i      (range (count arglist))
        :when  (path-id-args (nth arglist i))]
    [v (mapv #(cond (= 'client %) client (path-id-args %) "id_1" :else {}) arglist) i]))

(deftest no-path-id-may-name-another-resource
  (let [[http requests] (recorder ok)
        positions (id-positions (a/client {:api-key "k" :http http :base-url "https://x.example"}))]
    (is (<= 38 (count positions)))
    (doseq [[v args i] positions
            bad        ["." ".." "" nil 5]]
      (let [e (thrown #(let [r (apply v (assoc args i bad))] (when (seq? r) (doall r))))]
        (is (= :tools.agents.anthropic.error/invalid-argument (err-type e)) (str v " argument " i ": " (pr-str bad)))))
    (is (= [] @requests))))

(deftest an-odd-path-id-stays-one-segment ; ANT-28
  (let [[http requests] (recorder (constantly {:status 200 :headers {}
                                               ;; Idle: the functions that wait for that do not wait.
                                               :body "{\"id\":\"x\",\"status\":\"idle\",\"content\":[]}"}))
        client (a/client {:api-key "k" :http http :base-url "https://x.example"})
        call   (fn [[v args i] id]
                 (reset! requests [])
                 (let [r (apply v (assoc args i id))] (when (seq? r) (doall r)))
                 (:url (first @requests)))]
    (doseq [[v :as position] (id-positions client)
            :let [plain (call position "ID")]
            id   ["..." "../x" "a/b?c#d" "%2e%2e" "a%2Fb" "a b" "a+b" (str (ch 0xfc) (ch 0x4e2d))]]
      (let [url     (call position id)
            segment (second (re-matches (re-pattern (str/replace plain "/ID" "/([^/?#]+)")) url))]
        (is (= id (some-> segment (str/replace "+" "%2B") (java.net.URLDecoder/decode "UTF-8"))) (str v " " (pr-str id) " " url))))))

;; ---------------------------------------------------------------------------
;; Vault secrets
;; ---------------------------------------------------------------------------

(deftest failed-vault-call-shows-no-secret-of-the-request ; ANT-49
  (let [secrets ["TOKENSECRET" "ACCESSSECRET" "RTSECRET" "VALUESECRET"]
        body    {:display-name "d" :secret-value "VALUESECRET"
                 :auth {:type "mcp_oauth" :token "TOKENSECRET" :access-token "ACCESSSECRET" "refresh" {:refresh-token "RTSECRET"}}}]
    (doseq [[what body respond type]
            [["refused" body (fn [_] (throw (java.net.ConnectException. "refused"))) "api-connection"]
             ["400" body (fn [_] {:status 400 :headers {} :body "{\"error\":{\"message\":\"no\"}}"}) "bad-request"]
             ["401" body (fn [_] {:status 401 :headers {} :body ""}) "authentication"]
             ["no json" body (fn [_] {:status 200 :headers {} :body "<html>"}) "json-parse"]
             ["a value JSON cannot hold" (assoc-in body [:auth :expires-at] (java.io.File. "x")) ok "json-encode"]
             ["the same beside the secrets" (assoc-in body [:auth "refresh" :x] 2/3) ok "json-encode"]]
            call [#(ma/vaults-credentials-create %1 "v" %2) #(ma/vaults-credentials-update %1 "v" "c" %2)]]
      (let [e (thrown #(call (a/client {:api-key "k" :max-retries 0 :base-url "https://x.example" :http (first (recorder respond))}) body))]
        (is (= (keyword "tools.agents.anthropic.error" type) (err-type e)) what)
        (is (not-any? #(leaks? e %) secrets) what)))))
