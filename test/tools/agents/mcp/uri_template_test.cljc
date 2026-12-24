(ns tools.agents.mcp.uri-template-test
  "Which URI templates a server takes, and what their variables match."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]))

(deftest a-variable-is-one-path-segment-and-never-a-dot-segment
  (doseq [bad ["../../etc/passwd" "a/b" "/" "/a" "a/" "." ".." "%2e" "%2E" "%2e%2e" "%2E." ".%2e" "%2e%2E" ""]
          template ["file:///docs/{name}" "file:///docs/{name}/raw" "file:///docs/{name}.txt"]
          :let [uri (str/replace template "{name}" bad)]]
    (is (nil? (server/match-uri-template template uri)) (str template " on " uri)))
  (doseq [good ["a" "..." "..a" "a.." "%2e%2e%2e" "a%2Fb" "a b" "é" "-" ":"]
          template ["file:///docs/{name}" "file:///docs/{name}/raw" "file:///docs/{name}.txt"]
          :let [uri (str/replace template "{name}" good)]]
    (is (= {"name" good} (server/match-uri-template template uri)) (str template " on " uri))))

(deftest a-separator-may-occur-in-a-value
  (doseq [[template uri expected]
          [["x://{a}.json" "x://a.json.json" {"a" "a.json"}]
           ["x://{a}.json" "x://a.json" {"a" "a"}]
           ["x://{a}.json" "x://.json" nil]
           ["x://{a}.json" "x://a.jso" nil]
           ["x://{a}-{b}" "x://1-2-3" {"a" "1" "b" "2-3"}]
           ["x://{a}-{b}" "x://-1-2" {"a" "-1" "b" "2"}]
           ["x://{a}-{b}" "x://1-" nil]
           ;; the only split makes a a dot segment
           ["x://{a}.{b}" "x://..b" nil]
           ["x://{a}/{b}" "x://1/2" {"a" "1" "b" "2"}]
           ["x://{a}/{b}" "x://1/2/3" nil]
           ["x://{a}/y/{b}.txt" "x://1/y/2.txt" {"a" "1" "b" "2"}]
           ["x://fixed" "x://fixed" {}]
           ["x://fixed" "x://fixed2" nil]]]
    (is (= expected (server/match-uri-template template uri)) (str template " on " uri))))

(deftest matching-a-long-uri-takes-one-pass
  (let [uri (str "x://" (str/join (repeat 100000 "a-")))]
    (is (= "a" (get (server/match-uri-template "x://{a}-{b}" uri) "a")))
    (is (nil? (server/match-uri-template "x://{a}-{b}-{c}!" uri)))))

(defn- built [template]
  (try (server/server {:name "s" :resource-templates [{:name "r" :uri-template template :handler (fn [_ _ _] "x")}]})
       :built
       (catch Exception e (:type (ex-data e)))))

(deftest a-template-that-cannot-work-is-refused-when-the-server-is-built
  (doseq [bad ["x://{id" "x://id}" "x://{}" "x://{a}/{a}" "x://{a}{b}" "x://{+path}" "x://{#a}" "x://{/a}" "x://{?q}"
               "x://{&q}" "x://{;q}" "x://{.a}" "x://{a*}" "x://{a:3}" "x://{a,b}" "x://{a b}" "x://{{a}}" nil 5 ""]]
    (is (= :tools.agents.mcp.error/invalid-registration (built bad)) (pr-str bad)))
  (doseq [good ["x://{id}" "x://{a}/{b}" "x://{user_id}.{ext}" "x://{user-id}" "x://{a.b}" "x://fixed"]]
    (is (= :built (built good)) good)))

(deftest a-handler-never-sees-a-path-out-of-its-directory
  (let [seen (atom [])
        srv (server/server {:name "s" :resource-templates [{:name "docs" :uri-template "file:///docs/{name}"
                                                            :handler (fn [_ _ vars] (swap! seen conj vars) "text")}]})
        ask (fn [uri] (:response (server/handle srv (mcp/request 1 "resources/read" {"uri" uri "_meta" (mcp/request-meta {})}))))]
    (doseq [uri ["file:///docs/../../etc/passwd" "file:///docs/%2e%2e" "file:///docs/.."]]
      (is (= -32602 (get-in (ask uri) ["error" "code"]))))
    (is (= "text" (get-in (ask "file:///docs/a.txt") ["result" "contents" 0 "text"])))
    (is (= [{"name" "a.txt"}] @seen))))
