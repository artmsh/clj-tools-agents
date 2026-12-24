(ns tools.agents.gemini-test
  "Pure logic — zero I/O, zero network, identical on JVM Clojure and
   Babashka. Mock-server / transport-level coverage lives in
   tools.agents.gemini.live-test."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.gemini :as g]
            [tools.agents.simulation :as sim]
            [tools.agents.stream :as stream]
            [tools.agents.token :as token]
            [tools.agents.test-support :refer [closed-port recording-http input-stream recording-codec throwing-codec]]))

;; ---------------------------------------------------------------------------
;; JSON codec
;; ---------------------------------------------------------------------------

;; Codec behaviour is tested once, in tools.agents.json-test. This pins the
;; wrapper wiring and this namespace's documented error contract.

(deftest json-codec-error-contract
  (is (= {"a" [1 "x"]} (g/read-json (g/write-json {:a [1 "x"]}))))
  (testing "every character below 0x20 is \\u00XX-escaped"
    (is (= "\"a\\u0001b\"" (g/write-json (str "a" (char 1) "b")))))
  (testing "encode"
    (let [e (try (g/write-json {"n" 2/3}) nil (catch Exception e e))]
      (is (= :tools.agents.gemini/json-encode-error (:type (ex-data e))))
      (is (clojure.string/starts-with? (ex-message e) "tools.agents.gemini/write-json: "))))
  (testing "parse"
    (doseq [bad ["{bad" "010"]]
      (let [e (try (g/read-json bad) nil (catch Exception e e))]
        (is (= :tools.agents.gemini/json-parse-error (:type (ex-data e))) bad)
        (is (clojure.string/starts-with? (ex-message e) "tools.agents.gemini/read-json: ") bad)))))

;; ---------------------------------------------------------------------------
;; Credential resolution
;; ---------------------------------------------------------------------------

(deftest resolve-credentials-explicit-api-key-wins
  (is (= {:api-key "explicit"}
         (g/resolve-credentials {:api-key "explicit"} (fn [_] "from-env")))))

(deftest resolve-credentials-falls-back-to-google-api-key
  (is (= {:api-key "g-key"}
         (g/resolve-credentials {} (fn [n] (when (= n "GOOGLE_API_KEY") "g-key"))))))

(deftest resolve-credentials-falls-back-to-gemini-api-key
  (is (= {:api-key "gem-key"}
         (g/resolve-credentials {} (fn [n] (when (= n "GEMINI_API_KEY") "gem-key"))))))

(deftest resolve-credentials-google-api-key-env-beats-gemini-api-key-env
  (is (= {:api-key "g-key"}
         (g/resolve-credentials {} (fn [n] (case n "GOOGLE_API_KEY" "g-key" "GEMINI_API_KEY" "gem-key" nil))))))

(deftest resolve-credentials-throws-before-any-network-call
  (let [e (try (g/resolve-credentials {} (fn [_] nil)) nil (catch Exception e e))]
    (is (some? e))
    (is (= :tools.agents.gemini/missing-credentials (:type (ex-data e))))))

(deftest client-returns-gemini-client-record
  (let [client (g/client {:api-key "k"})]
    (is (record? client))
    (is (= "k" (:api-key client)))
    (is (record? (assoc client :base-url "http://example.test")))))

;; ---------------------------------------------------------------------------
;; output-text
;; ---------------------------------------------------------------------------

(deftest output-text-joins-text-parts
  (is (= "hello world"
         (g/output-text {"candidates" [{"content" {"parts" [{"text" "hello "} {"text" "world"}]}}]}))))

(deftest output-text-skips-thought-parts
  (is (= "answer"
         (g/output-text {"candidates" [{"content" {"parts" [{"text" "reasoning..." "thought" true}
                                                              {"text" "answer"}]}}]}))))

(deftest output-text-nil-when-no-candidates
  (is (nil? (g/output-text {})))
  (is (nil? (g/output-text {"candidates" []}))))

(deftest output-text-nil-when-no-text-parts
  (is (nil? (g/output-text {"candidates" [{"content" {"parts" [{"functionCall" {"name" "f"}}]}}]}))))

(deftest output-text-nil-when-content-missing
  (is (nil? (g/output-text {"candidates" [{}]}))))

;; ---------------------------------------------------------------------------
;; Retry policy
;; ---------------------------------------------------------------------------

(deftest retryable-status-matches-python-genai-set
  (is (every? true? (map g/retryable-status? [408 429 500 502 503 504])))
  (is (not (g/retryable-status? 409)))
  (is (not (g/retryable-status? 400)))
  (is (not (g/retryable-status? 404)))
  (is (not (g/retryable-status? nil))))

(deftest retry-delay-ms-exponential-with-jitter
  ;; n=0: initial(1000) * 2^0 + jitter[0,1000) => [1000,2000)
  (is (<= 1000 (g/retry-delay-ms 0 (constantly 0.0)) 1999))
  (is (= 1999 (g/retry-delay-ms 0 (constantly 0.999))))
  ;; n=1: 1000*2 = 2000 + jitter
  (is (<= 2000 (g/retry-delay-ms 1 (constantly 0.0))))
  ;; n=6: 1000*64=64000, capped at max 60000 regardless of jitter
  (is (= 60000 (g/retry-delay-ms 6 (constantly 0.999)))))

