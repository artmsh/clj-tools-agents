(ns tools.agents.mcp.results-test
  "What the return value of a handler becomes on the wire, and which of its
   notifications are sent."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]))

(defn- ask
  ([srv method params] (ask srv method params {}))
  ([srv method params meta-opts]
   (server/handle srv (mcp/request 1 method (assoc params "_meta" (mcp/request-meta meta-opts))))))

(defn- result-or-code [res]
  (let [r (:response res)]
    (or (get-in r ["error" "code"]) (dissoc (get r "result") "_meta" "ttlMs" "cacheScope"))))

(deftest a-tool-result-always-has-content
  (doseq [[returned expected]
          [[{} {"content" [] "resultType" "complete"}]
           [nil {"content" [] "resultType" "complete"}]
           ["hi" {"content" [(mcp/text "hi")] "resultType" "complete"}]
           [5 {"content" [(mcp/text "5")] "resultType" "complete"}]
           [[] {"content" [] "resultType" "complete"}]
           [[(mcp/text "x") (mcp/image "b" "image/png")] {"content" [(mcp/text "x") (mcp/image "b" "image/png")] "resultType" "complete"}]
           [{"structuredContent" {"a" 1}} {"content" [] "structuredContent" {"a" 1} "resultType" "complete"}]
           [{"resultType" "complete" "isError" true} {"content" [] "isError" true "resultType" "complete"}]
           [{"content" [(mcp/text "x")]} {"content" [(mcp/text "x")] "resultType" "complete"}]
           [{"resultType" "x-later" "taskId" "7"} {"resultType" "x-later" "taskId" "7"}]
           [(mcp/input-required {:request-state "s"}) {"resultType" "input_required" "requestState" "s"}]]]
    (is (= expected (result-or-code (ask (server/server {:name "s" :tools [{:name "t" :handler (fn [_ _] returned)}]})
                                         "tools/call" {"name" "t"})))
        (pr-str returned))))

(deftest a-resource-handler-may-return-a-complete-result
  (let [c (mcp/text-contents "x://1" "hi")]
    (doseq [[returned expected]
            [["hi" [c]] [c [c]] [[c c] [c c]] [nil []]
             [{"contents" [c]} [c]] [{"contents" c} [c]] [{"contents" "hi"} [c]] [{"contents" []} []]
             [(mcp/result {"contents" [c]}) [c]] [(mcp/result {}) []]]
            :let [srv (server/server {:name "s"
                                      :resources [{:name "r" :uri "x://1" :handler (fn [_ _] returned)}]
                                      :resource-templates [{:name "t" :uri-template "y://{a}" :handler (fn [_ _ _] returned)}]})]]
      (is (= {"contents" expected "resultType" "complete"} (result-or-code (ask srv "resources/read" {"uri" "x://1"}))) (pr-str returned))
      (is (= 1 (count (filter #{"contents"} (keys (get-in (ask srv "resources/read" {"uri" "y://1"}) [:response "result"]))))))))
  (testing "its own cache fields and _meta stay"
    (let [srv (server/server {:name "s" :cache {:ttl-ms 5}
                              :resources [{:name "r" :uri "x://1"
                                           :handler (fn [_ _] {"contents" [] "ttlMs" 9 "_meta" {"a" 1}})}]})
          r (get-in (ask srv "resources/read" {"uri" "x://1"}) [:response "result"])]
      (is (= [9 "private" 1] [(get r "ttlMs") (get r "cacheScope") (get-in r ["_meta" "a"])])))))

(deftest an-extension-method-has-to-return-a-map
  (doseq [returned [nil "x" 5 [1]]]
    (is (= -32603 (result-or-code (ask (server/server {:name "s" :methods {"x/y" (fn [_ _] returned)}}) "x/y" {}))) (pr-str returned)))
  (is (= {"a" 1 "resultType" "complete"}
         (result-or-code (ask (server/server {:name "s" :methods {"x/y" (fn [_ _] {"a" 1})}}) "x/y" {})))))

(deftest a-prompt-without-a-description-has-none
  (doseq [returned ["hi" [(mcp/user-message (mcp/text "hi"))]]]
    (is (= {"messages" [{"role" "user" "content" {"type" "text" "text" "hi"}}] "resultType" "complete"}
           (result-or-code (ask (server/server {:name "s" :prompts [{:name "p" :handler (fn [_ _] returned)}]})
                                "prompts/get" {"name" "p"}))))))

(deftest a-completion-holds-at-most-100-values
  (let [ref {"type" "ref/prompt" "name" "p"}
        argument {"name" "a" "value" ""}
        values (mapv str (range 150))
        complete (fn [returned params]
                   (let [calls (atom 0)
                         r (result-or-code (ask (server/server {:name "s" :completions (fn [& _] (swap! calls inc) returned)})
                                                "completion/complete" params))]
                     [(get r "completion" r) @calls]))
        params {"ref" ref "argument" argument}]
    (doseq [[returned expected]
            [[values {"values" (vec (take 100 values)) "total" 150 "hasMore" true}]
             [{"values" values} {"values" (vec (take 100 values)) "total" 150 "hasMore" true}]
             [{"values" values "total" 900} {"values" (vec (take 100 values)) "total" 900 "hasMore" true}]
             [{"values" ["a"] "hasMore" true} {"values" ["a"] "hasMore" true}]
             [{} {"values" []}]
             [nil {"values" []}]]]
      (is (= [expected 1] (complete returned params))))
    (testing "100 values are all sent, one more is told of, in every shape"
      (doseq [[n total more?] [[100 100 false] [101 101 true]]
              shape [vec #(map identity %) #(array-map "values" (vec %)) #(array-map "values" (map identity %))]
              :let [[{:strs [values hasMore] :as completion} calls] (complete (shape (map str (range n))) params)]]
        (is (= [(map str (range 100)) 1] [values calls]))
        ;; a completion map of 100 is sent as the hook made it, without a total
        (is (= [total more?] [(get completion "total" 100) (boolean hasMore)]))))
    (is (= [-32603 1] (complete 5 params)) "a number is no completion")
    (doseq [bad [{} {"ref" ref} {"argument" argument} {"ref" "p" "argument" argument} {"ref" ref "argument" "a"}
                 {"ref" ref "argument" {"name" "a"}} {"ref" ref "argument" {"name" 1 "value" ""}} {"ref" ref "argument" {"name" "a" "value" 5}}]]
      (is (= [-32602 0] (complete ["x"] bad)) (pr-str bad)))))

(deftest nothing-is-sent-for-a-request-after-its-response
  (let [ctx* (atom nil)
        sent (atom [])
        srv (server/server {:name "s" :logging? true
                            :tools [{:name "t" :handler (fn [ctx _] (reset! ctx* ctx) ((:progress! ctx) 1) "done")}]})
        res (server/handle srv (mcp/request 1 "tools/call" {"name" "t" "_meta" (mcp/request-meta {:progress-token "p" :log-level "debug"})})
                           {:emit! #(swap! sent conj (get % "method"))})]
    ((:progress! @ctx*) 2)
    ((:log! @ctx*) "error" "late")
    (is (= ["notifications/progress"] @sent))
    (is (= 1 (count (:notifications res))))))

(deftest log-messages-need-the-logging-capability
  (doseq [[logging? expected] [[true ["notifications/message"]] [false []] [nil []]]]
    (let [srv (server/server {:name "s" :logging? logging?
                              :tools [{:name "t" :handler (fn [ctx _] ((:log! ctx) "error" "x") "done")}]})]
      (is (= expected (mapv #(get % "method") (:notifications (ask srv "tools/call" {"name" "t"} {:log-level "debug"}))))
          (pr-str logging?)))))
