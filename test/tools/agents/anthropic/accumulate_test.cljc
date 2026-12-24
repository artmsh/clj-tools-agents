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
