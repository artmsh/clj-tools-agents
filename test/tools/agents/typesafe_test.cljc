(ns tools.agents.typesafe-test
  "tools.agents.typesafe against a local mock server (tools.agents.test-support)
   plus its pure pieces. Identical on JVM Clojure and Babashka."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.typesafe :as ts]
            [tools.agents.test-support :refer [closed-port start-server! recording-http]]))

(defn- base-url [port] (str "http://127.0.0.1:" port))

(defn- with-server
  "Run (f port calls) against a mock answering every /v1 path with
   (handler req n), n the 0-based request count; calls is an atom of requests."
  [handler f]
  (let [calls (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1"
                               (fn [req]
                                 (let [n (count (swap! calls conj req))]
                                   (handler req (dec n)))))]
    (try (f port calls) (finally (stop!)))))

(defn- ok [body] {:status 200 :headers {"content-type" "application/json"} :body body})

(defn- no-sleep [f] (binding [ts/*sleep-fn* (fn [_] nil)] (f)))

;; ---------------------------------------------------------------------------
;; Credentials / client
;; ---------------------------------------------------------------------------

(deftest resolve-credentials-precedence
  (is (= {:api-key "explicit"} (ts/resolve-credentials {:api-key "explicit"} (constantly "env"))))
  (is (= {:api-key "env"} (ts/resolve-credentials {} #(when (= % "TYPESAFE_API_KEY") "env"))))
  (testing "EXPERIENTIAL_API_KEY is not a fallback"
    (is (thrown? Exception (ts/resolve-credentials {} #(when (= % "EXPERIENTIAL_API_KEY") "x"))))))

(deftest missing-key-throws-before-any-request
  (let [e (try (ts/resolve-credentials {} (constantly nil)) nil (catch Exception e e))]
    (is (= :tools.agents.typesafe/missing-credentials (:type (ex-data e)))))
  (with-redefs [tools.agents.typesafe/getenv (constantly nil)]
    (let [e (try (ts/client {}) nil (catch Exception e e))]
      (is (= :tools.agents.typesafe/missing-credentials (:type (ex-data e))))))
  (testing "a hand-built client map without :api-key never dials"
    (let [{:keys [http calls]} (recording-http (fn [_] (ok "{}")))
          e (try (ts/decide {:base-url "http://x.test" :http http} {"model" "m"}) nil (catch Exception e e))]
      (is (= :tools.agents.typesafe/missing-credentials (:type (ex-data e))))
      (is (empty? @calls)))))

(deftest client-defaults-and-validation
  (with-redefs [tools.agents.typesafe/getenv (constantly nil)]
    (let [c (ts/client {:api-key "k"})]
      (is (instance? tools.agents.typesafe.TypeSafeClient c))
      (is (= "https://api.typesafe.ai" (:base-url c)))
      (is (= 2 (:max-retries c)))
      (is (= {} (:headers c)))))
  (doseq [[k v] [[:http "nope"] [:json {}] [:timeout-ms -1]]]
    (let [e (try (ts/client {:api-key "k" k v}) nil (catch Exception e e))]
      (is (= :tools.agents.typesafe/invalid-options (:type (ex-data e))) (str k)))))

;; ---------------------------------------------------------------------------
;; decide: request formation and the three question types
;; ---------------------------------------------------------------------------

(def ^:private decide-response
  (str "{\"model\":\"jev-2026-10\",\"answers\":{"
       "\"is_spam\":{\"type\":\"noul\",\"noul\":0.93},"
       "\"tone\":{\"type\":\"choice\",\"choice\":\"angry\",\"confidence\":0.8,"
       "\"probabilities\":{\"angry\":0.8,\"calm\":0.2}},"
       "\"urgency\":{\"type\":\"score\",\"score\":1.7,\"confidence\":0.6,"
       "\"legend\":{\"0\":\"none\",\"1\":\"some\",\"2\":\"high\"},"
       "\"probabilities\":{\"0\":0.1,\"1\":0.1,\"2\":0.8}}},"
       "\"usage\":{\"input_tokens\":42,\"output_tokens\":3}}"))

(def ^:private decide-request
  {"model"     "jev-latest"
   "state"     {"email" "PAY NOW or else"}
   "questions" {"is_spam" {"type" "noul" "criteria" {"true" "spam" "false" "not spam"}}
                "tone"    {"type" "choice" "criteria" {"angry" "hostile" "calm" "neutral"}}
                "urgency" {"type" "score" "criteria" ["none" "some" "high"]}}})

(deftest decide-posts-systemone-and-decodes-noul-choice-score
  (with-server
    (fn [_ _] (ok decide-response))
    (fn [port calls]
      (let [c (ts/client {:api-key "tk" :base-url (base-url port)})
            r (ts/decide c decide-request)
            req (first @calls)]
        (is (= "POST" (:method req)))
        (is (= "/v1/systemone" (:path req)))
        (is (= "Bearer tk" (get-in req [:headers "authorization"])))
        (is (= "application/json" (get-in req [:headers "content-type"])))
        (is (nil? (get-in req [:headers "typesafe-danger-zone-images"])))
        (is (= decide-request (ts/read-json (:body req))))
        (is (not (str/includes? (:body req) "tk")))
        (testing "noul"
          (is (= {"type" "noul" "noul" 0.93} (ts/answer r "is_spam")))
          (is (= 0.93 (get (ts/answer r :is_spam) "noul")))
          (is (nil? (ts/choice r "is_spam")))
          (is (nil? (ts/probabilities r "is_spam"))))
        (testing "choice"
          (is (= "angry" (ts/choice r "tone")))
          (is (= "angry" (ts/choice r :tone)))
          (is (= {"angry" 0.8 "calm" 0.2} (ts/probabilities r "tone")))
          (is (= 0.8 (get (ts/answer r "tone") "confidence"))))
        (testing "score"
          (is (= 1.7 (get (ts/answer r "urgency") "score")))
          (is (nil? (ts/choice r "urgency")))
          (is (= {"0" 0.1 "1" 0.1 "2" 0.8} (ts/probabilities r "urgency")))
          (is (= "high" (get-in (ts/answer r "urgency") ["legend" "2"]))))
        (is (= 42 (get-in r ["usage" "input_tokens"])))))))

(deftest accessors-never-throw
  (doseq [r [nil {} {"answers" nil} {"answers" []} {"answers" {"q" "x"}} "str"]]
    (is (nil? (ts/answer r "q")) (pr-str r))
    (is (nil? (ts/choice r "q")))
    (is (nil? (ts/probabilities r "q"))))
  (is (nil? (ts/choice {"answers" {"q" {"type" "choice" "choice" 3}}} "q")))
  (let [r {"answers" {"q" {"type" "choice" "choice" "a" "probabilities" {"a" 1.0}}}}]
    (doseq [q [nil 0 1.5 {}]]
      (is (nil? (ts/answer r q)) (pr-str q))
      (is (nil? (ts/choice r q)))
      (is (nil? (ts/probabilities r q))))))

(deftest danger-zone-headers-and-per-call-headers
  (with-server
    (fn [_ _] (ok decide-response))
    (fn [port calls]
      (let [c (ts/client {:api-key "k" :base-url (base-url port)})]
        (ts/decide c decide-request {:images? true :long-context? true :headers {"X-Trace" "t1"}})
        (let [h (:headers (first @calls))]
          (is (= "true" (get h "typesafe-danger-zone-images")))
          (is (= "true" (get h "typesafe-danger-zone-long-context")))
          (is (= "t1" (get h "x-trace"))))))))

(deftest base-url-and-extra-header-override
  (with-server
    (fn [_ _] (ok decide-response))
    (fn [port calls]
      (let [c (ts/client {:api-key "sy-key" :base-url (str (base-url port) "/")
                          :headers {"X-Switchyard-Provider" "experiential"}})]
        (is (= {"x-switchyard-provider" "experiential"} (:headers c)))
        (ts/decide c decide-request)
        (ts/models-list c)
        (doseq [req @calls]
          (is (= "experiential" (get-in req [:headers "x-switchyard-provider"])))
          (is (= "Bearer sy-key" (get-in req [:headers "authorization"]))))
        (is (= ["/v1/systemone" "/v1/models"] (mapv :path @calls))))))
  (testing "TYPESAFE_BASE_URL via the injected getenv; :base-url wins over it"
    (with-redefs [tools.agents.typesafe/getenv #(when (= % "TYPESAFE_BASE_URL") "http://env.test")]
      (is (= "http://env.test" (:base-url (ts/client {:api-key "k"}))))
      (is (= ts/experiential-base-url (:base-url (ts/client {:api-key "k" :base-url ts/experiential-base-url})))))))

;; ---------------------------------------------------------------------------
;; models-list
;; ---------------------------------------------------------------------------

(deftest models-list-gets-v1-models
  (with-server
    (fn [_ _] (ok "{\"models\":[\"jev-latest\",\"jev-2026-10\"]}"))
    (fn [port calls]
      (let [c (ts/client {:api-key "k" :base-url (base-url port)})]
        (is (= {"models" ["jev-latest" "jev-2026-10"]} (ts/models-list c)))
        (let [req (first @calls)]
          (is (= "GET" (:method req)))
          (is (= "/v1/models" (:path req)))
          (is (= "Bearer k" (get-in req [:headers "authorization"])))
          (is (nil? (get-in req [:headers "content-type"]))))))))

;; ---------------------------------------------------------------------------
;; Errors and retries
;; ---------------------------------------------------------------------------

(def ^:private validation-body
  (str "{\"detail\":[{\"loc\":[\"body\",\"questions\",\"tone\",\"criteria\"],"
       "\"msg\":\"Field required\",\"type\":\"missing\"}]}"))

(deftest status-422-is-typed-with-decoded-detail
  (with-server
    (fn [_ _] {:status 422 :headers {"x-request-id" "r1"} :body validation-body})
    (fn [port calls]
      (let [c (ts/client {:api-key "k" :base-url (base-url port)})
            e (try (ts/decide c decide-request) nil (catch Exception e e))
            d (ex-data e)]
        (is (= :tools.agents.typesafe/unprocessable-entity-error (:type d)))
        (is (= 422 (:status d)))
        (is (= validation-body (:body d)))
        (is (= "r1" (get-in d [:headers "x-request-id"])))
        (is (= [{"loc" ["body" "questions" "tone" "criteria"] "msg" "Field required" "type" "missing"}]
               (:detail d)))
        (is (= 0 (:retries-taken d)))
        (is (str/starts-with? (ex-message e) "tools.agents.typesafe/decide: HTTP 422 body.questions.tone.criteria: Field required"))
        (is (= 1 (count @calls)) "422 is not retried")))))

(deftest gateway-error-envelope-gives-the-message
  ;; Vercel AI Gateway's /typesafe route, a free-tier key on a gated model
  (let [body "{\"error\":{\"message\":\"Free tier users do not have access to this model.\",\"type\":\"no_providers_available\"}}"]
    (with-server
      (fn [_ _] {:status 403 :body body})
      (fn [port _]
        (let [c (ts/client {:api-key "k" :base-url (base-url port)})
              e (try (ts/decide c decide-request) nil (catch Exception e e))]
          (is (= :tools.agents.typesafe/permission-denied-error (:type (ex-data e))))
          (is (= body (:body (ex-data e))))
          (is (nil? (:detail (ex-data e))))
          (is (= "tools.agents.typesafe/decide: HTTP 403 Free tier users do not have access to this model."
                 (ex-message e))))))))

(deftest status-types
  (doseq [[status body t] [[401 "{\"detail\":\"Not authenticated\"}" :tools.agents.typesafe/authentication-error]
                           [404 "" :tools.agents.typesafe/not-found-error]
                           [500 "boom" :tools.agents.typesafe/internal-server-error]]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status status :headers {} :body body}))
          c (ts/client {:api-key "k" :base-url "http://x.test" :http http})
          e (try (ts/decide c decide-request) nil (catch Exception e e))]
      (is (= t (:type (ex-data e))) (str status))
      (is (= 1 (count @calls)) (str status " not retried"))
      (when (= 401 status) (is (str/ends-with? (ex-message e) "HTTP 401 Not authenticated"))))))

(deftest status-429-is-retried-then-succeeds
  (no-sleep
   #(with-server
      (fn [_ n] (if (zero? n) {:status 429 :headers {} :body "{\"detail\":\"slow down\"}"} (ok decide-response)))
      (fn [port calls]
        (let [c (ts/client {:api-key "k" :base-url (base-url port)})]
          (is (= "angry" (ts/choice (ts/decide c decide-request) "tone")))
          (is (= 2 (count @calls)))
          (is (= (:body (first @calls)) (:body (second @calls)))))))))

(deftest status-529-spends-the-budget-then-throws-typed
  (no-sleep
   #(with-server
      (fn [_ _] {:status 529 :headers {"retry-after" "1"} :body "{\"detail\":\"overloaded\"}"})
      (fn [port calls]
        (let [c (ts/client {:api-key "k" :base-url (base-url port) :max-retries 3})
              d (ex-data (try (ts/decide c decide-request) nil (catch Exception e e)))]
          (is (= :tools.agents.typesafe/overloaded-error (:type d)))
          (is (= 529 (:status d)))
          (is (= 3 (:retries-taken d)))
          (is (= "1" (get-in d [:headers "retry-after"])))
          (is (= 4 (count @calls))))))))

(deftest connection-failure-is-retried-then-typed
  (no-sleep
   #(let [c (ts/client {:api-key "k" :base-url (base-url (closed-port)) :max-retries 1})
          d (ex-data (try (ts/models-list c) nil (catch Exception e e)))]
      (is (= :tools.agents.typesafe/api-connection-error (:type d)))
      (is (= 1 (:retries-taken d))))))

(deftest malformed-2xx-is-a-parse-error-not-retried
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{bad"}))
        c (ts/client {:api-key "k" :base-url "http://x.test" :http http})
        e (try (ts/decide c decide-request) nil (catch Exception e e))]
    (is (= :tools.agents.typesafe/json-parse-error (:type (ex-data e))))
    (is (= 1 (count @calls)))))

(deftest retry-policy-is-pure
  (is (every? ts/retryable-status? [429 529]))
  (is (not-any? ts/retryable-status? [nil 400 401 422 500 503]))
  (is (= 500 (ts/retry-delay-ms 0 (constantly 0.0))))
  (is (= 1000 (ts/retry-delay-ms 1 (constantly 0.0))))
  (is (= 8000 (ts/retry-delay-ms 10 (constantly 0.0))))
  (is (= 6008 (ts/retry-delay-ms 10 (constantly 0.999999)))))

;; ---------------------------------------------------------------------------
;; What cannot be sent is refused before a request, and never retried
;; ---------------------------------------------------------------------------

(defn- thrown [f] (try (f) nil (catch Throwable e e)))

(defn- texts
  "Everything a log could show of e: messages and ex-data down the cause chain."
  [e]
  (apply str (map #(str % (pr-str (ex-data %))) (take-while some? (iterate ex-cause e)))))

(defn- refused
  "[:type, requests sent, sleeps] of a decide that has to throw."
  [client & [opts]]
  (let [{:keys [http calls]} (recording-http (fn [_] (ok "{}")))
        sleeps (atom 0)
        e      (binding [ts/*sleep-fn* (fn [_] (swap! sleeps inc))]
                 (thrown #(ts/decide (merge {:http http} client) {"model" "m"} opts)))]
    (is (not (str/includes? (texts e) "SECRET")))
    [(:type (ex-data e)) (count @calls) @sleeps]))

(deftest an-unusable-api-key-is-refused-and-not-shown
  (doseq [k ["SECRET\n" (str "SECRET" (char 0)) (str "SECRET" (char 0x4e2d)) (str "SECRET" (char 0xe9)) "SEC\tRET" 'SECRET]]
    (testing "when the client is built, from the option or the environment"
      (doseq [f [#(ts/client {:api-key k}) #(ts/resolve-credentials {} (constantly (str k "\n")))]]
        (let [e (thrown f)]
          (is (= :tools.agents.typesafe/invalid-credentials (:type (ex-data e))))
          (is (not (str/includes? (texts e) "SECRET"))))))
    (testing "after assoc"
      (is (= [:tools.agents.typesafe/invalid-credentials 0 0]
             (refused (assoc (ts/client {:api-key "k"}) :api-key k)))))))

(deftest an-http-or-json-option-that-cannot-be-used-is-named
  (doseq [[option bads] {:http ["x" {:method :get} :kw 5] :json ["x" {} {:read ts/read-json} {:read 1 :write 2} 5]}
          bad           bads]
    (testing (pr-str option bad)
      (is (= {:type :tools.agents.typesafe/invalid-options :option option} (ex-data (thrown #(ts/client {:api-key "k" option bad})))))
      (let [{:keys [http calls]} (recording-http (fn [_] (ok "{}")))
            client (assoc (ts/client {:api-key "k" :base-url "http://127.0.0.1:1" :http http}) option bad)
            e      (binding [ts/*sleep-fn* (fn [_] (throw (Error. "retried")))] (thrown #(ts/decide client {"model" "m"})))]
        (is (= {:type :tools.agents.typesafe/invalid-options :option option} (ex-data e)) "after assoc")
        (is (empty? @calls))))))

(deftest nil-transport-or-codec-on-a-client-is-the-built-in-one ; R116
  (let [{:keys [http calls]} (recording-http (fn [_] (ok "{\"b\":2}")))
        mine   (fn [_] (throw (Error. "the codec of the client")))
        client (ts/client {:api-key "k" :base-url (base-url (closed-port)) :max-retries 0 :http http :json {:read mine :write mine}})
        e      (thrown #(ts/decide (assoc client :http nil :json nil) {:a 1}))]
    ;; Nothing listens there: the built-in transport tried.
    (is (= :tools.agents.typesafe/api-connection-error (:type (ex-data e))))
    (is (instance? java.net.ConnectException (some-> e ex-cause)) (str e))
    (is (empty? @calls))
    (is (= {"b" 2} (ts/decide (assoc client :json nil) {:a 1})))
    (is (= ["{\"a\":1}"] (map :body @calls)))))

(deftest a-request-that-cannot-be-built-is-not-retried
  ;; The built-in transport, so an address where nobody listens: a case that
  ;; is not refused must not reach the provider.
  (let [client (ts/client {:api-key "k" :base-url (base-url (closed-port))})]
    (doseq [[client opts type data]
            [[(ts/client {:api-key "k" :base-url "http://SECRET host"}) nil :tools.agents.typesafe/invalid-options {:option :base-url}]
             [(assoc client :base-url "SECRET/x") nil :tools.agents.typesafe/invalid-options {:option :base-url}]
             [(assoc client :timeout-ms ##Inf) nil :tools.agents.typesafe/invalid-options {:option :timeout-ms}]
             [client {:headers {"x-a" "SECRET\n"}} :tools.agents.typesafe/invalid-request {:header "x-a"}]
             [client {:headers {"x-a" (str "SECRET" (char 0xe9))}} :tools.agents.typesafe/invalid-request {:header "x-a"}]
             [client {:headers {"Host" "SECRET"}} :tools.agents.typesafe/invalid-request {:header "host"}]
             [client {:headers {"Authorization" "SECRET\n"}} :tools.agents.typesafe/invalid-credentials {:header "authorization"}]]]
      (let [sleeps (atom 0)
            e      (binding [ts/*sleep-fn* (fn [_] (swap! sleeps inc))]
                     (thrown #(ts/decide client {"model" "m"} opts)))]
        (is (= [type data 0] [(:type (ex-data e)) (select-keys (ex-data e) [:option :header]) @sleeps]))
        (is (not (str/includes? (texts e) "SECRET")))))))

(defn- with-env [env f]
  (with-redefs [tools.agents.typesafe/getenv env] (f)))

(deftest a-blank-variable-is-unset-and-a-blank-option-is-refused
  (doseq [blank ["" "  "]]
    (with-env {"TYPESAFE_BASE_URL" blank "TYPESAFE_API_KEY" "k"}
      #(is (= ["k" ts/default-base-url] ((juxt :api-key :base-url) (ts/client)))))
    (with-env (constantly blank)
      #(is (= :tools.agents.typesafe/missing-credentials (:type (ex-data (thrown ts/client))))))
    (is (= :tools.agents.typesafe/invalid-credentials (:type (ex-data (thrown #(ts/client {:api-key blank}))))))
    (is (= {:type :tools.agents.typesafe/invalid-options :option :base-url}
           (ex-data (thrown #(ts/client {:api-key "k" :base-url blank})))))))

(deftest user-information-in-the-base-url-is-refused
  (let [bad "https://us:SECRET@fake.example"]
    (doseq [f [#(ts/client {:api-key "k" :base-url bad})
               #(with-env {"TYPESAFE_BASE_URL" bad} (fn [] (ts/client {:api-key "k"})))]]
      (let [e (thrown f)]
        (is (= {:type :tools.agents.typesafe/invalid-options :option :base-url} (ex-data e)))
        (is (not (str/includes? (texts e) "SECRET")))))
    (is (= [:tools.agents.typesafe/invalid-options 0 0]
           (refused (assoc (ts/client {:api-key "k"}) :base-url bad))))))

(deftest max-retries-is-normalised-or-refused
  (doseq [[n sent] {0 1, 3 4, -3 1, 1.9 2, nil 3, "2" 3}]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status 529 :headers {} :body ""}))]
      (no-sleep (fn []
                  (thrown #(ts/decide (ts/client {:api-key "k" :http http :max-retries n}) {}))
                  (is (= sent (count @calls)) (pr-str n))
                  (reset! calls [])
                  (thrown #(ts/decide (assoc (ts/client {:api-key "k" :http http}) :max-retries n) {}))
                  (is (= sent (count @calls)) (str "after assoc: " (pr-str n)))))))
  (doseq [n [##NaN ##Inf ##-Inf 1e300 10000000000000000000N]]
    (is (= {:type :tools.agents.typesafe/invalid-options :option :max-retries}
           (ex-data (thrown #(ts/client {:api-key "k" :max-retries n})))) (pr-str n))
    (is (= [:tools.agents.typesafe/invalid-options 0 0]
           (refused (assoc (ts/client {:api-key "k"}) :max-retries n))) (pr-str n))))

(deftest a-body-no-transport-may-return-is-a-connection-error
  (doseq [status [200 500] body [42 {}]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status status :headers {} :body body}))
          e (no-sleep (fn [] (thrown #(ts/decide (ts/client {:api-key "k" :http http :max-retries 1}) {}))))]
      (is (= [:tools.agents.typesafe/api-connection-error 2] [(:type (ex-data e)) (count @calls)]) (pr-str status body)))))

(deftest probabilities-only-for-choice-and-score
  (let [response {"answers" (into {} (for [t ["noul" "box" "choice" "score" "other"]]
                                       [t {"type" t "probabilities" {"a" 0.5}}]))}]
    (is (= {"noul" nil "box" nil "choice" {"a" 0.5} "score" {"a" 0.5} "other" nil}
           (into {} (map #(vector % (ts/probabilities response %))) (keys (get response "answers")))))))

;; ---------------------------------------------------------------------------
;; The rest of the TypeSafe table in docs/qa/core.md
;; ---------------------------------------------------------------------------

(deftest a-header-of-the-call-wins-whatever-its-case
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
        c (ts/client {:api-key "k" :base-url "http://x" :http http :headers {"X-Trace" "client" "x-only" "client"}})]
    (ts/decide c {} {:headers {"x-TRACE" "call"}})
    (is (= {"x-trace" "call" "x-only" "client" "authorization" "Bearer k"}
           (select-keys (:headers (first @calls)) ["x-trace" "X-Trace" "x-TRACE" "x-only" "authorization"])))))

(deftest every-status-has-its-type-message-and-retry-rule
  (doseq [[status type retried?]
          [[302 "api-status-error"] [400 "bad-request-error"] [401 "authentication-error"] [403 "permission-denied-error"]
           [404 "not-found-error"] [422 "unprocessable-entity-error"] [429 "rate-limit-error" true]
           [500 "internal-server-error"] [503 "internal-server-error"] [529 "overloaded-error" true]]
          [body message] [["{\"detail\":\"text\"}" "text"] ["{\"error\":{\"message\":\"gateway\"}}" "gateway"] ["" (str status)]]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status status :headers {"retry-after" "30"} :body body}))
          sleeps (atom [])
          client (ts/client {:api-key "k" :base-url "http://x" :http http :max-retries 1})
          e      (binding [ts/*sleep-fn* #(swap! sleeps conj %)]
                   (try (ts/decide client {}) nil (catch Exception e e)))]
      (is (= [(keyword "tools.agents.typesafe" type) status] ((juxt :type :status) (ex-data e))))
      (is (str/includes? (ex-message e) message) (str status " " (pr-str body)))
      (is (= (if retried? [2 1] [1 0]) [(count @calls) (count @sleeps)]) (str status))
      (is (every? #(<= 374 % 500) @sleeps) "the computed delay, not the 30 s of the header"))))

(deftest an-empty-2xx-is-nil
  (doseq [body ["" nil]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body body}))]
      (is (nil? (ts/decide (ts/client {:api-key "k" :base-url "http://x" :http http}) {})))
      (is (= 1 (count @calls))))))

(deftest a-non-2xx-without-a-body-is-its-status
  (let [{:keys [http]} (recording-http (fn [_] {:status 500 :headers {} :body nil}))]
    (is (= [:tools.agents.typesafe/internal-server-error 500]
           ((juxt :type :status) (ex-data (thrown #(ts/decide (ts/client {:api-key "k" :base-url "http://x" :http http}) {}))))))))

(deftest a-path-that-leaves-the-base-url-is-refused
  (doseq [base ["https://fake.example" "https://fake.example/"]
          path ["@evil.example/x" ".evil.example/x" ":80/x" "v1/models" "" nil 42 :v1]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
          e (thrown #(ts/request! (ts/client {:api-key "SECRET" :base-url base :http http}) {:method :get :path path}))]
      (is (= [{:type :tools.agents.typesafe/invalid-request} 0] [(ex-data e) (count @calls)]) (pr-str base path))
      (is (not (str/includes? (texts e) "SECRET"))))))

(deftest a-bad-path-is-not-blamed-on-the-base-url
  (let [e (thrown #(ts/request! (ts/client {:api-key "k" :base-url "http://127.0.0.1:1"}) {:path "/v1/SECRET x"}))]
    (is (= {:type :tools.agents.typesafe/invalid-request} (ex-data e)))
    (is (str/includes? (str (ex-message e)) ":path"))
    (is (not (str/includes? (texts e) "SECRET"))))
  (is (= {:type :tools.agents.typesafe/invalid-options :option :base-url}
         (ex-data (thrown #(ts/request! (ts/client {:api-key "k" :base-url "http://fake example"}) {:path "/v1/a b"}))))))
