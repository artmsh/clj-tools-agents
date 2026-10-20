(ns tools.agents.openai.decisions-test
  "tools.agents.openai decisions-create and the answer / choice /
   probabilities accessors against the shared mock server (base-url carries
   /v1) — identical assertions on both runtimes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.openai :as oai]
            [tools.agents.test-support :refer [start-server!]]))

(defn- recording-server [handler]
  (let [captured (atom [])
        srv      (start-server! 0 "/v1/decisions" (fn [req] (swap! captured conj req) (handler req)))]
    (assoc srv :captured captured)))

(defn- client [port] (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 0}))

(defn- decide
  "decisions-create against a server answering response-json; returns the
   decoded response, the captured request and its decoded body."
  [response-json request]
  (let [{:keys [port stop! captured]} (recording-server (fn [_] {:status 200 :body response-json}))]
    (try
      (let [resp (oai/decisions-create (client port) request)
            req  (first @captured)]
        {:resp resp :req req :sent (oai/read-json (:body req))})
      (finally (stop!)))))

(def ^:private usage
  (str "\"usage\":{\"input_tokens\":42,\"input_tokens_details\":{\"cached_tokens\":0,\"cache_write_tokens\":0},"
       "\"output_tokens\":0,\"output_tokens_details\":{\"reasoning_tokens\":0},\"total_tokens\":42}"))

(deftest predicate-posts-to-decisions-and-answers-by-name
  (let [request {"model" "gpt-6-luna"
                 "input" "The package arrived with a broken screen."
                 "questions" [{"type" "predicate" "name" "damaged"
                               "instructions" "Does the customer report a damaged item?"}]}
        {:keys [resp req sent]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":[{\"type\":\"predicate\",\"name\":\"damaged\","
                     "\"probability\":0.95}]," usage "}")
                request)]
    (is (= ["POST" "/v1/decisions"] [(:method req) (:path req)]))
    (is (= "Bearer k" (get-in req [:headers "authorization"])))
    (is (= request sent) "request passes through verbatim")
    (is (= 42 (get-in resp ["usage" "total_tokens"])))
    (is (= {"type" "predicate" "name" "damaged" "probability" 0.95} (oai/answer resp "damaged")))
    (is (= (oai/answer resp "damaged") (oai/answer resp :damaged) (oai/answer resp 0)))
    (is (nil? (oai/choice resp "damaged")))
    (is (nil? (oai/probabilities resp "damaged")) "a predicate's probability already is p(true)")))

(deftest choice-answer-and-probabilities-map
  (let [{:keys [resp sent]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":[{\"type\":\"choice\",\"name\":\"department\","
                     "\"choice\":\"billing\",\"probabilities\":[{\"value\":\"billing\",\"probability\":0.95},"
                     "{\"value\":\"technical\",\"probability\":0.02},{\"value\":\"shipping\",\"probability\":0.01},"
                     "{\"value\":\"other\",\"probability\":0.02}],\"confidence\":0.93}]," usage "}")
                {"model" "gpt-6-luna" "input" "I was charged twice for my order."
                 "questions" [{"type" "choice" "name" "department"
                               "instructions" "Which department should handle this complaint?"
                               "choices" [{"value" "billing" "description" "Payments, invoices, and refunds."}
                                          {"value" "technical" "description" "Problems using the product."}
                                          {"value" "shipping" "description" "Delivery and tracking."}
                                          {"value" "other" "description" "Requests outside these categories."}]}]})]
    (is (= 4 (count (get-in sent ["questions" 0 "choices"]))))
    (is (= "billing" (oai/choice resp "department") (oai/choice resp :department)))
    (is (= {"billing" 0.95 "technical" 0.02 "shipping" 0.01 "other" 0.02} (oai/probabilities resp "department")))
    (is (= 0.93 (get (oai/answer resp "department") "confidence")))))

(deftest boolean-choice-values-stay-booleans
  (let [{:keys [resp]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":[{\"type\":\"choice\",\"name\":\"ok\",\"choice\":false,"
                     "\"probabilities\":[{\"value\":true,\"probability\":0.3},{\"value\":false,\"probability\":0.6},"
                     "{\"value\":\"true\",\"probability\":0.1}],\"confidence\":0.5}]}")
                {"model" "gpt-6-luna" "input" "x"
                 "questions" [{"type" "choice" "name" "ok" "instructions" "?"
                               "choices" [{"value" true} {"value" false} {"value" "true"}]}]})]
    (is (false? (oai/choice resp "ok")) "false is an answer, not absence")
    (is (= {true 0.3 false 0.6 "true" 0.1} (oai/probabilities resp "ok")) "\"true\" and true stay distinct")))

