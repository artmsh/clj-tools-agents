(ns tools.agents.schema-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.json :as json]
            [tools.agents.schema :as schema]))

(deftest primitive-constructors-and-verbatim-overrides
  (doseq [[build type] [[schema/string "string"] [schema/number "number"]
                       [schema/integer "integer"] [schema/boolean "boolean"]]]
    (is (= {"type" type} (build)))
    (let [opts {"type" [type "null"] "x-custom" {"kept" true}
                "default" nil "description" "Exact wire keys"}]
      (is (= opts (build opts)))
      (is (= opts (json/read-json (json/write-json (build opts)))))))
  (testing "constraints and false/zero defaults stay data, with no inference"
    (is (= {"type" "number" "minimum" 0 "maximum" 10 "default" 0}
           (schema/number {"minimum" 0 "maximum" 10 "default" 0})))
    (is (= {"type" "boolean" "default" false}
           (schema/boolean {"default" false}))))
  (testing "opts do not translate keys or hide unknown ones"
    (is (= {"type" "string" :typo-key true}
           (schema/string {:typo-key true})))))

(deftest objects-keep-required-explicit-and-encode-names
  (is (= {"type" "object" "properties" {}} (schema/object)))
  (let [properties {:tenant-id (schema/string {"default" "acme"})
                    "page" (schema/integer)}
        expected {"type" "object"
                  "properties" {"tenant-id" {"type" "string" "default" "acme"}
                                "page" {"type" "integer"}}}]
    (is (= expected (schema/object properties)))
    (is (= expected (schema/object properties nil)))
    (is (= (assoc expected "required" []) (schema/object properties [])))
    (is (= (assoc expected "required" ["tenant-id" "page"])
           (schema/object properties [:tenant-id "page"])))
    (is (= (assoc expected "title" "Input" "description" "Page selection")
           (schema/object properties nil
                          {"title" "Input" "description" "Page selection"}))))
  (testing "opts win even over generated structural fields"
    (is (= {"type" "object" "properties" {} "required" ["raw"]}
           (schema/object {:generated (schema/string)} [:generated]
                          {"properties" {} "required" ["raw"]})))))

(deftest two-properties-with-one-name-are-refused
  (doseq [[f property] [[#(schema/object {"a" (schema/string) :a (schema/integer)}) "a"]
                        [#(schema/object {:x/b true :b false "c" true} ["c"]) "b"]
                        [#(schema/object {'d true :d false} nil {"title" "t"}) "d"]
                        [#(schema/object {} nil {"title" "t" :title "u"}) "title"]
                        [#(schema/string {:type "x"}) "type"]
                        [#(schema/array {} {:items {}}) "items"]
                        [#(schema/enum [1] {"x-a" 1 :x-a 2}) "x-a"]]]
    (let [e (try (f) nil (catch Exception e e))]
      (is (= {:type :tools.agents.schema/duplicate-property :property property} (ex-data e)) (str e))
      (is (str/includes? (str (some-> e ex-message)) (pr-str property)))))
  (is (= {"type" "string" :typo-key 1 "x" 2} (schema/string {:typo-key 1 "x" 2})) "one spelling each stays as it is"))

(deftest properties-may-be-pairs ; R121
  (let [pairs [[:a (schema/string)] ["b" (schema/integer)] ['c false]]
        want  {"type" "object" "properties" {"a" {"type" "string"} "b" {"type" "integer"} "c" false}}]
    (doseq [[what properties] {"vector" pairs "lazy seq" (map identity pairs) "seq of a map" (seq (into {} pairs))}]
      (testing what
        (is (= want (schema/object properties)))
        (is (= (assoc want "required" ["a"] "title" "t") (schema/object properties [:a] {"title" "t"})))))
    (is (= {"type" "object" "properties" {}} (schema/object []) (schema/object nil))))
  (doseq [twice [[["a" (schema/string)] [:a (schema/integer)]] (list ["b" true] ["a" 1] ["a" 1]) (map vector ['a :x/a] [1 2])]]
    (let [e (try (schema/object twice) nil (catch Throwable e e))]
      (is (= {:type :tools.agents.schema/duplicate-property :property "a"} (ex-data e)) (str e)))))

(deftest nested-arrays-enums-and-raw-schemas-compose
  (let [raw {"$ref" "#/$defs/Value" "x-custom" [false nil 0]}
        built (schema/object
               {:nested (schema/object
                          {"values" (schema/array raw {"minItems" 1})
                           :choice (schema/enum ["a" "b"] {"default" "a"})
                           :anything true :nothing false})}
               [:nested]
               {"additionalProperties" false})]
    (is (= {"type" "object"
            "properties"
            {"nested" {"type" "object"
                       "properties" {"values" {"type" "array" "items" raw "minItems" 1}
                                     "choice" {"enum" ["a" "b"] "default" "a"}
                                     "anything" true "nothing" false}}}
            "required" ["nested"] "additionalProperties" false}
           built))
    (is (identical? raw (get-in built ["properties" "nested" "properties" "values" "items"])))
    (is (= built (json/read-json (json/write-json built)))))
  (is (= {"type" "array" "items" false} (schema/array false)))
  (is (= {"enum" [false nil 0]} (schema/enum '(false nil 0))))
  (is (= {"enum" [1 2] "type" "integer"}
         (schema/enum [1 2] {"type" "integer"}))))
