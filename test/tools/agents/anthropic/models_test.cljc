(ns tools.agents.anthropic.models-test
  "tools.agents.anthropic models-list / models-list-all / models-retrieve
   against the shared mock server — identical assertions on both runtimes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.test-support :refer [start-server!]]))

(defn- model-json [id]
  (str "{\"type\":\"model\",\"id\":\"" id "\",\"display_name\":\"" id "\","
       "\"created_at\":\"2025-02-19T00:00:00Z\"}"))

(defn- page-json [ids has-more]
  (str "{\"data\":[" (str/join "," (map model-json ids)) "],\"has_more\":" has-more ","
       "\"first_id\":" (if (seq ids) (str "\"" (first ids) "\"") "null") ","
       "\"last_id\":" (if (seq ids) (str "\"" (last ids) "\"") "null") "}"))

(defn- with-mock [handler f]
  (let [captured (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1/models" (fn [req] (swap! captured conj req) (handler req)))]
    (try
      (f (a/client {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0}) captured)
      (finally (stop!)))))

(defn- query-map [q]
  (into {} (for [kv (when q (str/split q #"&"))] (vec (str/split kv #"=" 2)))))

(defn- ex-of [thunk] (try (thunk) nil (catch Exception e e)))

(deftest list-one-page-verbatim-with-query
  (with-mock
    (fn [_] {:status 200 :headers {"request-id" "req_m1"} :body (page-json ["claude-opus-4-1" "claude-sonnet-4-5"] "true")})
    (fn [client captured]
      (let [page (a/models-list client {"limit" 2 "after_id" "m0"})]
        (is (= ["claude-opus-4-1" "claude-sonnet-4-5"] (map #(get % "id") (get page "data"))))
        (is (= "model" (get-in page ["data" 0 "type"])))
        (is (true? (get page "has_more")))
        (is (= "claude-sonnet-4-5" (get page "last_id")))
        (is (= "req_m1" (a/request-id page))))
      (a/models-list client)
      (let [[r1 r2] @captured]
        (is (= "GET" (:method r1)))
        (is (= "/v1/models" (:path r1)))
        (is (= {"limit" "2" "after_id" "m0"} (query-map (:query r1))))
        (is (= "" (:body r1)))
        (is (= "test-key" (get-in r1 [:headers "x-api-key"])))
        (is (= "2023-06-01" (get-in r1 [:headers "anthropic-version"])))
        (is (nil? (:query r2)) "no params -> no query string")))))

(deftest list-all-walks-pages-lazily
  (let [pages {nil ["m1" "m2"] "m2" ["m3" "m4"] "m4" ["m5"]}]
    (with-mock
      (fn [req]
        (let [after (get (query-map (:query req)) "after_id")]
          {:status 200 :body (page-json (get pages after) (if (= after "m4") "false" "true"))}))
      (fn [client captured]
        (let [s (a/models-list-all client {"limit" 2})]
          (is (empty? @captured) "nothing fetched until realized")
          (is (= ["m1" "m2"] (map #(get % "id") (take 2 s))))
          (is (= 1 (count @captured)))
          (is (= ["m1" "m2" "m3" "m4" "m5"] (map #(get % "id") s)))
          (is (= [{"limit" "2"} {"limit" "2" "after_id" "m2"} {"limit" "2" "after_id" "m4"}]
                 (map (comp query-map :query) @captured))))))))

(deftest list-all-backward-and-empty-page
  (testing "before_id pages backward via first_id"
    (with-mock
      (fn [req]
        {:status 200 :body (if (= "m9" (get (query-map (:query req)) "before_id"))
                             (page-json ["m8"] "true")
                             (page-json ["m7"] "false"))})
      (fn [client captured]
        (is (= ["m8" "m7"] (map #(get % "id") (a/models-list-all client {"before_id" "m9"}))))
        (is (= [{"before_id" "m9"} {"before_id" "m8"}] (map (comp query-map :query) @captured))))))
  (testing "an empty page ends the seq even when has_more is true"
    (with-mock
      (fn [_] {:status 200 :body (page-json [] "true")})
      (fn [client captured]
        (is (= [] (vec (a/models-list-all client))))
        (is (= 1 (count @captured)))))))

(deftest retrieve-gets-model-by-encoded-id
  (with-mock
    (fn [_] {:status 200 :body (model-json "claude-sonnet-4-5-20250929")})
    (fn [client captured]
      (is (= "claude-sonnet-4-5-20250929" (get (a/models-retrieve client "claude-sonnet-4-5") "id")))
      (a/models-retrieve client "a/b?c d")
      (let [[r1 r2] @captured]
        (is (= "GET" (:method r1)))
        (is (= "/v1/models/claude-sonnet-4-5" (:path r1)))
        ;; httpkit reports the raw path, the JDK server the decoded one
        (is (contains? #{"/v1/models/a%2Fb%3Fc%20d" "/v1/models/a/b?c d"} (:path r2)))
        (is (nil? (:query r2)) "a ? in the id never starts a query string")))))

(deftest retrieve-404-is-typed-and-empty-id-throws-before-io
  (with-mock
    (fn [_] {:status 404 :body "{\"type\":\"error\",\"error\":{\"type\":\"not_found_error\",\"message\":\"model: nope\"}}"})
    (fn [client captured]
      (let [e (ex-of #(a/models-retrieve client "nope"))]
        (is (= :tools.agents.anthropic.error/not-found (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (str/includes? (:body (ex-data e)) "not_found_error"))
        (is (= "tools.agents.anthropic/models-retrieve: HTTP 404 model: nope" (ex-message e))))
      (reset! captured [])
      (doseq [id ["" nil 42]]
        (let [e (ex-of #(a/models-retrieve client id))]
          (is (= :tools.agents.anthropic.error/invalid-argument (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "tools.agents.anthropic/models-retrieve: "))))
      (is (empty? @captured)))))
