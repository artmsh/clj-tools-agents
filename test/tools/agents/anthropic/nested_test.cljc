(ns tools.agents.anthropic.nested-test
  "What JSON reads, 1,000 levels, every function that walks a result takes, on
   a thread with the default stack: no recursion over the depth of the data."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.batches :as batches]
            [tools.agents.anthropic.support :refer [err-type json-reply]]
            [tools.agents.anthropic.visualize :as viz]))

(defn- on-new-thread
  "What f returns, or the Throwable it throws, on a Thread with the default stack."
  [f]
  (let [result (promise)]
    (.start (Thread. (fn [] (deliver result (try (f) (catch Throwable e e))))))
    (deref result 60000 :no-end)))

(defn- objects "n objects, one inside the other." [n k] (reduce (fn [v _] {k v}) 1 (range n)))
(defn- arrays [n] (reduce (fn [v _] [v]) 1 (range n)))
(defn- mixed [n] (reduce (fn [v i] (if (even? i) {"a_b" v "c" nil} [v 2])) 1 (range n)))

(defn- depth
  "How many times (f v) leads further in."
  [f v]
  (count (take-while coll? (iterate f v))))

(defn- client-of [reply sent]
  (a/client {:api-key "k" :base-url "https://x.example" :max-retries 0
             :http (fn [req] (reset! sent (:body req)) (json-reply reply))}))

