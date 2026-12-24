(ns tools.agents.mcp.param-headers-test
  "The x-mcp-header annotations of a tool, and the Mcp-Param-* headers a call
   of it has to carry."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.http :as http]
            [tools.agents.mcp.server :as server]))

(def schema
  {"type" "object"
   "properties" {"region" {"type" "string" "x-mcp-header" "Region"}
                 "n" {"type" "integer" "x-mcp-header" "N"}
                 "dry" {"type" "boolean" "x-mcp-header" "Dry"}
                 "where" {"type" "object" "properties" {"zone" {"type" "string" "x-mcp-header" "Zone"}}}
                 "plain" {"type" "string"}}})

(def calls (atom 0))

(def srv
  (server/server {:name "s"
                  :tools [{:name "t" :input-schema schema :handler (fn [_ _] (swap! calls inc) "ran")}
                          {:name "kw" :handler (fn [_ _] (swap! calls inc) "ran")
                           :input-schema {:type "object" :properties {:region {:type "string" :x-mcp-header "Region"}}}}]}))

(defn- post
  "[status error-code handler-ran?] for a call with exactly these Mcp-Param headers."
  ([args headers] (post "t" args headers nil))
  ([tool args headers opts]
   (let [message (mcp/request 1 "tools/call" (cond-> {"name" tool "_meta" (mcp/request-meta {})}
                                               (not= ::none args) (assoc "arguments" args)))
         before @calls
         r (http/handle-http srv {:request-method :post
                                  :headers (merge (http/request-headers message) headers)
                                  :body (mcp/write-json message)}
                             opts)]
     [(:status r) (get-in (mcp/read-json (:body r)) ["error" "code"]) (= 1 (- @calls before))])))

(def ran [200 nil true])
(def refused [400 -32020 false])

(deftest the-server-checks-the-headers-its-own-tools-ask-for
  (doseq [[args headers expected]
          [[{"region" "eu"} {"Mcp-Param-Region" "eu"} ran]
           [{"region" "eu"} {"mcp-param-region" "eu"} ran]
           [{"region" "eu"} {} refused]
           [{"region" "eu"} {"Mcp-Param-Region" "us"} refused]
           [{"region" "eu"} {"Mcp-Param-Region" "EU"} refused]
           [{"region" "é"} {"Mcp-Param-Region" "=?base64?w6k=?="} ran]
           [{"region" "é"} {"Mcp-Param-Region" "=?base64?w6o=?="} refused]
           [{"region" "é"} {"Mcp-Param-Region" "=?base64?w6*?="} refused]
           [{"dry" false} {"Mcp-Param-Dry" "false"} ran]
           [{"dry" false} {"Mcp-Param-Dry" "true"} refused]
           [{"dry" false} {} refused]
           [{"where" {"zone" "a"}} {"Mcp-Param-Zone" "a"} ran]
           [{"where" {"zone" "a"}} {"Mcp-Param-Zone" "b"} refused]
           [{"where" {"zone" "a"}} {} refused]
           ;; integers are compared as numbers
           [{"n" 42} {"Mcp-Param-N" "42"} ran]
           [{"n" 42} {"Mcp-Param-N" "42.0"} ran]
           [{"n" 42.0} {"Mcp-Param-N" "42"} ran]
           [{"n" 42} {"Mcp-Param-N" "43"} refused]
           [{"n" 42} {"Mcp-Param-N" "0x2a"} refused]
           [{"n" 42} {"Mcp-Param-N" ""} refused]
           [{"n" 42} {"Mcp-Param-N" "1e999999999"} refused]
           ;; a header without its argument routes on something the body does not say
           [{} {"Mcp-Param-Region" "eu"} refused]
           [::none {"Mcp-Param-Region" "eu"} refused]
           [{"region" nil} {"Mcp-Param-Region" "eu"} refused]
           [{"region" nil} {} ran]
           [{} {} ran]
           ;; a header no annotation asks for is not looked at
           [{"plain" "x"} {"Mcp-Param-Plain" "y" "Mcp-Param-Other" "z"} ran]]]
    (testing (str args " with " headers)
      (is (= expected (post args headers))))))

