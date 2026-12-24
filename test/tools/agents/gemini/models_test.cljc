(ns tools.agents.gemini.models-test
  "tools.agents.gemini models-list / models-list-all / models-get against the
   shared mock server — identical assertions on both runtimes."
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [tools.agents.gemini :as g]
            [tools.agents.test-support :refer [start-server!]]))

(defn- model-json [name]
  (str "{\"name\":\"" name "\",\"displayName\":\"" name "\",\"inputTokenLimit\":1048576,"
       "\"supportedGenerationMethods\":[\"generateContent\",\"countTokens\"]}"))

(defn- page-json [names token]
  (str "{\"models\":[" (str/join "," (map model-json names)) "]"
       (when token (str ",\"nextPageToken\":\"" token "\"")) "}"))

;; Route /v1beta: the JDK server prefix-matches, so both models/ and
;; tunedModels/ reach the handler.
(defn- with-mock [handler f]
  (let [captured (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1beta" (fn [req] (swap! captured conj req) (handler req)))]
    (try
      (f (g/client {:api-key "test-key" :base-url (str "http://127.0.0.1:" port) :max-retries 0}) captured)
      (finally (stop!)))))

(defn- query-map [q]
  (into {} (for [kv (when q (str/split q #"&"))] (vec (str/split kv #"=" 2)))))

(defn- ex-of [thunk] (try (thunk) nil (catch Exception e e)))

(deftest list-one-page-verbatim-with-query
  (with-mock
    (fn [_] {:status 200 :body (page-json ["models/gemini-2.5-flash" "models/gemini-2.5-pro"] "tok-2")})
    (fn [client captured]
      (let [page (g/models-list client {"pageSize" 2})]
        (is (= ["models/gemini-2.5-flash" "models/gemini-2.5-pro"] (map #(get % "name") (get page "models"))))
        (is (= "tok-2" (get page "nextPageToken"))))
      (g/models-list client)
      (let [[r1 r2] @captured]
        (is (= "GET" (:method r1)))
        (is (= "/v1beta/models" (:path r1)))
        (is (= {"pageSize" "2"} (query-map (:query r1))))
        (is (= "" (:body r1)))
        (is (= "test-key" (get-in r1 [:headers "x-goog-api-key"])))
        (is (nil? (:query r2)) "no params -> no query string")))))

(deftest list-all-walks-page-tokens-lazily
  (let [pages {nil ["models/a" "models/b"] "t2" ["models/c" "models/d"] "t3" ["models/e"]}
        next  {nil "t2" "t2" "t3" "t3" ""}]
    (with-mock
      (fn [req]
        (let [tok (get (query-map (:query req)) "pageToken")]
          {:status 200 :body (page-json (get pages tok) (get next tok))}))
      (fn [client captured]
        (let [s (g/models-list-all client {"pageSize" 2})]
          (is (empty? @captured) "nothing fetched until realized")
          (is (= ["models/a" "models/b"] (map #(get % "name") (take 2 s))))
          (is (= 1 (count @captured)))
          (is (= ["models/a" "models/b" "models/c" "models/d" "models/e"] (map #(get % "name") s)))
          (is (= [{"pageSize" "2"} {"pageSize" "2" "pageToken" "t2"} {"pageSize" "2" "pageToken" "t3"}]
                 (map (comp query-map :query) @captured))
              "an empty nextPageToken ends paging"))))))

(deftest list-all-stops-without-token
  (with-mock
    (fn [_] {:status 200 :body (page-json ["models/only"] nil)})
    (fn [client captured]
      (is (= ["models/only"] (map #(get % "name") (g/models-list-all client))))
      (is (= 1 (count @captured))))))

(deftest get-prefixes-bare-ids-and-encodes-the-rest
  (with-mock
    (fn [_] {:status 200 :body (model-json "models/gemini-2.5-flash")})
    (fn [client captured]
      (is (= "models/gemini-2.5-flash" (get (g/models-get client "gemini-2.5-flash") "name")))
      (g/models-get client "models/gemini-2.5-flash")
      (g/models-get client "tunedModels/my-tuned")
      (g/models-get client "a/b#c d")
      (let [[r1 r2 r3 r4] @captured]
        (is (= ["GET" "/v1beta/models/gemini-2.5-flash"] [(:method r1) (:path r1)]))
        (is (= "/v1beta/models/gemini-2.5-flash" (:path r2)))
        (is (= "/v1beta/tunedModels/my-tuned" (:path r3)))
        ;; httpkit reports the raw path, the JDK server the decoded one
        (is (contains? #{"/v1beta/models/a/b%23c%20d" "/v1beta/models/a/b#c d"} (:path r4)))
        (is (nil? (:query r4)))))))

(deftest get-404-is-typed-and-empty-model-throws-before-io
  (with-mock
    (fn [_] {:status 404 :body "{\"error\":{\"code\":404,\"message\":\"models/nope is not found\",\"status\":\"NOT_FOUND\"}}"})
    (fn [client captured]
      (let [e (ex-of #(g/models-get client "nope"))]
        (is (= :tools.agents.gemini/not-found-error (:type (ex-data e))))
        (is (= 404 (:status (ex-data e))))
        (is (= 0 (:retries-taken (ex-data e))))
        (is (str/includes? (:body (ex-data e)) "NOT_FOUND"))
        (is (str/starts-with? (ex-message e) "tools.agents.gemini/models-get: HTTP 404")))
      (reset! captured [])
      (doseq [m ["" nil 42 "models/" "tunedModels/" "a//b" "a/./b" "a/"]]
        (let [e (ex-of #(g/models-get client m))]
          (is (= :tools.agents.gemini/invalid-request (:type (ex-data e))))
          (is (str/starts-with? (ex-message e) "tools.agents.gemini/models-get: "))))
      (is (empty? @captured)))))