;; ---------------------------------------------------------------------------
;; Contents-list helpers
;; ---------------------------------------------------------------------------

(deftest add-user-message-appends
  (is (= [{"role" "user" "parts" [{"text" "hi"}]}]
         (g/add-user-message [] "hi"))))

(deftest add-model-message-appends
  (is (= [{"role" "model" "parts" [{"text" "hi there"}]}]
         (g/add-model-message [] "hi there"))))

(deftest contents-helpers-compose
  (is (= [{"role" "user" "parts" [{"text" "hi"}]}
          {"role" "model" "parts" [{"text" "hello"}]}]
         (-> [] (g/add-user-message "hi") (g/add-model-message "hello")))))

;; ---------------------------------------------------------------------------
;; Stream accumulation (pure)
;; ---------------------------------------------------------------------------

(defn- cand [parts & {:as extra}]
  (merge {"content" {"role" "model" "parts" parts} "index" 0} extra))

(deftest accumulate-chunk-arities
  (is (nil? (g/accumulate-chunk)))
  (is (= {"a" 1} (g/accumulate-chunk {"a" 1})))
  (is (nil? (g/accumulate-stream [])))
  (is (= "ab" (g/output-text (transduce identity g/accumulate-chunk
                                        [{"candidates" [(cand [{"text" "a"}])]}
                                         {"candidates" [(cand [{"text" "b"}])]}])))))

(deftest accumulate-keeps-thought-and-answer-text-apart
  (let [r (g/accumulate-stream
           [{"candidates" [(cand [{"text" "think " "thought" true}])]}
            {"candidates" [(cand [{"text" "more" "thought" true}])]}
            {"candidates" [(cand [{"text" "Ans" "thoughtSignature" "sig1"}])]}
            {"candidates" [(cand [{"text" "wer"}])]}
            {"candidates" [(cand [{"text" "." "thoughtSignature" "sig2"}] "finishReason" "STOP")]}])]
    (is (= [{"text" "think more" "thought" true}
            {"text" "Answer." "thoughtSignature" "sig2"}]
           (get-in r ["candidates" 0 "content" "parts"])))
    (is (= "Answer." (g/output-text r)))))

(deftest accumulate-non-text-parts-arrive-whole
  (let [fc {"functionCall" {"name" "get_weather" "args" {"city" "Kyiv"}}}
        r  (g/accumulate-stream
            [{"candidates" [(cand [{"text" "Let me check. "}])]}
             {"candidates" [(cand [fc])]}
             {"candidates" [(cand [{"text" "Done"}] "finishReason" "STOP")]}])]
    (is (= [{"text" "Let me check. "} fc {"text" "Done"}]
           (get-in r ["candidates" 0 "content" "parts"])))))

(deftest accumulate-joins-adjacent-code-execution-parts
  (let [r (g/accumulate-stream
           [{"candidates" [(cand [{"executableCode" {"language" "PYTHON" "code" "print("}}])]}
            {"candidates" [(cand [{"executableCode" {"language" "PYTHON" "code" "1)"}}])]}
            {"candidates" [(cand [{"codeExecutionResult" {"outcome" "OUTCOME_UNSPECIFIED" "output" "1"}}])]}
            {"candidates" [(cand [{"codeExecutionResult" {"outcome" "OUTCOME_OK" "output" "\n"}}])]}])]
    (is (= [{"executableCode" {"language" "PYTHON" "code" "print(1)"}}
            {"codeExecutionResult" {"outcome" "OUTCOME_OK" "output" "1\n"}}]
           (get-in r ["candidates" 0 "content" "parts"])))))

