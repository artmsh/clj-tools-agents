(ns tools.agents.mcp.client-rules-test
  "What the client accepts as a result, and when it stops asking."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]))

(defn- failure [f]
  (try [:returned (f)] (catch Throwable e (or (:type (ex-data e)) (class e)))))

(defn- answering
  "[client requests]: respond makes the response of each request, 50 at most."
  ([respond] (answering respond nil))
  ([respond opts]
   (let [requests (atom [])]
     [(client/client (merge {:name "c" :send! (fn [req]
                                                       (when (< 50 (count (swap! requests conj req)))
                                                         (throw (ex-info "still asking" {:type ::endless})))
                                                       (respond req))} opts))
      requests])))

(def ^:private violation :tools.agents.mcp.error/protocol-violation)

(deftest a-result-type-nobody-knows-is-a-violation
  (doseq [t ["weird" 5 nil "" {"a" 1}]]
    (is (= violation (failure #(client/result-of {"jsonrpc" "2.0" "id" 1 "result" {"resultType" t}}))) (pr-str t)))
  (is (= [:returned {"resultType" "complete"}] (failure #(client/result-of {"jsonrpc" "2.0" "id" 1 "result" {}})))))

(deftest the-answer-has-to-carry-the-id-of-the-request
  (doseq [respond [(fn [_] (mcp/result-response 99 {})) (fn [_] (mcp/error-response 99 -32601 "no"))]]
    (is (= violation (failure #(client/discover! (first (answering respond)))))))
  (testing "an error without an id is an answer"
    (is (= :tools.agents.mcp.error/parse (failure #(client/discover! (first (answering (fn [_] (mcp/error-response nil -32700 "bad"))))))))))

(deftest a-cancelled-request-is-named-as-such
  (let [e (try (client/discover! (first (answering (fn [_] nil)))) (catch Exception e e))]
    (is (= violation (:type (ex-data e))))
    (is (str/includes? (ex-message e) "cancelled"))))

(deftest input-required-is-for-three-methods-only
  (let [asks (fn [req] (mcp/result-response (get req "id") (mcp/input-required {:request-state "s"})))
        unsupported :tools.agents.mcp.error/mrtr-unsupported-method]
    (doseq [f [client/discover! client/list-tools! client/list-all-tools! client/list-all-prompts! client/list-all-resources!
               client/list-all-resource-templates! #(client/complete! % (client/prompt-ref "p") {"name" "a" "value" ""})
               #(client/call! % "x/y")]]
      (is (= unsupported (failure #(f (first (answering asks)))))))
    (doseq [f [#(client/call-tool! % "t") #(client/read-resource! % "x://1") #(client/get-prompt! % "p")]]
      (is (= :tools.agents.mcp.error/mrtr-exhausted (failure #(f (first (answering asks {:max-rounds 1})))))))))

(deftest every-round-has-an-id-of-its-own
  (doseq [id [nil 9 2 "mine"]]
    (let [[c requests] (answering (fn [req] (mcp/result-response (get req "id") (mcp/input-required {:request-state "s"}))) {:max-rounds 4})]
      (failure #(client/call-tool! c "t" nil {:id id}))
      (let [ids (map #(get % "id") @requests)]
        (is (= 5 (count ids) (count (distinct ids))) (pr-str id ids))
        (when id (is (= id (first ids))))))))

(defn- pages
  "A client whose tools/list answers with (page cursor), cursor nil at first."
  [page]
  (answering (fn [req] (mcp/result-response (get req "id") (page (get-in req ["params" "cursor"]))))))

(deftest a-repeated-cursor-ends-the-walk
  (doseq [[label next-cursor asked] [["the same" (constantly "a") 2]
                                     ["a cycle" {nil "a" "a" "b" "b" "c" "c" "a"} 4]
                                     ["the empty one" (constantly "") 2]]]
    (testing label
      (let [[c requests] (pages (fn [cursor] {"tools" [] "nextCursor" (next-cursor cursor)}))]
        (is (= violation (failure #(client/list-all-tools! c))))
        (is (= asked (count @requests)))))))

(deftest a-walk-follows-every-cursor-once
  (let [[c requests] (pages (fn [cursor] (case cursor nil {"tools" [1 2] "nextCursor" ""} "" {"tools" [] "nextCursor" "x"} "x" {"tools" [3]})))]
    (is (= [1 2 3] (client/list-all-tools! c)))
    (is (= [nil "" "x"] (map #(get-in % ["params" "cursor"]) @requests)))))

(deftest a-list-that-is-none-is-a-violation
  (doseq [page [{"tools" "abc"} {"tools" {"a" 1}} {"tools" 5} {"tools" [] "nextCursor" 5} {"tools" [] "nextCursor" {"a" 1}}]]
    (is (= violation (failure #(client/list-all-tools! (first (pages (constantly page)))))) (pr-str page)))
  (doseq [page [{} {"tools" nil} {"tools" [] "nextCursor" nil}]]
    (is (= [:returned []] (failure #(client/list-all-tools! (first (pages (constantly page)))))) (pr-str page))))

(deftest an-interrupted-probe-does-not-take-the-server-for-an-old-one
  (is (= InterruptedException (failure #(client/probe! (first (answering (fn [_] (throw (InterruptedException.))))))))))
