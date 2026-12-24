(ns tools.agents.openai.core-contract-test
  "What the OpenAI functions promise through the shared code: strict JSON,
   interruption, deadlines of error bodies, close!, requests that cannot be
   built. The rules themselves are tested with the shared namespaces."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.credentials :as creds]
            [tools.agents.openai.files :as files]
            [tools.agents.http :as http]
            [tools.agents.stream :as stream]
            [tools.agents.temp-files :refer [temp-file]]
            [tools.agents.token :as token]
            [tools.agents.test-support :refer [input-stream recording-http start-server! start-stall-server!]]))

(defn- caught
  "What f throws, or nil. Throwable: a StackOverflowError is a finding here."
  [f]
  (try (f) nil (catch Throwable t t)))

(defn- err-type [f] (:type (ex-data (caught f))))

(defn- text-of [e]
  (loop [e e acc ""]
    (if e (recur (ex-cause e) (str acc (ex-message e) (pr-str (ex-data e)) "\n")) acc)))

(defn- fake [respond & {:as opts}]
  (let [{:keys [http calls]} (recording-http respond)]
    {:calls calls
     :client (oai/client (merge {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 0} opts))}))

(defn- built-in
  "A client on the built-in transport. No request may arrive: port 1."
  [& {:as opts}]
  (oai/client (merge {:api-key "k" :base-url "http://127.0.0.1:1/v1" :max-retries 2} opts)))

