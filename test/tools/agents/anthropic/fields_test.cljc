(ns tools.agents.anthropic.fields-test
  "Keyword fields of the vault, agent and session resources: what cannot be
   converted there and back is refused in a request and left alone in an
   answer. Injected :http fn."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.support :refer [err-type json-reply leaks? recorder thrown]]))

(defn- client-with [reply]
  (let [[http requests] (recorder (constantly (json-reply reply)))]
    [(a/client {:api-key "k" :http http :base-url "https://x.example"}) requests]))

(def ^:private ambiguous
  [{:display-name "VALUESECRET" "display_name" "b"}
   {:display-name "VALUESECRET" :display_name "b"}
   {:display_name "VALUESECRET" "display_name" "b"}
   {'auth_type "VALUESECRET" :auth-type "b"}
   {:foo/bar-baz "VALUESECRET"}
   {'foo/bar "VALUESECRET"}
   {"tools" [{"name" "t" :display-name "VALUESECRET" "display_name" "b"}]}
   {:auth {:foo/token "VALUESECRET"}}])

(deftest field-that-cannot-be-told-apart-is-refused
  (let [[client requests] (client-with {})]
    (doseq [body      ambiguous
            [op call] {"vaults-create" #(ma/vaults-create client body)
                       "vaults-credentials-update" #(ma/vaults-credentials-update client "v" "c" body)
                       "agents-create" #(ma/agents-create client body)
                       "sessions-create" #(ma/sessions-create client body)}]
      (testing (str op " " (pr-str body))
        (let [e (thrown call)]
          (is (= :tools.agents.anthropic.error/invalid-argument (err-type e)))
          (is (not (leaks? e "VALUESECRET"))))))
    (doseq [query (take 6 ambiguous)
            call  [#(ma/vaults-list client query) #(ma/vaults-list client {} {:query query}) #(ma/agents-list client query)
                   #(doall (ma/vaults-list-all client query)) #(doall (ma/sessions-list-all client query))]]
      (is (= :tools.agents.anthropic.error/invalid-argument (err-type (thrown call))) (pr-str query)))
    (is (= [] @requests))))

(deftest opaque-payloads-and-overrides-are-not-ambiguous
  (let [[client requests] (client-with {})
        opaque {:foo-bar 1 "a_b" 2 "a-b" 3}]
    (ma/vaults-create client {:display-name "d" :metadata opaque "input_schema" opaque "literal-key" 1})
    (ma/vaults-list client {:page "one" :limit 5} {:query {"page" "two"}})
    (is (= {"display_name" "d" "metadata" {"foo-bar" 1 "a_b" 2 "a-b" 3} "input_schema" {"foo-bar" 1 "a_b" 2 "a-b" 3}
            "literal-key" 1}
           (a/read-json (:body (first @requests)))))
    (is (= {"page" "two" "limit" 5} (:query (second @requests))) "opts override the parameters")))

(deftest answer-key-that-would-not-come-back-stays-a-string
  (let [wire {"a_b" 1 "a-b" 2 "x/y" 3 "k-1" 4 "" 5 "plain" {"in_ner" 6 "in-ner" 7} "_lead" 8 "list_of" [{"c-d" 9}]}
        [client requests] (client-with wire)
        vault (ma/vaults-retrieve client "v")]
    (is (= {:a-b 1 "a-b" 2 "x/y" 3 "k-1" 4 "" 5 :plain {:in-ner 6 "in-ner" 7} :-lead 8 :list-of [{"c-d" 9}]} vault))
    (ma/vaults-update client "v" vault)
    (is (= wire (a/read-json (:body (second @requests)))) "read, then written back")))

(deftest environments-and-events-convert-nothing ; ANT-72
  (let [body   {:display-name "d" :snake_case {:in-ner nil} "a_b" [1]}
        wire   {"display-name" "d" "snake_case" {"in-ner" nil} "a_b" [1]}
        answer {"id" "e" "created_at" "t" "nested" {"a_b" [{"c_d" 1}]}}]
    (doseq [[op call] {"environments-create" #(ma/environments-create % body) "environments-update" #(ma/environments-update % "e" body)
                       "sessions-events-send" #(ma/sessions-events-send % "s" body)}]
      (let [[client requests] (client-with answer)]
        (is (= answer (call client)) op)
        (is (= wire (a/read-json (:body (first @requests)))) op)))))

(deftest opaque-payloads-stay-literal-at-any-depth-in-an-answer ; ANT-73
  (let [opaque {"team-name" 1 "issue_id" {"repo_name" [{"a_b" {"metadata" {"x_y" 1}}}]} "metadata" {"p_q" 1}}
        wire   {"id" "a" "metadata" opaque "tools" [{"input_schema" opaque "output_schema" opaque "tool_name" "t"}]}
        [client requests] (client-with wire)]
    (doseq [[op call] {"agents-retrieve" #(ma/agents-retrieve client "a") "sessions-retrieve" #(ma/sessions-retrieve client "a")
                       "vaults-retrieve" #(ma/vaults-retrieve client "a")}]
      (is (= {:id "a" :metadata opaque :tools [{:input-schema opaque :output-schema opaque :tool-name "t"}]} (call)) op))
    (ma/agents-create client (ma/agents-retrieve client "a"))
    (is (= wire (a/read-json (:body (last @requests)))) "and back")))
