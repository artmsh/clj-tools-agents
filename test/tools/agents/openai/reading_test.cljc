(ns tools.agents.openai.reading-test
  "Reading what the API and the model wrote: tool calls, streams cut at any
   point, batch lines, webhooks, session objects. No sockets."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.embeddings :as embeddings]
            [tools.agents.openai.images :as images]
            [tools.agents.openai.webhooks :as wh]
            [tools.agents.stream :as stream]
            [tools.agents.test-support :refer [input-stream recording-http]]))

(defn- caught [f] (try (f) nil (catch Exception e e)))
(defn- err-type [f] (:type (ex-data (caught f))))

(defn- answering
  "A client whose every answer is a 200 with `body`, a String or byte[];
   a String becomes an InputStream for a stream."
  [body]
  (oai/client {:api-key "k" :base-url "https://fake.example/v1" :max-retries 0
               :http (:http (recording-http (fn [{:keys [as]}]
                                              {:status 200 :headers {}
                                               :body (if (= :stream as) (input-stream body) body)})))}))

;; ---------------------------------------------------------------------------
;; Tool calls
;; ---------------------------------------------------------------------------

(deftest tool-calls-never-throw-on-a-wrong-shape
  (doseq [v [nil 42 "s" [] {} [nil] [42] [{}]]]
    (testing (pr-str v)
      (doseq [completion [v {"choices" v} {"choices" [{"message" v}]} {"choices" [{"message" {"tool_calls" v}}]}
                          {"choices" [{"message" {"tool_calls" [{"function" v}]}}]}]]
        (is (vector? (oai/tool-calls completion))))
      (doseq [response [v {"output" v}]]
        (is (= [] (oai/response-tool-calls response))))))
  (doseq [args [nil 42 {}]]
    (testing (str "arguments " (pr-str args))
      (doseq [calls [(oai/tool-calls {"choices" [{"message" {"tool_calls" [{"id" "c" "function" {"name" "f" "arguments" args}}]}}]})
                     (oai/response-tool-calls {"output" [{"type" "function_call" "call_id" "c" "name" "f" "arguments" args}]})]]
        (is (= #{:id :name :arguments :error} (set (keys (first calls)))))
        (is (= args (:arguments (first calls))))))))

;; ---------------------------------------------------------------------------
;; Streams
;; ---------------------------------------------------------------------------

(defn- fixture [name] (slurp (str "test/resources/sse/" name ".sse")))

(deftest a-stream-may-be-cut-at-any-byte
  (doseq [[name open accumulate marker]
          [["openai-responses-text" oai/responses-stream oai/accumulate-response-stream "response.completed"]
           ["openai-responses-function-call" oai/responses-stream oai/accumulate-response-stream "response.completed"]
           ["openai-chat-text" oai/chat-completions-stream oai/accumulate-chat-completion-stream "[DONE]"]
           ["openai-chat-tool-calls-usage" oai/chat-completions-stream oai/accumulate-chat-completion-stream "[DONE]"]]
          :let [text (fixture name)
                ;; the end marker counts once the blank line after it is there
                whole (+ 2 (str/index-of text "\n\n" (str/last-index-of text marker)))]
          cut (distinct (concat (range 0 (count text) 11) (range (- whole 4) (inc whole))))]
    (testing (str name " cut at " cut)
      (let [s (open (answering (subs text 0 cut)) {})
            r (try (accumulate s) (catch Exception e e))]
        (is (not (instance? Exception r)))
        (is (= (>= cut whole) (oai/stream-complete? r)))
        (is (= (if (and (>= cut whole) (= "[DONE]" marker)) :done :eof) (stream/outcome s)))
        (is (every? #(not= (contains? % :input) (contains? % :error)) (oai/tool-calls r)))))))

(deftest a-delta-after-its-done-event-does-not-add-text-twice
  (let [text #(oai/output-text (oai/accumulate-response-stream %))
        head [{"type" "response.output_item.added" "output_index" 0 "item" {"id" "m" "type" "message" "content" []}}
              {"type" "response.output_text.delta" "output_index" 0 "content_index" 0 "delta" "He"}]
        done {"type" "response.output_item.done" "output_index" 0
              "item" {"id" "m" "type" "message" "content" [{"type" "output_text" "text" "Hello"}]}}]
    (is (= "He" (text head)))
    (is (= "Hello" (text (conj head done))) "the finished item replaces what the deltas built")))

(deftest a-chat-chunk-without-choices-is-no-error
  (let [chunk (fn [m] (merge {"id" "c" "object" "chat.completion.chunk"} m))
        r (oai/accumulate-chat-completion-stream
           [(chunk {"choices" nil}) (chunk {"choices" []}) (chunk {"choices" [{"index" 0 "delta" {"content" nil}}]})
            (chunk {"choices" [{"index" 0 "delta" {"content" "hi"} "finish_reason" "stop"}]})
            (chunk {"choices" [{"index" 0 "delta" {} "finish_reason" nil}]}) (chunk {"choices" nil "usage" {"total_tokens" 3}})])]
    (is (= "hi" (oai/completion-text r)))
    (is (= "stop" (get-in r ["choices" 0 "finish_reason"])))
    (is (= {"total_tokens" 3} (get r "usage")))))

(deftest an-error-inside-a-stream
  (doseq [[what open] {"responses" oai/responses-stream "chat" oai/chat-completions-stream}]
    (testing what
      (let [run (fn [second-event]
                  (let [seen (atom [])
                        s    (open (answering (str "data: {\"n\":1}\n\ndata: " second-event "\n\ndata: {\"n\":3}\n\n")) {})]
                    {:e (caught #(run! (fn [e] (swap! seen conj (get e "n"))) s)) :seen @seen}))]
        (testing "an error that is a string"
          (let [{:keys [e seen]} (run "{\"error\":\"overloaded\"}")]
            (is (= {:type :tools.agents.openai/stream-error :status nil :error "overloaded"
                    :event {"error" "overloaded"} :body "{\"error\":\"overloaded\"}"}
                   (select-keys (ex-data e) [:type :status :error :event :body])))
            (is (= [1] seen))))
        (testing "false and null are no error"
          (is (= {:e nil :seen [1 2 3]} (run "{\"error\":false,\"n\":2}")))
          (is (= {:e nil :seen [1 2 3]} (run "{\"error\":null,\"n\":2}"))))
        (testing "data that is no JSON"
          (let [{:keys [e seen]} (run "{oops")]
            (is (= :tools.agents.openai/json-parse-error (:type (ex-data e))))
            (is (= [1] seen))))))))

;; ---------------------------------------------------------------------------
;; Embeddings, images
;; ---------------------------------------------------------------------------

(deftest an-encoding-format-of-nil-is-a-choice
  (doseq [k ["encoding_format" :encoding_format]]
    (is (= {k nil} (embeddings/prepare-request {k nil})))
    (is (= {"data" [{"embedding" "AACAPw=="}]} (embeddings/parse-response {k nil} {"data" [{"embedding" "AACAPw=="}]})))))

(deftest an-image-without-base64-has-no-bytes
  (doseq [item [nil {} {"url" "https://x"} {"b64_json" nil}]]
    (is (nil? (images/image-bytes item)))))

;; ---------------------------------------------------------------------------
;; Batches
;; ---------------------------------------------------------------------------

(def ^:private odd-text
  "Quotes, a backslash, line breaks, U+2028, U+0085, non-ASCII and an emoji."
  (str "a\"b\\c\r\nd" (char 0x2028) (char 0x85) (char 0xe9) (char 0xd83d) (char 0xde00)))

(deftest batch-input-keeps-any-text-on-one-line
  (let [out   (batches/batch-input-jsonl "/v1/responses" [{"custom_id" odd-text "body" {"input" odd-text}}
                                                          {:custom_id "b" :url nil "body" {}}
                                                          {:custom_id "c" :url "/v1/x" :method "PUT"}])
        lines (str/split out #"\n")]
    (is (= [{"custom_id" odd-text "method" "POST" "url" "/v1/responses" "body" {"input" odd-text}}
            {"custom_id" "b" "method" "POST" "url" "/v1/responses" "body" {}}
            {"custom_id" "c" "method" "PUT" "url" "/v1/x"}]
           (map oai/read-json lines)))
    (is (str/ends-with? out "\n"))
    (is (= "" (batches/batch-input-jsonl [])))))

(deftest batch-results-line-by-line
  (let [line    (fn [id] (oai/write-json {"custom_id" id "response" {"body" odd-text}}))
        results (fn [^String s] (batches/batches-results (answering (.getBytes s "UTF-8")) {"output_file_id" "f"}))]
    (testing "CRLF, blank lines, no last line break, separators inside a string"
      (is (= ["a" "b" "c"] (keys (into (sorted-map) (results (str (line "c") "\r\n\r\n" (line "a") "\n \n" (line "b")))))))
      (is (= odd-text (get-in (results (line "a")) ["a" "response" "body"])))
      ;; a raw U+2028 is legal in JSON and ends no line
      (let [raw (str "{\"custom_id\":\"a\",\"t\":\"x" (char 0x2028) (char 0x85) "y\"}")]
        (is (= (str "x" (char 0x2028) (char 0x85) "y") (get-in (results raw) ["a" "t"])))))
    (testing "a last line that was cut"
      (is (= {:type :tools.agents.openai/json-parse-error :line 2}
             (ex-data (caught #(results (str (line "a") "\n" (subs (line "b") 0 12))))))))
    (testing "a line that is no result"
      (doseq [bad ["[]" "42" "null" "\"s\"" "{}" "{\"custom_id\":7}"]]
        (is (= :tools.agents.openai/invalid-response (err-type #(results (str (line "a") "\n" bad "\n")))) bad)))))

;; ---------------------------------------------------------------------------
;; Webhooks
;; ---------------------------------------------------------------------------

(def ^:private wh-secret "a-webhook-secret")
(def ^:private wh-now 1750000000)

(defn- verify [body headers & [secret]]
  (wh/verify-signature body headers {:secret (or secret wh-secret) :now-s wh-now}))

(defn- signature [body] (wh/compute-signature body "evt_1" (str wh-now) wh-secret))

(defn- headers [sig] {"webhook-id" "evt_1" "webhook-timestamp" (str wh-now) "webhook-signature" sig})

(def ^:private mismatch :tools.agents.openai/invalid-webhook-signature-error)

(deftest one-valid-signature-anywhere-in-the-list-is-enough
  (let [good (signature "{}")
        bad  (signature "{ }")]
    (doseq [sig [(str "v1," good " v1," bad) (str "v1," bad " v1," good) (str "v2," bad " v1," good) (str "v1,??? v1," good)
                 (str "v1," good " v1," (char 0xe9)) (str "v1," bad "\tv1," good) (str "  v1," bad "   v1," good " ")]]
      (is (nil? (verify "{}" (headers sig))) sig))
    (doseq [sig [(str "v1," bad) (str "v2," good) "" " " "v1," "," "v1" (str good "x")]]
      (is (= mismatch (err-type #(verify "{}" (headers sig)))) sig))))

(deftest a-change-anywhere-breaks-the-signature
  (let [h  (headers (str "v1," (signature "{}")))
        bs (fn [& xs] (byte-array (map unchecked-byte xs)))]
    (is (nil? (verify "{}" h)))
    (is (= mismatch (err-type #(verify "{} " h))))
    (is (= mismatch (err-type #(verify "{}" (assoc h "webhook-id" "evt_2")))))
    (is (= mismatch (err-type #(verify "{}" (assoc h "webhook-timestamp" (str (inc wh-now)))))))
    (is (= mismatch (err-type #(verify "{}" h "another-secret"))))
    (testing "bodies that are no UTF-8 and would read as the same text"
      (is (not= (signature (bs 0xff)) (signature (bs 0xfe))))
      (is (nil? (verify (bs 0xff) (headers (signature (bs 0xff))))))
      (is (= mismatch (err-type #(verify (bs 0xfe) (headers (signature (bs 0xff))))))))))

(deftest a-body-is-parsed-only-when-its-signature-holds
  (let [unwrap (fn [body sig] (wh/unwrap body (headers sig) {:secret wh-secret :now-s wh-now}))]
    (is (= :tools.agents.openai/json-parse-error (err-type #(unwrap "{oops" (signature "{oops")))))
    (is (= mismatch (err-type #(unwrap "{oops" (signature "{}")))))))

;; ---------------------------------------------------------------------------
;; Hosted agents
;; ---------------------------------------------------------------------------

(deftest an-executor-command-needs-both-fields
  (let [session {"environment" {"id" "env_1" "remote_url" "wss://x"}}]
    (is (= ["codex" "exec-server" "--remote" "wss://x" "--environment-id" "env_1"] (agents/self-hosted-executor-command session)))
    (doseq [k ["id" "remote_url"], bad [nil "" 42 :k]]
      (is (= :tools.agents.openai/invalid-response
             (err-type #(agents/self-hosted-executor-command (assoc-in session ["environment" k] bad))))
          (pr-str k bad)))
    (doseq [bad [nil {} {"environment" nil} {"environment" "x"}]]
      (is (= :tools.agents.openai/invalid-response (err-type #(agents/self-hosted-executor-command bad)))))))

(deftest an-on-event-that-throws-ends-the-wait
  (let [seen (atom [])
        s    (agents/sessions-events-stream (answering "data: {\"type\":\"a\"}\n\ndata: {\"type\":\"b\"}\n\n") "s")
        e    (caught #(agents/await-root-turn s {:on-event (fn [ev] (swap! seen conj (get ev "type")) (throw (ex-info "mine" {:mine 1})))}))]
    (is (= {:mine 1} (ex-data e)))
    (is (= ["a"] @seen))
    (is (= :failed (stream/outcome s)))))
