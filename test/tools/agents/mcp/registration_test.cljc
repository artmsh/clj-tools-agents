(ns tools.agents.mcp.registration-test
  "What server/server refuses to build, and paging."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]))

(def ^:private ok (fn [& _] "x"))

(defn- refusal [opts]
  (try (server/server (merge {:name "s"} opts)) :built
       (catch Exception e (select-keys (ex-data e) [:type :option]))))

(deftest a-resource-needs-a-uri-of-its-own
  (doseq [uri [nil 5 ""]]
    (is (= {:type :tools.agents.mcp.error/invalid-registration}
           (refusal {:resources [{:name "r" :uri uri :handler ok}]})) (pr-str uri)))
  (is (= {:type :tools.agents.mcp.error/duplicate-name}
         (refusal {:resources [{:name "a" :uri "x://1" :handler ok} {:name "b" :uri "x://1" :handler ok}]})))
  (testing "two resources may share a name"
    (is (= :built (refusal {:resources [{:name "a" :uri "x://1" :handler ok} {:name "a" :uri "x://2" :handler ok}]})))))

(deftest a-page-size-is-a-positive-integer-or-a-map-of-them
  (doseq [bad [0 -1 "10" 1.5 10.0 true {:tools 0} {:tools "a"} {:tools -1} {:toolz 5} {"tools" 5} [5]]]
    (is (= {:type :tools.agents.mcp.error/invalid-options :option :page-size} (refusal {:page-size bad})) (pr-str bad)))
  (doseq [good [nil 1 10 {} {:tools 1} {:tools 1 :resources 2 :resource-templates 3 :prompts 4} {:tools nil}]]
    (is (= :built (refusal {:page-size good})) (pr-str good))))

(defn- list-tools [srv cursor]
  (:response (server/handle srv (mcp/request 1 "tools/list" (cond-> {"_meta" (mcp/request-meta {})}
                                                              (not= ::none cursor) (assoc "cursor" cursor))))))

(deftest a-cursor-is-good-only-where-a-list-is-paged
  (let [tools (mapv (fn [i] {:name (str "t" i) :handler ok}) (range 5))
        unpaged (server/server {:name "s" :tools tools})
        others-paged (server/server {:name "s" :tools tools :page-size {:prompts 2}})
        paged (server/server {:name "s" :tools tools :page-size 2})]
    (doseq [srv [unpaged others-paged]]
      (doseq [cursor ["o2" "o0" "x" "" 5]]
        (is (= -32602 (get-in (list-tools srv cursor) ["error" "code"])) (pr-str cursor)))
      (doseq [cursor [::none nil]]
        (is (= 5 (count (get-in (list-tools srv cursor) ["result" "tools"]))))))
    (doseq [cursor ["x" "" 5 "o" "o-1" "o99999999999999999999" {"a" 1}]]
      (is (= -32602 (get-in (list-tools paged cursor) ["error" "code"])) (pr-str cursor)))
    (testing "a cursor past the end is an empty last page"
      (is (= [[] nil] ((juxt #(get % "tools") #(get % "nextCursor")) (get (list-tools paged "o99") "result")))))))