(deftest annotations-written-with-keywords-count-as-well
  (is (= refused (post "kw" {"region" "eu"} {} nil)))
  (is (= ran (post "kw" {"region" "eu"} {"Mcp-Param-Region" "eu"} nil))))

(deftest tools-by-name-takes-the-place-of-the-servers-own-definition
  (let [opts {:tools-by-name {"t" {"name" "t" "inputSchema" {"type" "object" "properties" {"plain" {"type" "string" "x-mcp-header" "Plain"}}}}}}]
    (is (= ran (post "t" {"region" "eu"} {} opts)))
    (is (= refused (post "t" {"plain" "x"} {} opts)))
    (testing "and a tool it does not name keeps the server's"
      (is (= refused (post "kw" {"region" "eu"} {} opts))))))

(deftest arguments-of-the-wrong-shape-come-before-their-headers
  (is (= [400 -32602 false] (post [1] {"Mcp-Param-Region" "eu"}))))

(def ^:private annotated {"type" "string" "x-mcp-header" "X"})

(def unreachable
  "Every place in a schema that a properties chain from the root does not
   reach, with an annotation in it."
  (into {"the root" (assoc annotated "properties" {})
         "properties below items" {"properties" {"a" {"type" "array" "items" {"properties" {"b" annotated}}}}}}
        (concat
         (for [k ["items" "additionalItems" "contains" "propertyNames" "additionalProperties" "unevaluatedItems"
                  "unevaluatedProperties" "not" "if" "then" "else"]]
           [k {"properties" {"a" {k annotated}}}])
         (for [k ["prefixItems" "oneOf" "anyOf" "allOf" "items"]]
           [(str k " as an array") {"properties" {"a" {k [{} annotated]}}}])
         (for [k ["patternProperties" "$defs" "definitions" "dependentSchemas"]]
           [k {k {"a" annotated}}]))))

(deftest an-annotation-that-cannot-be-reached-is-a-problem-and-no-header
  (doseq [[place s] unreachable]
    (testing place
      (is (= 1 (count (http/validate-x-mcp-headers s))))
      (is (= {} (http/x-mcp-header-values s {"a" "v"}))))))

(deftest what-only-looks-like-an-annotation-is-none
  (doseq [s [schema nil {} {"type" "object"} true
             {"properties" {"x-mcp-header" {"type" "string"}}}
             {"properties" {"a" {"type" "object" "default" {"x-mcp-header" "X"} "const" {"x-mcp-header" "X"}
                                 "enum" [{"x-mcp-header" "X"}] "examples" [{"x-mcp-header" "X"}]}}}]]
    (is (= [] (http/validate-x-mcp-headers s)) (pr-str s))))

(deftest only-usable-annotations-give-headers
  (doseq [[header type] [["X\r\nEvil: 1" "string"] ["" "string"] [5 "string"] [nil "string"] ["a b" "string"] ["é" "string"]
                         ["Ok" "number"] ["Ok" "object"] ["Ok" nil]]
          :let [s {"properties" {"a" {"type" type "x-mcp-header" header}}}]]
    (is (= 1 (count (http/validate-x-mcp-headers s))) (pr-str header type))
    (is (= {} (http/x-mcp-header-values s {"a" "v"})) (pr-str header type)))
  (let [twice {"properties" {"a" {"type" "string" "x-mcp-header" "X"} "b" {"type" "string" "x-mcp-header" "x"}}}]
    (is (= 1 (count (http/validate-x-mcp-headers twice))))
    (is (= {} (http/x-mcp-header-values twice {"a" "1" "b" "2"})))))

(deftest a-deep-schema-is-walked-without-the-stack
  (let [deep (reduce (fn [s _] {"properties" {"a" s}}) annotated (range 20000))]
    (is (= [] (http/validate-x-mcp-headers deep)))))
