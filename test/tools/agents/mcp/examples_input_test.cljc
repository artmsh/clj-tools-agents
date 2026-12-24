(ns tools.agents.mcp.examples-input-test
  "The example servers with input their schemas do not allow."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [examples.mcp.everything :as everything]
            [examples.mcp.search :as search]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]))

(def ^:private srv (everything/everything-server {:sleep-fn (fn [_]) :timestamp-fn (constantly "T")}))

(defn- ask
  "The error code of a request, or :ok; and how many notifications it sent."
  ([method params] (ask srv method params))
  ([srv method params]
   (let [{:keys [response notifications]}
         (server/handle srv (mcp/request 1 method (assoc params "_meta" (mcp/request-meta {:progress-token "p"}))))]
     [(or (get-in response ["error" "code"]) (if (get-in response ["result" "isError"]) :is-error :ok)) (count notifications)])))

(deftest a-resource-id-is-a-positive-integer-in-plain-digits
  (doseq [id ["0" "-1" "1abc" "1 2" "1%20" " 1" "1 " "1.5" "1.0" "1e2" "+1" "01" "" "abc" "[1]"
              ;; more digits than a long is sure to hold
              "9999999999999999999" "123456789012345678901234567890"]
          uri [(everything/text-resource-uri id) (everything/blob-resource-uri id)]]
    (is (= [-32602 0] (ask "resources/read" {"uri" uri})) uri))
  (doseq [id ["1" "100" "101" "999999999" "999999999999999999"]]
    (is (= [:ok 0] (ask "resources/read" {"uri" (everything/text-resource-uri id)})) id)))

(deftest a-tool-refuses-arguments-its-schema-does-not-allow
  (doseq [[tool args] [["echo" {}] ["echo" {"message" 5}] ["echo" {"message" nil}]
                       ["get-resource-links" {"count" 1.5}] ["get-resource-links" {"count" 0}] ["get-resource-links" {"count" 11}]
                       ["get-resource-links" {"count" "3"}]
                       ["trigger-long-running-operation" {"duration" -1}] ["trigger-long-running-operation" {"duration" "1"}]
                       ["trigger-long-running-operation" {"steps" -5}] ["trigger-long-running-operation" {"steps" 0}]
                       ["trigger-long-running-operation" {"steps" 1.5}] ["trigger-long-running-operation" {"steps" 1000000}]
                       ["register-resource" {}] ["register-resource" {"name" "n"}] ["register-resource" {"text" "t"}]
                       ["register-resource" {"name" 5 "text" "t"}]
                       ["touch-resource" {}]]]
    (is (= [-32602 0] (ask "tools/call" {"name" tool "arguments" args})) (str tool args))))

(deftest a-tool-takes-what-its-schema-allows
  (doseq [[tool args sent] [["echo" {"message" ""} 0] ["get-resource-links" {} 0] ["get-resource-links" {"count" 10} 0]
                            ["trigger-long-running-operation" {} 5]
                            ["trigger-long-running-operation" {"duration" 0 "steps" 1} 1]
                            ["trigger-long-running-operation" {"duration" 0.5 "steps" 1000} 1000]
                            ["register-resource" {"name" "n" "text" "t"} 0]]]
    (is (= [:ok sent] (ask "tools/call" {"name" tool "arguments" args})) (str tool args))))

(deftest a-search-needs-a-query-and-an-empty-variable-counts-as-unset
  (let [urls (atom [])
        srv (search/search-server (fn [url] (swap! urls conj url) {:status 200 :body "{}"}) "https://search.example")]
    (doseq [args [{} {"query" nil} {"query" 5}]]
      (is (= [-32602 0] (ask srv "tools/call" {"name" "search" "arguments" args})) (pr-str args)))
    (is (= [] @urls))
    (is (= [:ok 0] (ask srv "tools/call" {"name" "search" "arguments" {"query" "a b"}})))
    (is (str/starts-with? (first @urls) "https://search.example/search?q=a+b")))
  (testing "SEARXNG_URL"
    (doseq [unset [nil "" "  "]]
      (is (= search/default-searxng-url (search/searxng-url unset))))
    (is (= "https://x.example" (search/searxng-url "https://x.example")))))