(defmacro ^:private no-backoff [& body]
  `(with-redefs-fn {#'oai/sleep! (fn [_#] (throw (Error. "retried")))} (fn [] ~@body)))

(defn- deep [n] (str (apply str (repeat n "[")) (apply str (repeat n "]"))))

(defn- arguments [s]
  (oai/tool-calls {"choices" [{"message" {"tool_calls" [{"id" "c" "function" {"name" "f" "arguments" s}}]}}]}))

(deftest tool-arguments-that-are-not-json-are-an-error-entry
  (doseq [s ["{\"a\":1}{\"b\":2}" "{\"a\":1} x" "{\"a\":1}}" "-" "1." "1e999" "{\"a\":\"x\ny\"}" "" "{\"a\"" (deep 100000)]]
    (testing (subs s 0 (min 30 (count s)))
      (let [[call & more] (try (arguments s) (catch Throwable t [{:thrown (class t)}]))]
        (is (empty? more))
        (is (= #{:id :name :arguments :error} (set (keys call))))
        (is (= s (:arguments call))))))
  (doseq [[s v] {"[1]" [1] "null" nil "{\"a\":1} \n" {"a" 1}}]
    (is (= [{:id "c" :name "f" :arguments s :input v}] (arguments s)))))

(deftest two-results-on-one-line-are-not-one-result
  (let [line "{\"custom_id\":\"a\"}{\"custom_id\":\"b\"}\n"
        {:keys [client]} (fake (fn [_] {:status 200 :headers {} :body (.getBytes line "UTF-8")}))]
    (doseq [f [#(doall (oai/read-jsonl line)) #(batches/batches-results client {"output_file_id" "f"})]]
      (is (= {:type :tools.agents.openai/json-parse-error :line 1} (ex-data (caught f)))))))

(deftest deep-json-is-a-typed-error-everywhere
  (is (= :tools.agents.openai/bad-request-error
         (err-type #(oai/responses-create (:client (fake (fn [_] {:status 400 :headers {} :body (deep 100000)}))) {}))))
  (is (= :tools.agents.openai/json-parse-error
         (err-type #(oai/responses-create (:client (fake (fn [_] {:status 200 :headers {} :body (deep 100000)}))) {}))))
  (is (= :tools.agents.openai/json-parse-error
         (err-type #(into [] (oai/responses-stream
                              (:client (fake (fn [_] {:status 200 :headers {} :body (input-stream (str "data: " (deep 100000) "\n\n"))})))
                              {}))))))

(defn- on-new-thread
  "What f returns, or the :type or class of what it throws, on a Thread with
   the default stack."
  [f]
  (let [out (promise)]
    (.start (Thread. (fn [] (deliver out (try (f) (catch Throwable t (:type (ex-data t) (class t))))))))
    (deref out 20000 :no-end)))

(deftest what-json-reads-the-accumulators-and-accessors-take
  ;; R111, R107: 990 levels, in a part that is read and in one that is refused.
  (let [deep    (reduce (fn [v _] {"a" v}) 1 (range 990))
        lists   (reduce (fn [v _] {"index" 0 "a" [v]}) {"index" 0 "a" "x"} (range 490))
        chunk   (fn [delta] {"object" "chat.completion.chunk" "choices" [{"index" 0 "delta" delta}]})
        twice   (fn [delta] (oai/accumulate-chat-completion-stream [(chunk delta) (chunk delta)]))
        invalid :tools.agents.openai/invalid-response
        shape   :tools.agents.openai/invalid-content-shape
        message (fn [m] {"choices" [{"message" m}]})]
    (is (= 2 (loop [v (get-in (on-new-thread #(twice deep)) ["choices" 0 "message"])] (if (map? v) (recur (get v "a")) v))))
    (is (= "xx" (loop [v (get-in (on-new-thread #(twice lists)) ["choices" 0 "message"])] (if (map? v) (recur (let [a (get v "a")] (if (vector? a) (first a) a))) v))))
    (doseq [[what type f]
            [["a chat delta" invalid #(twice {"content" deep})]
             ["a tool call" invalid #(twice {"tool_calls" [{"index" deep}]})]
             ["an output index" invalid #(oai/accumulate-response-stream [{"type" "response.output_item.added" "output_index" deep "item" {}}])]
             ["the content of a message" shape #(oai/output-text {"output" [{"type" "message" "content" deep}]})]
             ["a text" shape #(oai/output-text {"output" [{"type" "message" "content" [{"type" "output_text" "text" deep}]}]})]
             ["the content of a completion" shape #(oai/completion-text (message {"content" deep}))]
             ["the text of an item" shape #(agents/items-output-text {"data" [{"type" "message" "role" "assistant"
                                                                              "content" [{"type" "output_text" "text" deep}]}]})]
             ["a failed session" :tools.agents.openai/session-failed
              #(agents/await-root-turn [{"type" "agent.session.failed" "session" {"error" deep}}])]
             ["a failed environment" :tools.agents.openai/session-failed
              #(agents/await-root-turn [{"type" "agent.session.environment.failed" "environment" {"error" {"message" deep}}}])]
             ["a failed turn" :tools.agents.openai/turn-failed
              #(agents/await-root-turn [{"type" "agent.session.turn.failed" "turn" {"error" {"message" deep}}}])]
             ["a result line" invalid
              #(batches/batches-results (:client (fake (fn [_] {:status 200 :headers {} :body (.getBytes ^String (oai/write-json deep) "UTF-8")})))
                                        {"output_file_id" "f"})]
             ["the id of a batch" :tools.agents.openai/invalid-request #(batches/batches-results (:client (fake (fn [_]))) {"id" deep "status" deep})]]]
      (testing what (is (= type (on-new-thread f)))))
    (doseq [f [#(oai/tool-calls (message {"tool_calls" [{"type" "function" "function" {"arguments" deep}}]}))
               #(oai/response-tool-calls {"output" [{"type" "function_call" "arguments" deep}]})]]
      (is (= [true] (map #(string? (:error %)) (on-new-thread f)))))))

(deftest one-field-under-two-keys-is-not-sent
  (let [{:keys [client calls]} (fake (fn [_] {:status 200 :headers {} :body "{}"}))]
    (is (= :tools.agents.openai/json-encode-error (err-type #(oai/responses-create client {:model "a" "model" "b"}))))
    (is (= [] @calls))))

(deftest a-secret-that-cannot-be-encoded-is-not-printed
  (let [{:keys [client calls]} (fake (fn [_] {:status 200 :headers {} :body "{}"}))]
    (doseq [f [#(agents/vaults-credentials-create client "v" {"auth" {"token" #{"tok-MARKER"}}})
               #(agents/vaults-credentials-update client "v" "c" {"auth" {"token" (java.util.HashMap. {"t" "tok-MARKER"})}})]
            :let [e (caught f)]]
      (is (= :tools.agents.openai/json-encode-error (:type (ex-data e))))
      (is (not (str/includes? (text-of e) "MARKER"))))
    (is (= [] @calls))))

(deftest an-interrupted-call-ends-and-is-not-sent-again
  (let [{:keys [port stop! accepted]} (start-stall-server! {:mode :no-headers})
        client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 2 :timeout-ms 600000})]
    (try
      (doseq [[what f] {"responses-create" #(oai/responses-create client {}) "responses-stream" #(oai/responses-stream client {})}]
        (testing what
          (reset! accepted 0)
          (let [out (promise)
                t   (Thread. (fn [] (deliver out (class (caught f)))))]
            (.start t)
            (loop [n 0] (when (and (zero? @accepted) (< n 1000)) (Thread/sleep 10) (recur (inc n))))
            (Thread/sleep 100)
            (.interrupt t)
            (is (= InterruptedException (deref out 5000 :still-running)))
            (Thread/sleep 700)
            (is (= 1 @accepted)))))
      (finally (stop!)))))

(deftest an-interrupted-metadata-request-is-an-interruption
  (doseq [provider [creds/azure-managed-identity-token-provider creds/gcp-id-token-provider]]
    (is (= InterruptedException
           (class (caught (:get-token (provider {:http (fn [_] (throw (java.io.IOException. (InterruptedException.))))}))))))))

(deftest the-timeout-covers-the-error-body-of-a-stream
  (doseq [status [500 401 302]]
    (let [{:keys [port stop!]} (start-stall-server! {:mode :body :status status :headers {"content-type" "application/json"}})
          client (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 0 :timeout-ms 300})]
      (try
        (doseq [[what f] {"responses-stream" #(oai/responses-stream client {})
                          "chat"             #(oai/chat-completions-stream client {})
                          "session events"   #(agents/sessions-events-stream client "s")}]
          (testing (str status " " what)
            (is (= [:tools.agents.openai/api-connection-error true]
                   (deref (future ((juxt :type :timeout?) (ex-data (caught f)))) 5000 :still-running)))))
        (finally (stop!))))))

(deftest no-event-arrives-after-close
  (doseq [[what open] {"responses" #(oai/responses-stream % {}) "chat" #(oai/chat-completions-stream % {})
                       "agents" #(agents/sessions-events-stream % "s")}]
    (testing what
      (let [{:keys [client]} (fake (fn [_] {:status 200 :headers {}
                                            :body (input-stream "data: {\"n\":1}\n\ndata: {\"n\":2}\n\ndata: {\"n\":3}\n\n")}))
            s (open client)]
        (is (= [1] (reduce (fn [acc e] (stream/close! s) (conj acc (get e "n"))) [] s)))
        (is (= :cancelled (stream/outcome s)))))))

(deftest a-request-that-cannot-be-built-is-refused-once
  (doseq [[what type f]
          [["a header value" :tools.agents.openai/invalid-request
            #(oai/request! (built-in) {:path "/x" :headers {"x-secret" "MARKER\n"}})]
           ["a restricted header" :tools.agents.openai/invalid-request
            #(oai/request! (built-in) {:path "/x" :headers {"Host" "MARKER"}})]
           ["the content type of a part" :tools.agents.openai/invalid-request
            #(files/files-create (built-in) {"purpose" "batch" "file" {:content (.getBytes "x") :filename "a"
                                                                       :content-type "text/plain\r\nX-Evil: MARKER"}})]
           ["a base URL that is none" :tools.agents.openai/invalid-options
            #(oai/responses-create (built-in :base-url "not a url MARKER") {})]
           ["a base URL without a host" :tools.agents.openai/invalid-options
            #(oai/responses-create (built-in :base-url "MARKER/v1") {})]
           ["a path that is none" :tools.agents.openai/invalid-request
            #(oai/request! (built-in) {:path "/a b?MARKER"})]
           ["a method that is none" :tools.agents.openai/invalid-request
            #(oai/request! (built-in) {:path "/x" :method "MARKER 1"})]
           ["a timeout that is none" :tools.agents.openai/invalid-options
            #(oai/request! (built-in) {:path "/x" :timeout-ms -1})]
           ["an exchange URL whose host is none" :tools.agents.openai/invalid-credentials
            #(let [asked (atom 0)
                   src   (creds/workload-identity-source
                          {:identity-provider-id "idp" :service-account-id "sa" :token-exchange-url "https://auth_MARKER/token"
                           :provider {:token-type :jwt :get-token (fn [] (when (= 2 (swap! asked inc)) (throw (Error. "retried"))) "subject")}})]
               (oai/responses-create (oai/client {:credential-source src :base-url "http://127.0.0.1:1/v1"}) {}))]
           ["an authorization header of the caller" :tools.agents.openai/invalid-credentials
            #(oai/request! (built-in) {:path "/x" :headers {"authorization" "Bearer MARKER\n"}})]]]
    (testing what
      (let [e (no-backoff (caught f))]
        (is (= type (:type (ex-data e))))
        (is (not (str/includes? (text-of e) "MARKER")))))))

(deftest a-multipart-body-is-sent-whole-at-every-attempt ; CORE-50
  (let [all-bytes (byte-array (map unchecked-byte (range 256)))
        f       (temp-file "all" ".bin")
        _       (with-open [out (java.io.FileOutputStream. f)] (.write out all-bytes))
        parts   [{:name "purpose" :content "p"} {:name "file" :content f} {:name "mask" :filename "m" :content all-bytes}]
        latin1  (fn [^bytes bs] (String. bs "ISO-8859-1"))
        seen    (atom [])
        answers [503 401 429 200]
        {:keys [port stop!]} (start-server! 0 "/v1" (fn [req]
                                                      (swap! seen conj req)
                                                      {:status (nth answers (dec (count @seen)) 500) :body "{}"}))]
    (try
      (let [client (oai/client {:base-url (str "http://127.0.0.1:" port "/v1") :max-retries 2
                                :credential-source (reify token/TokenSource
                                                     (-token [_] "t")
                                                     (-invalidate [_ _] true))})]
        (binding [http/*boundary-fn* (constantly "B")]
          (is (= {} (with-redefs-fn {#'oai/sleep! (fn [_])} #(oai/request! client {:path "/x" :multipart parts}))))
          (is (= 4 (count @seen)))
          (let [bodies (map (comp latin1 :body-bytes) @seen)
                whole  (apply str (map #(if (instance? java.io.File %) (latin1 all-bytes) (latin1 %)) (http/multipart-chunks parts "B")))]
            (is (every? #(= whole %) bodies)))))
      (finally (stop!)))))

(deftest a-body-that-can-be-read-once-is-sent-once
  (let [parts (fn [] [{:name "file" :filename "a" :content (input-stream "content")}])]
    (doseq [answer [503 429 401]]
      (testing (str answer)
        (let [seen (atom 0)
              {:keys [port stop!]} (start-server! 0 "/v1" (fn [_] (swap! seen inc) {:status answer :body "{}"}))
              invalidated (atom [])]
          (try
            (let [client (oai/client {:base-url (str "http://127.0.0.1:" port "/v1") :max-retries 2
                                      :credential-source (reify token/TokenSource
                                                           (-token [_] "t")
                                                           (-invalidate [_ used] (swap! invalidated conj used) true))})
                  e      (no-backoff (caught #(oai/request! client {:path "/x" :multipart (parts)})))]
              (is (= answer (:status (ex-data e))))
              (is (= 1 @seen))
              (is (= (if (= 401 answer) ["t"] []) @invalidated) "a rejected token is dropped all the same"))
            (finally (stop!))))))))
