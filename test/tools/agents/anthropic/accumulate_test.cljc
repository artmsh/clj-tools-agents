(ns tools.agents.anthropic.accumulate-test
  "accumulate-event on event sequences the protocol does not allow, or that
   leave out what is optional. Pure."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.support :refer [err-type thrown]]))

(def ^:private start
  {"type" "message_start"
   "message" {"id" "msg_1" "role" "assistant" "content" [] "stop_reason" nil "stop_sequence" nil
              "usage" {"input_tokens" 3 "output_tokens" 1}}})

(defn- block-start
  ([i] (block-start i {"type" "text" "text" ""}))
  ([i block] {"type" "content_block_start" "index" i "content_block" block}))

(defn- text [i s] {"type" "content_block_delta" "index" i "delta" {"type" "text_delta" "text" s}})

(defn- block-stop [i] {"type" "content_block_stop" "index" i})

(defn- message-delta [m] (merge {"type" "message_delta"} m))

(def ^:private stop {"type" "message_stop"})

(def ^:private hi [start (block-start 0) (text 0 "hi")])

(deftest message-delta-keeps-what-it-does-not-mention
  (doseq [[deltas expected]
          {[{"delta" {"stop_reason" "end_turn"} "usage" {"output_tokens" 9}} {"delta" {}}]
           ["end_turn" nil {"input_tokens" 3 "output_tokens" 9}]
           [{"delta" {"stop_reason" "stop_sequence" "stop_sequence" "X"} "usage" {"output_tokens" 9}}
            {"usage" {"output_tokens" 12}}]
           ["stop_sequence" "X" {"input_tokens" 3 "output_tokens" 12}]
           [{"delta" {"stop_reason" "end_turn"}}]
           ["end_turn" nil {"input_tokens" 3 "output_tokens" 1}]
           [{"delta" {"stop_reason" "end_turn"} "usage" {"input_tokens" 4 "output_tokens" nil}}]
           ["end_turn" nil {"input_tokens" 4 "output_tokens" 1}]
           [{"delta" {"stop_reason" "a" "stop_sequence" "X"}} {"delta" {"stop_reason" "b" "stop_sequence" nil}}]
           ["b" nil {"input_tokens" 3 "output_tokens" 1}]}]
    (is (= expected ((juxt #(get % "stop_reason") #(get % "stop_sequence") #(get % "usage"))
                     (a/accumulate-stream (concat hi (map message-delta deltas) [stop]))))
        (pr-str deltas))))

(deftest event-that-breaks-the-protocol-is-an-invalid-response
  (doseq [[what events]
          {"a gap before the first block"     [start (block-start 1)]
           "a gap after a block"              (conj hi (block-start 2))
           "a huge index"                     [start (block-start 3000000)]
           "an index beyond a long"           [start (block-start 123456789012345678901234567890N)]
           "a block started twice"            (conj hi (block-start 0))
           "a stopped block started again"    (conj hi (block-stop 0) (block-start 0))
           "a delta for a block not started"  (conj hi (text 1 "x"))
           "a stop for a block not started"   (conj hi (block-stop 1))
           "no content_block"                 [start {"type" "content_block_start" "index" 0}]
           "a content_block that is no map"   [start (block-start 0 5)]
           "message content that is no list"  [(assoc-in start ["message" "content"] 5)]
           "message content that is a string" [(assoc-in start ["message" "content"] "abc")]
           "message usage that is no map"     [(assoc-in start ["message" "usage"] 5)]
           "a message_delta that is no map"   (conj hi (message-delta {"delta" 5}))
           "a usage that is no map"           (conj hi (message-delta {"usage" [1]}))
           "citations that are no list"       [start (block-start 0 {"type" "text" "text" "" "citations" 5})
                                               {"type" "content_block_delta" "index" 0
                                                "delta" {"type" "citations_delta" "citation" {}}}]}]
    (is (= :tools.agents.anthropic.error/invalid-response (err-type (thrown #(a/accumulate-stream events)))) what)))

(deftest nothing-after-message-stop-changes-the-message
  (let [events   (conj hi (block-stop 0) (message-delta {"delta" {"stop_reason" "end_turn"}}) stop)
        complete (a/accumulate-stream events)]
    (doseq [late [(text 0 "late") (block-start 0) (block-start 1) (block-start 7) (block-stop 5) start stop
                  (message-delta {"delta" {"stop_reason" "x"} "usage" {"output_tokens" 99}})
                  {"type" "error" "error" {"type" "api_error"}} {"type" "ping"} nil]]
      (testing (pr-str late)
        (let [m (a/accumulate-event complete late)]
          (is (= complete m))
          (is (a/stream-complete? m)))))))

(deftest index-that-is-no-position-is-an-invalid-response ; ANT-14
  (doseq [i  [nil -1 0.0 1.5 "0" 1e30]
          ev [(block-start i) (text i "x") (block-stop i)]]
    (is (= :tools.agents.anthropic.error/invalid-response (err-type (thrown #(a/accumulate-stream (conj hi ev)))))
        (pr-str ev))))

(deftest usage-count-of-zero-replaces-the-earlier-one ; ANT-16
  (is (= {"input_tokens" 0 "output_tokens" 0}
         (get (a/accumulate-stream (conj hi (message-delta {"usage" {"input_tokens" 0 "output_tokens" 0}}))) "usage"))))

(defn- delta [i m] {"type" "content_block_delta" "index" i "delta" m})
(defn- json-part [i s] (delta i {"type" "input_json_delta" "partial_json" s}))
(defn- tool [i id kind] (block-start i {"type" kind "id" id "name" "f" "input" {}}))

(deftest every-kind-of-block-with-interleaved-deltas ; ANT-12
  (let [cite {"type" "char_location" "cited_text" "x"}
        m (a/accumulate-stream
           [start
            (block-start 0 {"type" "thinking" "thinking" "" "signature" ""}) (delta 0 {"type" "thinking_delta" "thinking" "hm"})
            (block-start 1) (text 1 "a") (delta 0 {"type" "thinking_delta" "thinking" "m"})
            (tool 2 "t1" "tool_use") (tool 3 "t2" "server_tool_use")
            (json-part 2 "{\"x\":") (json-part 3 "{\"q\":[1") (text 1 "b") (json-part 2 "1}") (json-part 3 ",2]}")
            (delta 0 {"type" "signature_delta" "signature" "SIG"}) (delta 1 {"type" "citations_delta" "citation" cite})
            (block-stop 3) (block-stop 0) (block-stop 2) (block-stop 1)
            (message-delta {"delta" {"stop_reason" "tool_use"} "usage" {"output_tokens" 7}}) stop])]
    (is (= {"id" "msg_1" "role" "assistant" "stop_reason" "tool_use" "stop_sequence" nil
            "usage" {"input_tokens" 3 "output_tokens" 7}
            "content" [{"type" "thinking" "thinking" "hmm" "signature" "SIG"}
                       {"type" "text" "text" "ab" "citations" [cite]}
                       {"type" "tool_use" "id" "t1" "name" "f" "input" {"x" 1}}
                       {"type" "server_tool_use" "id" "t2" "name" "f" "input" {"q" [1 2]}}]}
           m))
    (is (= [true true "ab" [{:id "t1" :name "f" :input {"x" 1}}]]
           [(a/stream-complete? m) (a/tool-use? m) (a/output-text m) (a/tool-calls m)]))))

(deftest tool-input-may-be-split-anywhere ; ANT-17
  (let [value {"s" (str "a\"\\" (char 0xe9) (char 0xd83d) (char 0xde00) (char 10)) "n" [1 -2.5]}
        json  (str "{\"s\":\"a\\\"\\\\\\" "u00e9\\" "ud83d\\" "ude00\\n\",\"n\":[1,-2.5]}")]
    (is (= value (a/read-json json)) "the test's own text")
    (doseq [i (range (inc (count json)))]
      (is (= value (get-in (a/accumulate-stream [start (tool 0 "t" "tool_use") (json-part 0 (subs json 0 i))
                                                 (json-part 0 (subs json i)) (block-stop 0)])
                           ["content" 0 "input"]))
          i))))

(deftest unknown-and-mismatched-types-change-nothing ; ANT-18
  (let [before (a/accumulate-stream hi)]
    (doseq [ev [{"type" "future_event" "index" 9} {"type" "ping"} (delta 0 {"type" "future_delta" "text" "x"})
                (delta 0 {"type" "thinking_delta" "thinking" "x"}) (json-part 0 "{") (delta 0 {"type" "signature_delta" "signature" "x"})]]
      (is (= before (a/accumulate-stream (conj hi ev))) (pr-str ev)))
    (let [odd (block-start 1 {"type" "future_block" "data" {"a" 1}})]
      (is (= {"type" "future_block" "data" {"a" 1}}
             (get-in (a/accumulate-stream (conj hi odd (text 1 "x") (block-stop 1))) ["content" 1]))))))

(deftest half-event-at-the-end-is-not-delivered ; ANT-19
  (let [sse    (fn [ev] (str "event: " (get ev "type") "\ndata: " (a/write-json ev) "\n\n"))
        whole  (apply str (map sse hi))
        client (fn [body] (a/client {:api-key "k" :http (constantly {:status 200 :headers {} :body body})}))]
    (doseq [cut [1 2 9 20]]
      (let [half (sse stop)
            m    (a/accumulate-stream (a/messages-stream (client (str whole (subs half 0 (- (count half) cut)))) {}))]
        (is (= [(a/accumulate-stream hi) false] [m (a/stream-complete? m)]) cut)))
    (is (a/stream-complete? (a/accumulate-stream (a/messages-stream (client (str whole (sse stop))) {}))))))