(deftest score-answer-keys-levels-as-strings
  (let [{:keys [resp]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":[{\"type\":\"score\",\"name\":\"severity\",\"score\":1.1,"
                     "\"probabilities\":[{\"value\":0,\"label\":\"Cosmetic\",\"probability\":0.1},"
                     "{\"value\":1,\"label\":\"Workaround available\",\"probability\":0.7},"
                     "{\"value\":2,\"label\":\"Fully blocked\",\"probability\":0.2}],"
                     "\"confidence\":0.55}]," usage "}")
                {"model" "gpt-6-luna" "input" "CSV exports keep failing for one teammate."
                 "questions" [{"type" "score" "name" "severity" "instructions" "How severe is this issue?"
                               "levels" [{"label" "Cosmetic"} {"label" "Workaround available"}
                                         {"label" "Fully blocked"}]}]})]
    (is (= 1.1 (get (oai/answer resp "severity") "score")))
    (is (nil? (oai/choice resp "severity")))
    (is (= {"0" 0.1 "1" 0.7 "2" 0.2} (oai/probabilities resp "severity")) "TypeSafe's score-key shape")
    (is (= ["Cosmetic" "Workaround available" "Fully blocked"]
           (map #(get % "label") (get (oai/answer resp "severity") "probabilities")))
        "labels stay on the raw answer")))

(deftest refusal-is-data-not-a-throw
  (let [{:keys [resp]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":["
                     "{\"type\":\"refusal\",\"name\":\"department\"},"
                     "{\"type\":\"predicate\",\"name\":\"damaged\",\"probability\":0.1}]," usage "}")
                {"model" "gpt-6-luna" "input" "x"
                 "questions" [{"type" "choice" "name" "department" "instructions" "?"
                               "choices" [{"value" "a"} {"value" "b"}]}
                              {"type" "predicate" "name" "damaged" "instructions" "?"}]})]
    (is (= {"type" "refusal" "name" "department"} (oai/answer resp "department")))
    (is (nil? (oai/choice resp "department")))
    (is (nil? (oai/probabilities resp "department")))
    (is (= 0.1 (get (oai/answer resp "damaged") "probability")) "other questions still answered")))

(deftest image-input-data-url-passes-through
  (let [data-url (str "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8/5+hHgAH"
                      "ggJ/PchI7wAAAABJRU5ErkJggg==")
        request  {"model" "gpt-6-luna"
                  "input" [{"role" "user"
                            "content" [{"type" "input_text" "text" "Inspect the product in this photo."}
                                       {"type" "input_image" "image_url" data-url}]}]
                  "questions" [{"type" "predicate" "name" "visible_damage" "instructions" "Visible damage?"}]}
        {:keys [resp req sent]}
        (decide (str "{\"model\":\"gpt-6-luna\",\"answers\":[{\"type\":\"predicate\",\"name\":\"visible_damage\","
                     "\"probability\":0.92}]}")
                request)]
    (is (= data-url (get-in sent ["input" 0 "content" 1 "image_url"])))
    (is (str/includes? (:body req) data-url) "sent byte-for-byte, the data URL not escaped")
    (is (= 0.92 (get (oai/answer resp :visible_damage) "probability")))))

(deftest accessors-never-throw-on-bad-shapes
  (let [unnamed {"answers" [{"type" "predicate" "name" nil "probability" 0.4}
                            "junk"
                            {"type" "choice" "name" "c" "choice" 7 "probabilities" "nope"}]}]
    (testing "a nil question never matches an unnamed answer"
      (is (nil? (oai/answer unnamed nil))))
    (testing "an unnamed answer is reachable by index"
      (is (= 0.4 (get (oai/answer unnamed 0) "probability")))
      (is (nil? (oai/answer unnamed 1)) "non-map entry")
      (is (nil? (oai/answer unnamed 9)))
      (is (nil? (oai/answer unnamed -1))))
    (testing "wrong-typed fields"
      (is (nil? (oai/choice unnamed "c")))
      (is (nil? (oai/probabilities unnamed "c"))))
    (doseq [r [nil {} {"answers" nil} {"answers" {"x" {}}} "str" []]
            q ["x" :x 0 nil 1.5 {}]]
      (is (nil? (oai/answer r q)))
      (is (nil? (oai/choice r q)))
      (is (nil? (oai/probabilities r q))))))

(deftest non-2xx-is-typed-with-headers-and-request-id
  (let [{:keys [port stop!]}
        (recording-server (fn [_] {:status 400
                                   :headers {"x-request-id" "req_dec_1" "content-type" "application/json"}
                                   :body (str "{\"error\":{\"message\":\"Unsupported model\","
                                              "\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}")}))]
    (try
      (let [e    (try (oai/decisions-create (client port) {"model" "gpt-4o" "input" "x" "questions" []}) nil
                      (catch Exception e e))
            data (ex-data e)]
        (is (= :tools.agents.openai/bad-request-error (:type data)))
        (is (= 400 (:status data)))
        (is (= "req_dec_1" (:request-id data)))
        (is (= "req_dec_1" (get (:headers data) "x-request-id")))
        (is (str/includes? (:body data) "model_not_found"))
        (is (= "tools.agents.openai/decisions-create: HTTP 400 Unsupported model" (ex-message e))))
      (finally (stop!)))))