(deftest accumulate-groups-candidates-by-index-into-a-sorted-vector
  (let [r (g/accumulate-stream
           [{"candidates" [{"index" 1 "content" {"role" "model" "parts" [{"text" "B1"}]}}]}
            {"candidates" [{"content" {"role" "model" "parts" [{"text" "A1"}]}}
                           {"index" 1 "content" {"parts" [{"text" "B2"}]}}]}
            {"candidates" [{"index" 0 "content" {"parts" [{"text" "A2"}]} "finishReason" "STOP"}
                           {"index" 1 "finishReason" "MAX_TOKENS"
                            "safetyRatings" [{"category" "HARM_CATEGORY_HARASSMENT" "probability" "LOW"}]}]}])
        [a b] (get r "candidates")]
    (is (vector? (get r "candidates")))
    (is (= "A1A2" (g/output-text r)) "output-text reads candidate index 0")
    (is (= [{"text" "A1A2"}] (get-in a ["content" "parts"])))
    (is (= [{"text" "B1B2"}] (get-in b ["content" "parts"])))
    (is (= "model" (get-in b ["content" "role"])) "role from the first chunk that had one")
    (is (= "MAX_TOKENS" (get b "finishReason")))
    (is (= "LOW" (get-in b ["safetyRatings" 0 "probability"])))
    (is (g/stream-complete? r))
    (is (false? (g/stream-complete? (update r "candidates" #(assoc-in % [1 "finishReason"] nil))))
        "every candidate needs a finishReason")))

(deftest accumulate-top-level-fields
  (let [r (g/accumulate-stream
           [{"candidates" [(cand [{"text" "a"}])] "usageMetadata" {"totalTokenCount" 3}
             "modelVersion" "m1" "responseId" "r" "promptFeedback" {"safetyRatings" []}}
            {"candidates" [(cand [{"text" "b"}])] "usageMetadata" {"totalTokenCount" 5}
             "promptFeedback" {"blockReason" "later"}}
            {"candidates" [(cand [] "finishReason" "STOP")] "modelVersion" "m2"}])]
    (is (= {"totalTokenCount" 5} (get r "usageMetadata")) "last non-nil")
    (is (= "m2" (get r "modelVersion")))
    (is (= "r" (get r "responseId")))
    (is (= {"safetyRatings" []} (get r "promptFeedback")) "first promptFeedback wins")
    (is (= "ab" (g/output-text r)))))

(deftest accumulate-blocked-prompt
  (let [r (g/accumulate-stream [{"promptFeedback" {"blockReason" "SAFETY"}
                                 "usageMetadata" {"promptTokenCount" 4}}])]
    (is (nil? (g/output-text r)))
    (is (g/stream-complete? r))
    (is (false? (g/stream-complete? {})))
    (is (false? (g/stream-complete? nil)))
    (is (false? (g/stream-complete? {"candidates" []})))))

(deftest accumulate-throws-typed-on-an-error-chunk
  (let [e (try (g/accumulate-stream [{"candidates" [(cand [{"text" "a"}])]}
                                     {"error" {"code" 429 "message" "quota" "status" "RESOURCE_EXHAUSTED"}}])
               nil (catch Exception e e))]
    (is (= :tools.agents.gemini/resource-exhausted-error (:type (ex-data e))))
    (is (= 429 (:status (ex-data e))))
    (is (str/starts-with? (ex-message e) "tools.agents.gemini/accumulate-chunk: stream error 429 quota")))
  (let [e (try (g/accumulate-chunk nil {"error" {"message" "no code"}}) nil (catch Exception e e))]
    (is (= :tools.agents.gemini/api-status-error (:type (ex-data e))))
    (is (nil? (:status (ex-data e))))))

;; ---------------------------------------------------------------------------
;; Injected :http (#10) — every exchange goes through the caller's fn
;; ---------------------------------------------------------------------------

(defn- fake-client [http & {:as extra}]
  (g/client (merge {:api-key "k" :base-url "https://fake.example" :http http} extra)))

(deftest injected-http-carries-generate-content
  (let [{:keys [http calls]} (recording-http
                              (fn [_] {:status 200 :headers {}
                                       :body "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]}}]}"}))
        r (g/generate-content (fake-client http) "gemini-x" {"contents" []})]
    (is (= "hi" (g/output-text r)))
    (let [[req & more] @calls]
      (is (empty? more))
      (is (= :post (:method req)))
      (is (= "https://fake.example/v1beta/models/gemini-x:generateContent" (:url req)))
      (is (= "k" (get (:headers req) "x-goog-api-key")))
      (is (= {"contents" []} (g/read-json (:body req)))))))

(deftest injected-http-carries-a-stream
  (let [sse (slurp "test/resources/sse/gemini-text.sse")]
    (doseq [[label body-fn] [["InputStream body" input-stream] ["String body (lenient)" identity]]]
      (testing label
        (let [{:keys [http calls]} (recording-http (fn [_] {:status 200
                                                            :headers {"content-type" "text/event-stream"}
                                                            :body (body-fn sse)}))
              s (g/generate-content-stream (fake-client http) "gemini-x" {"contents" []})
              r (g/accumulate-stream s)]
          (is (= "Once upon a time, in a town with a magic backpack..." (g/output-text r)))
          (is (g/stream-complete? r))
          (is (= :eof (stream/outcome s)))
          (is (= :stream (:as (first @calls))))
          (is (= "https://fake.example/v1beta/models/gemini-x:streamGenerateContent?alt=sse"
                 (:url (first @calls)))))))))

(deftest injected-http-transport-failure-is-retried-then-typed
  (let [{:keys [http calls]} (recording-http (fn [_] (throw (java.io.IOException. "reset"))))
        e (binding [g/*sleep-fn* (fn [_])]
            (try (g/generate-content (fake-client http :max-retries 1) "m" {}) nil
                 (catch Exception e e)))]
    (is (= :tools.agents.gemini/api-connection-error (:type (ex-data e))))
    (is (= 2 (count @calls)))))

(deftest invalid-http-option-is-rejected-at-construction
  (doseq [bad [nil "request!" {:method :get} :http]]
    (let [e (try (g/client {:api-key "k" :http bad}) nil (catch Exception e e))]
      (is (= :tools.agents.gemini/invalid-options (:type (ex-data e))) (pr-str bad))))
  (is (not (contains? (g/client {:api-key "k"}) :http)) "absent unless injected"))

;; ---------------------------------------------------------------------------
;; Injected :json (#10)
;; ---------------------------------------------------------------------------

(deftest injected-json-encodes-and-decodes-the-wire
  (let [{:keys [json reads writes]} (recording-codec)
        {:keys [http calls]} (recording-http
                              (fn [req]
                                {:status 200 :headers {}
                                 :body (if (= :stream (:as req))
                                         (input-stream (slurp "test/resources/sse/gemini-text.sse"))
                                         "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]}}]}")}))
        c (fake-client http :json json)]
    (is (= "hi" (g/output-text (g/generate-content c "m" {"contents" []}))))
    (is (= [1 1] [@writes @reads]))
    (is (str/starts-with? (:body (first @calls)) " "))
    (is (g/stream-complete? (g/accumulate-stream (g/generate-content-stream c "m" {"contents" []}))))
    (is (< 1 @reads) "stream chunks decode through the codec")))

(deftest injected-json-errors-are-this-namespaces-types
  (let [{:keys [http]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
        thrown (fn [f] (try (f) nil (catch Exception e e)))
        enc (thrown #(g/generate-content (fake-client http :json throwing-codec) "m" {}))
        dec (thrown #(g/generate-content (fake-client http :json (assoc throwing-codec :write g/write-json)) "m" {}))]
    (is (= :tools.agents.gemini/json-encode-error (:type (ex-data enc))))
    (is (= "codec write boom" (ex-message (ex-cause enc))))
    (is (= :tools.agents.gemini/json-parse-error (:type (ex-data dec))))
    (is (= "codec read boom" (ex-message (ex-cause dec))))))

(deftest invalid-json-option-is-rejected-at-construction
  (let [e (try (g/client {:api-key "k" :json {:read g/read-json}}) nil (catch Exception e e))]
    (is (= :tools.agents.gemini/invalid-options (:type (ex-data e))))))

;; ---------------------------------------------------------------------------
;; Default timeouts (python-genai has none; this library uses the other SDKs')
;; ---------------------------------------------------------------------------

(deftest client-timeouts-default-to-600-s-and-5-s
  (let [c (g/client {:api-key "k"})]
    (is (= [600000 5000] [(:timeout-ms c) (:connect-timeout-ms c)])))
  (let [c (g/client {:api-key "k" :timeout-ms nil :connect-timeout-ms 100})]
    (is (= [nil 100] [(:timeout-ms c) (:connect-timeout-ms c)]) "nil disables, not defaults"))
  (doseq [[k v] [[:timeout-ms 0] [:connect-timeout-ms "5"]]]
    (let [e (try (g/client {:api-key "k" k v}) nil (catch Exception e e))]
      (is (= :tools.agents.gemini/invalid-options (:type (ex-data e))) (pr-str [k v]))
      (is (= k (:option (ex-data e)))))))

(deftest timeouts-reach-the-http-fn
  (let [{:keys [http calls]} (recording-http
                              (fn [req] {:status 200 :headers {}
                                         :body (if (= :stream (:as req)) (input-stream "") "{}")}))
        c (fake-client http)]
    (g/generate-content c "m" {})
    (g/generate-content (assoc c :timeout-ms 42 :connect-timeout-ms nil) "m" {})
    (run! identity (g/generate-content-stream (assoc c :timeout-ms 9) "m" {}))
    (is (= [[600000 5000] [42 nil] [9 5000]]
           (mapv (juxt :timeout-ms :connect-timeout-ms) @calls)))))

(deftest a-timeout-is-retried-then-typed-as-a-timed-out-connection-error
  (let [{:keys [http calls]} (recording-http (fn [_] (throw (java.net.http.HttpTimeoutException. "request timed out"))))
        e (binding [g/*sleep-fn* (fn [_])]
            (try (g/generate-content (fake-client http :max-retries 2) "m" {}) nil
                 (catch Exception e e)))]
    (is (= :tools.agents.gemini/api-connection-error (:type (ex-data e))))
    (is (true? (:timeout? (ex-data e))))
    (is (= 2 (:retries-taken (ex-data e))))
    (is (instance? java.net.http.HttpTimeoutException (ex-cause e)))
    (is (= 3 (count @calls)))))

;; ---------------------------------------------------------------------------
;; What cannot be sent is refused before a request, and never retried
;; ---------------------------------------------------------------------------

(defn- thrown [f] (try (f) nil (catch Throwable e e)))

(defn- texts
  "Everything a log could show of e: messages and ex-data down the cause chain."
  [e]
  (apply str (map #(str % (pr-str (ex-data %))) (take-while some? (iterate ex-cause e)))))

(def ^:private entry-points
  {"generate" #(g/generate-content % "m" {})
   "stream"   #(g/generate-content-stream % "m" {})
   "list"     #(g/models-list %)})

(defn- refused
  "[:type, requests sent, sleeps] of a call that has to throw."
  [client f]
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
        sleeps (atom 0)
        e      (binding [g/*sleep-fn* (fn [_] (swap! sleeps inc))]
                 (thrown #(f (assoc client :http http))))]
    (is (not (str/includes? (texts e) "SECRET")))
    [(:type (ex-data e)) (count @calls) @sleeps]))

(deftest an-unusable-api-key-is-refused-and-not-shown
  (doseq [k ["SECRET\n" (str "SECRET" (char 0)) (str "SECRET" (char 0x4e2d)) (str "SECRET" (char 0xe9)) "SEC\tRET" 'SECRET]]
    (testing "when the client is built, from the option or the environment"
      (doseq [f [#(g/client {:api-key k}) #(g/resolve-credentials {} (constantly (str k "\n")))]]
        (let [e (thrown f)]
          (is (= :tools.agents.gemini/invalid-credentials (:type (ex-data e))))
          (is (not (str/includes? (texts e) "SECRET"))))))
    (testing "after assoc"
      (doseq [[what f] entry-points]
        (is (= [:tools.agents.gemini/invalid-credentials 0 0]
               (refused (assoc (g/client {:api-key "k"}) :api-key k) f)) what)))))

(deftest a-source-without-a-usable-token-sends-nothing
  (doseq [tok [nil "" "  " 42 "SECRET\r\nx: y"]
          [what f] entry-points]
    (let [source (reify token/TokenSource (-token [_] tok) (-invalidate [_ _] true))]
      (is (= [:tools.agents.gemini/invalid-credentials 0 0]
             (refused (g/client {:credential-source source}) f))
          (str what " " (pr-str tok))))))

(deftest a-request-that-cannot-be-built-is-not-retried
  ;; The built-in transport, so an address where nobody listens: a case that
  ;; is not refused must not reach the provider.
  (doseq [nobody [(g/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port))})]
          [client type option] [[(g/client {:api-key "k" :base-url "http://SECRET host"}) :tools.agents.gemini/invalid-options :base-url]
                                [(g/client {:api-key "k" :base-url "ftp://SECRET"}) :tools.agents.gemini/invalid-options :base-url]
                                [(assoc nobody :base-url "SECRET/x") :tools.agents.gemini/invalid-options :base-url]
                                [(assoc nobody :timeout-ms ##Inf) :tools.agents.gemini/invalid-options :timeout-ms]
                                [(assoc nobody :connect-timeout-ms 0) :tools.agents.gemini/invalid-options :connect-timeout-ms]]
          [what f] entry-points]
    (let [sleeps (atom 0)
          e      (binding [g/*sleep-fn* (fn [_] (swap! sleeps inc))] (thrown #(f client)))]
      (is (= [type option 0] [(:type (ex-data e)) (:option (ex-data e)) @sleeps]) what)
      (is (not (str/includes? (texts e) "SECRET")))))
  (testing "what an injected :http throws is still a connection failure"
    (let [{:keys [http calls]} (recording-http (fn [_] (throw (IllegalArgumentException. "mine"))))
          e (binding [g/*sleep-fn* (fn [_])] (thrown #(g/generate-content (fake-client http :max-retries 1) "m" {})))]
      (is (= [:tools.agents.gemini/api-connection-error 2] [(:type (ex-data e)) (count @calls)])))))

(deftest a-model-name-cannot-change-the-endpoint
  (let [with-model {"generate" #(g/generate-content %1 %2 {})
                    "count"    #(g/count-tokens %1 %2 {})
                    "stream"   #(g/generate-content-stream %1 %2 {})
                    "get"      g/models-get}]
    (doseq [[what f] with-model]
      (testing (str what ": refused, as python-genai's t_model refuses some of them")
        (doseq [m [nil "" 42 :m "." ".." "a..b" "a?b" "a&b" "models/" "tunedModels/" "models/." "models/.." "tunedModels/a?b"
                   "/" "a//b" "/a" "a/" "a/." "a/./b" "../a" "a/../b" "models//a" "models/a/"]]
          (is (= [:tools.agents.gemini/invalid-request 0 0]
                 (refused (g/client {:api-key "k"}) #(f % m))) (pr-str m))))
      (testing (str what ": each segment after the prefix is encoded, a slash stays") ; R122
        (doseq [[m path] {"gemini-2.5-flash" "models/gemini-2.5-flash"
                          "a/b#c d%"         "models/a/b%23c%20d%25"
                          "models/a/b"       "models/a/b"
                          "google/gemini-2.5-flash" "models/google/gemini-2.5-flash"
                          "a%2Fb/c"          "models/a%252Fb/c"
                          "tunedModels/a b"  "tunedModels/a%20b"}]
          (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))]
            (f (fake-client http) m)
            (is (str/starts-with? (:url (first @calls)) (str "https://fake.example/v1beta/" path)) m)
            (is (re-matches #"[^#?]*(\?alt=sse)?" (:url (first @calls))))))))))

(defn- with-env [env f]
  (with-redefs [tools.agents.gemini/getenv env] (f)))

(deftest an-http-or-json-option-that-cannot-be-used-is-named
  (doseq [[option bads] {:http ["x" {:method :get} :kw 5] :json ["x" {} {:read g/read-json} {:read 1 :write 2} 5]}
          bad           bads]
    (testing (pr-str option bad)
      (is (= {:type :tools.agents.gemini/invalid-options :option option} (ex-data (thrown #(g/client {:api-key "k" option bad})))))
      (doseq [[what f] {"generate" #(g/generate-content % "m" {}) "stream" #(g/generate-content-stream % "m" {}) "list" #(g/models-list %)}]
        (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
              client (assoc (g/client {:api-key "k" :base-url "http://127.0.0.1:1" :http http}) option bad)
              e      (binding [g/*sleep-fn* (fn [_] (throw (Error. "retried")))] (thrown #(f client)))]
          (is (= {:type :tools.agents.gemini/invalid-options :option option} (ex-data e)) (str "after assoc, " what))
          (is (empty? @calls)))))))

(deftest nil-transport-or-codec-on-a-client-is-the-built-in-one ; R116
  (doseq [[what f] {"generate" #(g/generate-content % "m" {:a 1}) "stream" #(into [] (g/generate-content-stream % "m" {:a 1}))}]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body (if (= "stream" what) "data: {\"b\":2}\n\n" "{\"b\":2}")}))
          mine   (fn [_] (throw (Error. "the codec of the client")))
          client (g/client {:api-key "k" :base-url (str "http://127.0.0.1:" (closed-port)) :max-retries 0 :http http :json {:read mine :write mine}})
          e      (thrown #(f (assoc client :http nil :json nil)))]
      ;; Nothing listens there: the built-in transport tried.
      (is (= :tools.agents.gemini/api-connection-error (:type (ex-data e))) what)
      (is (instance? java.net.ConnectException (some-> e ex-cause)) (str what " " e))
      (is (empty? @calls) what)
      (is (= (if (= "stream" what) [{"b" 2}] {"b" 2}) (f (assoc client :json nil))) what)
      (is (= ["{\"a\":1}"] (map :body @calls)) what))))

(deftest a-blank-variable-is-unset-and-a-blank-option-is-refused
  (doseq [blank ["" "  "]]
    (with-env {"GOOGLE_GEMINI_BASE_URL" blank "GOOGLE_API_KEY" blank "GEMINI_API_KEY" "k"}
      #(is (= ["k" g/default-base-url] ((juxt :api-key :base-url) (g/client)))))
    (with-env (constantly blank)
      #(is (= :tools.agents.gemini/missing-credentials (:type (ex-data (thrown g/client))))))
    (is (= :tools.agents.gemini/invalid-credentials (:type (ex-data (thrown #(g/client {:api-key blank}))))))
    (is (= {:type :tools.agents.gemini/invalid-options :option :base-url}
           (ex-data (thrown #(g/client {:api-key "k" :base-url blank}))))))
  (with-env {"GOOGLE_GEMINI_BASE_URL" "https://env.example" "GOOGLE_API_KEY" "k"}
    #(is (= ["https://env.example" "https://opt.example" "https://env.example"]
            (map :base-url [(g/client) (g/client {:base-url "https://opt.example"}) (g/client {:base-url nil})])))))

(deftest user-information-in-the-base-url-is-refused
  (let [bad "https://us:SECRET@fake.example"]
    (doseq [f [#(g/client {:api-key "k" :base-url bad})
               #(with-env {"GOOGLE_GEMINI_BASE_URL" bad} (fn [] (g/client {:api-key "k"})))]]
      (let [e (thrown f)]
        (is (= {:type :tools.agents.gemini/invalid-options :option :base-url} (ex-data e)))
        (is (not (str/includes? (texts e) "SECRET")))))
    (doseq [[what f] entry-points]
      (is (= [:tools.agents.gemini/invalid-options 0 0]
             (refused (assoc (g/client {:api-key "k"}) :base-url bad) f)) what))))

(deftest max-retries-is-normalised-or-refused
  (doseq [[n sent] {0 1, 2 3, -3 1, 1.9 2, 3/2 2, nil 5, "2" 5}]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status 503 :headers {} :body ""}))]
      (binding [g/*sleep-fn* (fn [_])]
        (thrown #(g/generate-content (fake-client http :max-retries n) "m" {}))
        (is (= sent (count @calls)) (pr-str n))
        (reset! calls [])
        (thrown #(g/generate-content (assoc (fake-client http) :max-retries n) "m" {}))
        (is (= sent (count @calls)) (str "after assoc: " (pr-str n))))))
  (doseq [n [##NaN ##Inf ##-Inf 1e300 10000000000000000000N]]
    (is (= {:type :tools.agents.gemini/invalid-options :option :max-retries}
           (ex-data (thrown #(g/client {:api-key "k" :max-retries n})))) (pr-str n))
    (doseq [[what f] entry-points]
      (is (= [:tools.agents.gemini/invalid-options 0 0]
             (refused (assoc (g/client {:api-key "k"}) :max-retries n) f)) (str what (pr-str n))))))

(defn- listing
  "models-list-all over pages, a map of pageToken -> body String."
  [pages]
  (let [{:keys [http calls]} (recording-http
                              (fn [req]
                                {:status 200 :headers {} :body (get pages (get-in req [:query "pageToken"]))}))
        limited (fn [req] (if (< 20 (count @calls)) (throw (Error. "asks for ever")) (http req)))]
    [(try (mapv #(get % "name") (g/models-list-all (fake-client limited)))
          (catch Throwable e (or (:type (ex-data e)) (ex-message e))))
     (count @calls)]))

(deftest models-list-all-follows-every-token-once
  (is (= [["a" "b"] 4]
         (listing {nil "{\"nextPageToken\":\"1\"}"
                   "1" "{\"models\":[{\"name\":\"a\"}],\"nextPageToken\":\"2\"}"
                   "2" "{\"models\":[],\"nextPageToken\":\"3\"}"
                   "3" "{\"models\":[{\"name\":\"b\"}]}"}))
      "an empty page with a token is not the end")
  (testing "a token that comes back"
    (is (= [:tools.agents.gemini/json-parse-error 2]
           (listing {nil "{\"nextPageToken\":\"1\"}" "1" "{\"models\":[{\"name\":\"a\"}],\"nextPageToken\":\"1\"}"})))
    (is (= [:tools.agents.gemini/json-parse-error 3]
           (listing {nil "{\"nextPageToken\":\"1\"}" "1" "{\"nextPageToken\":\"2\"}" "2" "{\"nextPageToken\":\"1\"}"})))
    (testing "also the one the caller began with"
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{\"models\":[{}],\"nextPageToken\":\"t\"}"}))]
        (doseq [params [{"pageToken" "t"} {:pageToken "t"}]]
          (reset! calls [])
          (is (= :tools.agents.gemini/json-parse-error
                 (:type (ex-data (thrown #(dorun (take 9 (g/models-list-all (fake-client http) params))))))))
          (is (= 1 (count @calls)))))))
  (testing "a page of another shape"
    (doseq [body ["[]" "42" "null" "\"x\"" "{\"models\":5}" "{\"models\":{\"a\":1}}" "{\"models\":[5]}" "{\"models\":[],\"nextPageToken\":5}"]]
      (is (= [:tools.agents.gemini/json-parse-error 1] (listing {nil body})) body)))
  (testing "no page has a model"
    (is (= [[] 1] (listing {nil "{}"})) "protobuf leaves an empty list out")))

(deftest a-wrong-shape-is-a-typed-error
  (doseq [chunk [42 "x" nil [] true]]
    (is (= :tools.agents.gemini/json-parse-error
           (:type (ex-data (thrown #(g/accumulate-stream [{"candidates" []} chunk]))))) (pr-str chunk)))
  (testing "a body no transport may return is a failure of the injected :http"
    (doseq [status [200 500] body [42 {} (input-stream "{}")]]
      (let [{:keys [http calls]} (recording-http (fn [_] {:status status :headers {} :body body}))
            e (binding [g/*sleep-fn* (fn [_])] (thrown #(g/generate-content (fake-client http :max-retries 1) "m" {})))]
        (is (= [:tools.agents.gemini/api-connection-error 2] [(:type (ex-data e)) (count @calls)]) (pr-str status body))))
    (let [{:keys [http]} (recording-http (fn [_] {:status 200 :headers {} :body 42}))
          e (binding [g/*sleep-fn* (fn [_])] (thrown #(g/generate-content-stream (fake-client http) "m" {})))]
      (is (= :tools.agents.gemini/api-connection-error (:type (ex-data e)))))))

(deftest a-nil-body-is-an-empty-one
  (let [client (fn [status] (fake-client (:http (recording-http (fn [_] {:status status :headers {} :body nil}))) :max-retries 0))]
    (is (= :tools.agents.gemini/json-parse-error (:type (ex-data (thrown #(g/generate-content (client 200) "m" {}))))))
    (let [s (g/generate-content-stream (client 200) "m" {})]
      (is (= [[] :eof] [(into [] s) (stream/outcome s)])))
    (doseq [f [g/generate-content g/generate-content-stream]]
      (is (= [:tools.agents.gemini/internal-server-error 500] ((juxt :type :status) (ex-data (thrown #(f (client 500) "m" {})))))))))

(deftest the-backoff-never-passes-its-maximum
  (doseq [n [6 7 53 54 63 64 1000 1000000000]]
    (is (= 60000 (g/retry-delay-ms n (constantly 0.0))) (str n))))

;; ---------------------------------------------------------------------------
;; The rest of the Gemini table in docs/qa/core.md
;; ---------------------------------------------------------------------------

(deftest every-status-has-its-type-and-retry-rule
  (doseq [[status type retried?]
          [[302 "api-status-error"] [400 "invalid-argument-error"] [401 "authentication-error"] [403 "permission-denied-error"]
           [404 "not-found-error"] [408 "api-status-error" true] [409 "api-status-error"] [422 "api-status-error"]
           [429 "resource-exhausted-error" true] [500 "internal-server-error" true] [502 "internal-server-error" true]
           [503 "internal-server-error" true] [504 "internal-server-error" true] [529 "internal-server-error"]]
          [body message] [["{\"error\":{\"message\":\"nested\"}}" "nested"] ["{\"message\":\"flat\"}" "flat"]
                          ["{\"x\":1}" "{\"x\":1}"] ["plain" "plain"] ["" (str status)]]]
    (let [{:keys [http calls]} (recording-http (fn [_] {:status status :headers {} :body body}))
          e        (binding [g/*sleep-fn* (fn [_])]
                     (thrown #(g/generate-content (g/client {:api-key "k" :base-url "http://x" :http http :max-retries 1}) "m" {})))
          attempts (if retried? 2 1)]
      (is (= {:type (keyword "tools.agents.gemini" type) :status status :body body :retries-taken (dec attempts)}
             (select-keys (ex-data e) [:type :status :body :retries-taken])))
      (is (str/includes? (ex-message e) message) (str status " " (pr-str body)))
      (is (= attempts (count @calls)) (str status)))))

(deftest output-text-never-throws
  (let [parts (fn [ps] {"candidates" [{"content" {"parts" ps}}]})]
    (doseq [x [nil 1 "x" [] {"candidates" {}} {"candidates" "x"} {"candidates" [nil]} {"candidates" [1]} {"candidates" ["x"]}
               {"candidates" [[]]} {"candidates" [{"content" []}]} {"candidates" [{"content" "x"}]}
               (parts {}) (parts [nil 1 "x" {"text" 5} {"text" nil}]) (parts [{"functionCall" {"name" "f"}}])
               (parts [{"text" "t" "thought" true}]) {"promptFeedback" {"blockReason" "SAFETY"}}]]
      (is (nil? (g/output-text x)) (pr-str x)))
    (is (= "ab" (g/output-text (parts [{"text" "a"} {"text" "t" "thought" true} {"functionCall" {}} {"text" "b"}]))))))

(deftest a-text-is-the-same-however-it-is-split-into-chunks
  (let [parts [{"text" "th" "thought" true} {"functionCall" {"name" "f"}}]
        gen   (fn [r]
                {:cut    (.nextInt ^java.util.Random r 100)
                 :chunks (sim/many r 0 7 (fn [] (sim/many r 0 2 #(sim/weighted r [[1 (parts 0)] [1 (parts 1)] [2 {"text" (str (char (+ 97 (.nextInt ^java.util.Random r 26))))}]]))))})]
    (sim/check! "gemini, split text"
                {:gen     gen
                 :check   (fn [{:keys [chunks cut]}]
                            (let [cs  (mapv (fn [parts] {"candidates" [{"index" 0 "content" {"role" "model" "parts" parts}}]}) chunks)
                                  k   (mod cut (inc (count cs)))
                                  all (g/accumulate-stream cs)]
                              (sim/cover! (count cs))
                              (cond (not= (apply str (map g/output-text cs)) (str (g/output-text all)))
                                    {:class :text :detail all}
                                    (not= all (g/accumulate-stream (remove nil? (map g/accumulate-stream [(subvec cs 0 k) (subvec cs k)]))))
                                    {:class :halves :detail all})))
                 :smaller sim/smaller-parts
                 :n       500})))

(deftest many-calls-with-one-refused-token-refresh-it-once
  (let [n       20
        fetches (atom 0)
        refused (java.util.concurrent.CountDownLatch. n)
        source  (token/token-cache {:fetch! (fn [] {:token (str "tok-" (swap! fetches inc)) :expires-at nil})})
        http    (fn [{:keys [headers]}]
                  (if (= "Bearer tok-1" (get headers "authorization"))
                    (do (.countDown refused)
                        (.await refused 20 java.util.concurrent.TimeUnit/SECONDS)
                        {:status 401 :headers {} :body ""})
                    {:status 200 :headers {} :body "{}"}))
        c       (g/client {:credential-source source :base-url "http://x" :http http :max-retries 0})
        calls   (doall (repeatedly n #(future (g/generate-content c "m" {}))))]
    (is (= (repeat n {}) (map #(deref % 30000 :timeout) calls)))
    (is (= 2 @fetches))))

(deftest a-credential-source-has-to-be-one
  (doseq [x ["tok" {:token "tok"} (fn [] "tok") 42]]
    (is (= :tools.agents.gemini/invalid-credentials (:type (ex-data (thrown #(g/client {:credential-source x}))))) (pr-str x))))

(deftest a-frame-with-blank-data-is-skipped
  (let [chunk #(str "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"" % "\"}]}}]}\n\n")
        {:keys [http]} (recording-http (fn [_] {:status 200 :headers {}
                                                :body (str "data:\n\n" (chunk "a") "data: \n\n" "data:   \n\n" (chunk "b") "data\n\n")}))
        s (g/generate-content-stream (fake-client http) "m" {})]
    (is (= ["a" "b"] (mapv g/output-text s)))
    (is (= :eof (stream/outcome s)))))

(deftest a-bad-api-version-is-not-blamed-on-the-base-url
  (doseq [[what f] entry-points
          client   [(g/client {:api-key "k" :base-url "http://127.0.0.1:1" :api-version "SECRET x"})
                    (assoc (g/client {:api-key "k" :base-url "http://127.0.0.1:1"}) :api-version "SECRET x")]]
    (let [e (thrown #(f client))]
      (is (= {:type :tools.agents.gemini/invalid-options :option :api-version} (ex-data e)) what)
      (is (not (str/includes? (texts e) "SECRET")))))
  (is (= {:type :tools.agents.gemini/invalid-options :option :base-url}
         (ex-data (thrown #(g/models-list (g/client {:api-key "k" :base-url "http://fake example" :api-version "a b"}))))) "both"))
