(ns tools.agents.openai.client-options-test
  "What tools.agents.openai/client accepts, refuses, and reads from the
   environment. getenv is redefined, so the environment of this process does
   not matter."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.webhooks :as webhooks]
            [tools.agents.test-support :refer [recording-http]]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

(defn- text-of [e]
  (loop [e e acc ""]
    (if e (recur (ex-cause e) (str acc (ex-message e) (pr-str (ex-data e)) "\n")) acc)))

(defn- client-in [env opts]
  (with-redefs-fn {#'oai/getenv env} #(oai/client opts)))

(def ^:private from-env
  "Environment variable -> the client key it fills."
  {"OPENAI_API_KEY" :api-key "OPENAI_BASE_URL" :base-url "OPENAI_ORG_ID" :organization
   "OPENAI_PROJECT_ID" :project "OPENAI_WEBHOOK_SECRET" :webhook-secret})

(deftest every-variable-is-read-and-an-option-wins-over-it
  (let [env (into {} (map (fn [[v k]] [v (str "env-" (name k))])) from-env)
        c   (client-in env {})]
    (doseq [[_ k] from-env]
      (is (= (str "env-" (name k)) (get c k)) (str k)))
    (let [opts (into {} (map (fn [[_ k]] [k (str "opt-" (name k))])) from-env)]
      (is (= opts (select-keys (client-in env opts) (keys opts)))))))

(deftest a-refused-http-or-json-names-its-option
  (doseq [[k bads] {:http [nil "request!" {:method :get} :http] :json [nil {} {:write oai/write-json} "jsonista"]}
          bad      bads]
    (testing (str k " " (pr-str bad))
      (is (= {:type :tools.agents.openai/invalid-options :option k}
             (ex-data (thrown #(client-in (constantly nil) {:api-key "k" k bad}))))))))

(deftest a-blank-variable-is-unset
  (doseq [blank ["" "  " "\t"]]
    (testing (pr-str blank)
      (let [c (client-in (constantly blank) {:api-key "k"})]
        (is (= oai/default-base-url (:base-url c)))
        (is (= [] (filterv #(contains? c %) [:organization :project :webhook-secret]))))
      (is (= :tools.agents.openai/missing-credentials
             (:type (ex-data (thrown #(client-in (constantly blank) {}))))))
      (is (= :tools.agents.openai/missing-webhook-secret
             (:type (ex-data (thrown #(webhooks/resolve-webhook-secret {} (constantly blank))))))))))

(deftest a-base-url-that-cannot-be-used-is-refused-unseen
  (doseq [url ["" "  " 42 "http://user:pw-MARKER@127.0.0.1:1/v1" "https://pw-MARKER@api.openai.com/v1"]]
    (testing (pr-str url)
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
            built    (thrown #(client-in (constantly nil) {:api-key "k" :base-url url}))
            assoced  (thrown #(oai/responses-create
                               (assoc (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http}) :base-url url) {}))]
        (doseq [e [built assoced]]
          (is (= [:tools.agents.openai/invalid-options :base-url] ((juxt :type :option) (ex-data e))))
          (is (not (str/includes? (text-of e) "MARKER"))))
        (is (= [] @calls)))))
  (testing "from the environment too"
    (let [e (thrown #(client-in {"OPENAI_BASE_URL" "http://u:pw-MARKER@h/v1"} {:api-key "k"}))]
      (is (= :tools.agents.openai/invalid-options (:type (ex-data e))))
      (is (not (str/includes? (text-of e) "MARKER"))))))

(deftest an-organization-or-project-no-header-can-hold-is-refused-unseen
  (doseq [k [:organization :project]
          v ["org-MARKER\n" (str "org-MARKER" (char 0)) (str "org-MARKER" (char 0x20ac)) 42]]
    (testing (str k " " (pr-str v))
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
            opts {:api-key "k" :base-url "https://fake.example/v1" :http http}]
        (doseq [e [(thrown #(oai/client (assoc opts k v)))
                   (thrown #(oai/responses-create (assoc (oai/client opts) k v) {}))]]
          (is (= [:tools.agents.openai/invalid-options k] ((juxt :type :option) (ex-data e))))
          (is (not (str/includes? (text-of e) "MARKER"))))
        (is (= [] @calls))))))

(deftest a-webhook-secret-that-is-no-string-is-refused-unseen
  ;; Review C11, R83: here, and where the client is used after assoc.
  (doseq [v [(.getBytes "whsec-MARKER") 42 :whsec-MARKER ["whsec-MARKER"]]
          :let [client (client-in (constantly nil) {:api-key "k"})
                refused? (fn [k f]
                           (let [e (thrown f)]
                             (is (= [:tools.agents.openai/invalid-options k] ((juxt :type :option) (ex-data e))))
                             (is (not (str/includes? (text-of e) "MARKER")))))]]
    (testing (str (type v))
      (refused? :webhook-secret #(client-in (constantly "env") {:api-key "k" :webhook-secret v}))
      (refused? :webhook-secret #(webhooks/verify-signature "{}" {} {:client (assoc client :webhook-secret v)}))
      (refused? :webhook-secret #(webhooks/unwrap "{}" {} {:client (assoc client :webhook-secret v)}))
      (refused? :secret #(webhooks/verify-signature "{}" {} {:secret v}))
      (let [e (thrown #(webhooks/compute-signature "{}" "id" "1" v))]
        (is (= :tools.agents.openai/invalid-webhook-secret (:type (ex-data e))))
        (is (not (str/includes? (text-of e) "MARKER")))))))

(deftest a-credential-source-that-is-none-is-refused-after-assoc-too
  ;; R83.
  (doseq [v ["sk-MARKER" 42 {:token "sk-MARKER"}]]
    (testing (pr-str (type v))
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
            opts {:base-url "https://fake.example/v1" :http http}]
        (doseq [e [(thrown #(oai/client (assoc opts :credential-source v)))
                   (thrown #(oai/responses-create (assoc (oai/client (assoc opts :api-key "k")) :credential-source v) {}))]]
          (is (= :tools.agents.openai/invalid-credentials (:type (ex-data e))))
          (is (not (str/includes? (text-of e) "MARKER"))))
        (is (= [] @calls))))))

(deftest max-retries-no-loop-can-count-is-refused
  (doseq [n [##Inf ##-Inf ##NaN 1e30 100000000000000000000N]]
    (testing (pr-str n)
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
            opts {:api-key "k" :base-url "https://fake.example/v1" :http http}]
        (doseq [e [(thrown #(oai/client (assoc opts :max-retries n)))
                   (thrown #(oai/responses-create (assoc (oai/client opts) :max-retries n) {}))]]
          (is (= [:tools.agents.openai/invalid-options :max-retries] ((juxt :type :option) (ex-data e)))))
        (is (= [] @calls))))))

(deftest max-retries-keeps-its-documented-normalisation
  (doseq [[n want] [[-3 0] [2.7 2] [1/2 0] [3N 3] ["3" 2] [:x 2] [nil 2]]]
    (testing (pr-str n)
      (is (= want (:max-retries (oai/client {:api-key "k" :max-retries n}))))
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 503 :headers {} :body "{}"}))
            c (assoc (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http}) :max-retries n)]
        (with-redefs-fn {#'oai/sleep! (fn [_])} #(is (some? (thrown (fn [] (oai/responses-create c {}))))))
        (is (= (inc want) (count @calls)) "after assoc")))))
