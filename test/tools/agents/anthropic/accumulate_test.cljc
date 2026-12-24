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