(deftest managed-resources-of-any-depth-convert-both-ways ; R111
  (let [sent (atom nil)
        deep (objects 1000 "a_b")]
    (testing "an answer"
      (let [vault (on-new-thread #(ma/vaults-retrieve (client-of deep sent) "vlt_1"))]
        (is (= 1000 (depth :a-b vault)) (str (class vault)))
        (doseq [v [(arrays 999) (mixed 999)]]
          (is (map? (on-new-thread #(ma/agents-retrieve (client-of {"tools" v} sent) "agent_1")))))))
    (testing "a request"
      (doseq [[body wire] {(objects 1000 :a-b) deep, {:tools (arrays 999)} {"tools" (arrays 999)}}]
        (is (= {:id "x"} (on-new-thread #(ma/vaults-create (client-of {"id" "x"} sent) body))))
        ;; As text: = goes down into the values with recursion.
        (is (= (a/write-json wire) @sent))))
    (testing "an answer sent back"
      (let [wire {"tools" (mixed 999)}]
        (is (map? (on-new-thread #(let [client (client-of wire sent)]
                                    (ma/vaults-update client "vlt_1" (ma/vaults-retrieve client "vlt_1"))))))
        (is (= (a/write-json wire) @sent))))))

(deftest renderer-shows-data-of-any-depth ; R111
  (doseq [v     [(objects 990 "a") (arrays 990) (mixed 990)]
          block [{"type" "tool_use" "id" "t" "name" "n" "input" {"a" v}}
                 {"type" "tool_use" "id" v "name" v "caller" {"type" v}}
                 {"type" "server_tool_use" "id" v "input" {"code" v}}
                 {"type" "tool_result" "tool_use_id" v "content" v}
                 {"type" "tool_result" "content" [{"type" "text" "text" v} v]}
                 {"type" "code_execution_tool_result" "content" {"stdout" v "stderr" v "return_code" v}}
                 {"type" "code_execution_tool_result" "content" [v]}
                 {"type" "text" "text" v}
                 {"type" v "a" v}
                 v]]
    (let [out (on-new-thread #(viz/render-message (viz/parse-response {"role" v "model" v "stop_reason" v "content" [block]})
                                                  {:color? false}))]
      (is (string? out) (str (class out)))
      (is (= 1 (count (distinct (map count (str/split-lines (str out))))))))))

(deftest unexpected-deep-value-is-a-typed-error ; R111
  (doseq [v     [(objects 990 "a") (arrays 990)]
          [op call type]
          [["output-text" #(a/output-text {"content" [{"type" "text" "text" v}]}) :invalid-content-shape]
           ["content-blocks" #(a/content-blocks [[v]]) :invalid-content-block]
           ["an id" #(ma/vaults-retrieve (client-of {} (atom nil)) v) :invalid-argument]
           ["event index" #(a/accumulate-stream [{"type" "message_start" "message" {"content" []}}
                                                 {"type" "content_block_start" "index" v "content_block" {"type" "text"}}]) :invalid-response]]]
    (let [e (on-new-thread call)]
      (is (= (keyword "tools.agents.anthropic.error" (name type)) (err-type e)) (str op " " (class e)))
      (is (< (count (str (ex-message e))) 2000) op)))
  (doseq [v [(objects 990 "a") (arrays 990)]
          [event type] [[{"type" "session.error" "error" {"type" v "message" v "retry_status" {"type" "terminal"}}} :session-error]
                        [{"type" "session.status_idle" "stop_reason" {"type" "refusal"} "stop_details" {"category" v}} :turn-refused]]]
    (is (= (keyword "tools.agents.anthropic" (name type)) (err-type (on-new-thread #(ma/await-idle [event]))))))
  (testing "a type"
    (doseq [v      [(objects 990 "a") (arrays 990)]
            :let   [start  {"type" "message_start" "message" {"content" []}}
                    block  {"type" "content_block_start" "index" 0 "content_block" {"type" v}}
                    delta  {"type" "content_block_delta" "index" 0 "delta" {"type" "text_delta" "text" "x"}}
                    stop   {"type" "content_block_stop" "index" 0}]
            [call value] [[#(a/accumulate-stream [start {"type" v} block delta stop]) map?]
                          [#(a/accumulate-stream [start (assoc-in block ["content_block" "type"] "text") (assoc delta "delta" {"type" v})]) map?]
                          [#(a/accumulate-stream [{"type" v}]) nil?]
                          [#(a/accumulate-stream [start (assoc-in block ["content_block" "type"] "text") (assoc-in delta ["delta" "text"] v)]) map?]
                          [#(a/accumulate-stream [start (assoc-in block ["content_block" "type"] "thinking")
                                                  (assoc delta "delta" {"type" "thinking_delta" "thinking" v})]) map?]
                          [#(a/accumulate-stream [start (assoc-in block ["content_block" "type"] "tool_use")
                                                  (assoc delta "delta" {"type" "input_json_delta" "partial_json" v})]) map?]
                          [#(a/output-text {"content" [{"type" v} {"type" "text" "text" "x"}]}) string?]
                          [#(a/tool-calls {"content" [{"type" v} {"type" "tool_use" "id" v "input" v}]}) vector?]
                          [#(a/stream-error "caller" {"type" "error" "error" {"type" v "message" v}} nil nil) ex-data]
                          [#(ma/await-idle [{"type" v} {"type" "session.status_idle" "stop_reason" {"type" v}}]) map?]
                          [#(ma/current-idle [{"type" "session.status_idle"} {"type" v}]) map?]]]
      (let [r (on-new-thread call)]
        (is (value r) (str (class r))))))
  (testing "live output"
    (doseq [v [(objects 990 "a") (arrays 990)]]
      (let [sse  (apply str (for [ev [{"type" v} {"type" "agent.message" "content" [{"type" v} {"type" "text" "text" v}]}
                                      {"type" "agent.tool_use" "name" v} {"type" "session.status_terminated"}]]
                              (str "data: " (a/write-json ev) "\n\n")))
            http (fn [_] {:status 200 :headers {} :body (java.io.ByteArrayInputStream. (.getBytes ^String sse "UTF-8"))})]
        (is (str/includes? (str (on-new-thread #(with-out-str (ma/stream-until-end-turn (a/client {:api-key "k" :base-url "https://x.example" :http http}) "sesn_1"))))
                           "\n[")))))
  (testing "a page cursor"
    (doseq [v    [(objects 990 "a") (arrays 990)]
            call [a/models-list-all batches/batches-list-all ma/vaults-list-all]]
      (let [r (on-new-thread #(vec (take 3 (call (client-of {"data" [{"id" "i"}] "has_more" true "last_id" v "next_page" v} (atom nil))))))]
        (is (or (vector? r) (= :tools.agents.anthropic.error/invalid-response (err-type r))) (str (class r)))))))
