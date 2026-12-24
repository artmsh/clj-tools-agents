(ns tools.agents.openai.red-test
  "RED until ruled on: laws of the OpenAI client that do not hold yet, one test
   per defect. Not to be merged as it is."
  (:require [clojure.test :refer [deftest is]]
            [tools.agents.openai :as oai]
            [tools.agents.simulation :as sim :refer [many one-in?]]))

(deftest a-long-retry-after-takes-no-time
  (doseq [header ["retry-after" "retry-after-ms"]
          text   [(str (apply str (repeat 8000 "1")) "x") (str "1." (apply str (repeat 8000 "1")) "x")]]
    (let [t0 (System/nanoTime)]
      (oai/parse-retry-after-ms {header text} 0)
      (is (< (quot (- (System/nanoTime) t0) 1000000) 1000) (str header ", " (count text) " characters")))))

(def ^:private chunks
  (let [chunk (fn [choice] {"object" "chat.completion.chunk" "choices" [(merge {"index" 0} choice)]})]
    [(chunk {"delta" {"role" "assistant" "content" "a"} "logprobs" {"content" [{"token" "a"}]}})
     (chunk {"delta" {"content" "b" "tool_calls" [{"index" 0 "id" "c" "function" {"arguments" "{"}}]} "logprobs" {"content" [{"token" "b"}]}})
     (chunk {"delta" {"tool_calls" [{"index" 0 "function" {"arguments" "}"}}] "n" 1}})
     (chunk {"delta" {"n" 1} "finish_reason" "stop"})]))

(deftest damaged-chat-chunks-are-read-or-refused
  (sim/check! "openai, damaged chat chunks"
              {:gen     (sim/mixed (fn [r] (into (subvec chunks 0 2) (many r 1 3 #(sim/damage r (nth chunks (if (one-in? r 2) 1 3)))))))
               :check   (fn [cs]
                          (let [e (try (oai/accumulate-chat-completion-stream cs) nil (catch Exception e e))]
                            (when-not (or (nil? e) (= "tools.agents.openai" (some-> (:type (ex-data e)) namespace)))
                              {:class (class e) :detail (str e)})))
               :smaller sim/smaller
               :n       2000}))
