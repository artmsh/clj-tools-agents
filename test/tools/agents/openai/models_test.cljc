(ns tools.agents.openai.models-test
  "tools.agents.openai models-list / models-retrieve / models-delete against
   the shared mock server (base-url carries /v1) — identical assertions on
   both runtimes."
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [tools.agents.openai :as oai]
            [tools.agents.test-support :refer [start-server!]]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

(defn- recording-server [route handler]
  (let [captured (atom [])
        srv      (start-server! 0 route (fn [req] (swap! captured conj req) (handler req)))]
    (assoc srv :captured captured)))

(defn- client [base-url] (oai/client {:api-key "k" :base-url base-url :max-retries 0}))

(def ^:private ft-model "ft:gpt-4o-mini-2024-07-18:org:custom:abc123")

(def ^:private list-json
  (str "{\"object\":\"list\",\"data\":["
       "{\"id\":\"gpt-4o\",\"object\":\"model\",\"created\":1,\"owned_by\":\"openai\"},"
       "{\"id\":\"o3\",\"object\":\"model\",\"created\":2,\"owned_by\":\"openai\"}]}"))

(deftest list-is-one-unpaged-get-under-base-url
  ;; base-url carries /v1; a router base with a longer prefix or a trailing
  ;; slash must still land on {prefix}/models.
  (doseq [[prefix trailing] [["/v1" ""] ["/v1" "/"] ["/openai/v1" ""]]]
    (let [{:keys [port stop! captured]} (recording-server prefix (fn [_] {:status 200 :body list-json}))]
      (try
        (let [resp (oai/models-list (client (str "http://127.0.0.1:" port prefix trailing)))
              req  (first @captured)]
          (is (= "list" (get resp "object")))
          (is (= ["gpt-4o" "o3"] (map #(get % "id") (get resp "data"))))
          (is (= 1 (count @captured)))
          (is (= ["GET" (str prefix "/models") nil] [(:method req) (:path req) (:query req)]) prefix)
          (is (= "" (:body req)))
          (is (= "Bearer k" (get-in req [:headers "authorization"]))))
        (finally (stop!))))))

(deftest retrieve-and-delete-keep-colons-and-encode-unsafe-chars
  (let [{:keys [port stop! captured]}
        (recording-server "/v1/models"
                          (fn [req]
                            {:status 200
                             :body (if (= "DELETE" (:method req))
                                     (str "{\"id\":\"" ft-model "\",\"object\":\"model\",\"deleted\":true}")
                                     "{\"id\":\"gpt-4o\",\"object\":\"model\",\"created\":1,\"owned_by\":\"openai\"}")}))]
    (try
      (let [c (client (str "http://127.0.0.1:" port "/v1"))]
        (is (= "gpt-4o" (get (oai/models-retrieve c "gpt-4o") "id")))
        (is (= {"id" ft-model "object" "model" "deleted" true} (oai/models-delete c ft-model)))
        (oai/models-retrieve c "a/b?c d")
        (let [[r1 r2 r3] @captured]
          (is (= ["GET" "/v1/models/gpt-4o"] [(:method r1) (:path r1)]))
          (is (= ["DELETE" (str "/v1/models/" ft-model)] [(:method r2) (:path r2)]))
          ;; httpkit reports the raw path, the JDK server the decoded one
          (is (contains? #{"/v1/models/a%2Fb%3Fc%20d" "/v1/models/a/b?c d"} (:path r3)))
          (is (nil? (:query r3)))))
      (finally (stop!)))))

(deftest retrieve-and-delete-404-are-typed
  (let [{:keys [port stop!]}
        (recording-server "/v1/models"
                          (fn [_] {:status 404
                                   :body (str "{\"error\":{\"message\":\"The model 'nope' does not exist\","
                                              "\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}")}))]
    (try
      (let [c (client (str "http://127.0.0.1:" port "/v1"))]
        (doseq [[fname f] [["models-retrieve" #(oai/models-retrieve c "nope")]
                           ["models-delete" #(oai/models-delete c "nope")]]]
          (let [e (thrown f)]
            (is (= :tools.agents.openai/not-found-error (:type (ex-data e))) fname)
            (is (= 404 (:status (ex-data e))))
            (is (str/includes? (:body (ex-data e)) "model_not_found"))
            (is (= (str "tools.agents.openai/" fname ": HTTP 404 The model 'nope' does not exist") (ex-message e))))))
      (finally (stop!)))))

(deftest empty-model-is-invalid-request-before-io
  (let [c (client "http://127.0.0.1:1/v1")]
    (doseq [[fname f] [["models-retrieve" oai/models-retrieve] ["models-delete" oai/models-delete]]
            id [nil ""]]
      (let [e (thrown #(f c id))]
        (is (= :tools.agents.openai/invalid-request (:type (ex-data e))) fname)
        (is (str/starts-with? (ex-message e) (str "tools.agents.openai/" fname ": expected a non-empty model")))))))
