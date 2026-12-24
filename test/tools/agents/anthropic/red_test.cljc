(ns tools.agents.anthropic.red-test
  "RED until ruled on: laws of the Anthropic client that do not hold yet, one
   test per defect. Not to be merged as it is."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.support :refer [ch json-reply]]
            [tools.agents.anthropic.visualize :as viz]
            [tools.agents.simulation :as sim :refer [pick]]))

(defn- client-of [http]
  (a/client {:api-key "k" :base-url "https://x.example" :max-retries 0 :http http}))

(deftest a-retry-after-in-java-spelling-is-ignored
  (doseq [text ["5d" "1f" "0x1p3" "Infinity" "+Infinity"]]
    (is (nil? (#'a/parse-retry-after {"retry-after" text})) text)))

(deftest beta-flags-in-a-vector-are-joined
  (let [seen (atom nil)]
    (a/request! (client-of (fn [req] (reset! seen (:headers req)) (json-reply {}))) "caller"
                {:method :get :path "/v1/x" :headers {"anthropic-beta" ["b1" "b2"]}})
    (is (= "b1,b2" (get @seen "anthropic-beta")))))

(deftest a-name-with-a-line-end-keeps-the-box-whole
  (sim/check! "anthropic, renderer, any text"
              {:gen     (sim/mixed (fn [r] (let [t #(pick r ["a" "a\nb" (str "a" (ch 27) "b") "c"])]
                                             {"role" (t) "model" (t) "stop_reason" (t)
                                              "content" [{"type" "tool_use" "id" (t) "name" (t)} {"type" "text" "text" (t)} {"type" (t)}]})))
               :check   (fn [response]
                          (let [lines (str/split (viz/render-message (viz/parse-response response) {:color? false}) #"\n" -1)]
                            (when-not (apply = (map count lines)) {:class :width :detail lines})))
               :smaller sim/smaller
               :n       100}))

(defn- on-new-thread "What f returns or throws on a Thread with the default stack." [f]
  (let [result (promise)]
    (.start (Thread. (fn [] (deliver result (try (f) (catch Throwable e (class e)))))))
    (deref result 20000 :no-end)))

(deftest what-json-reads-every-function-takes
  (let [deep   (reduce (fn [v _] {"a" v}) 1 (range 990))
        nested (reduce (fn [v _] [v]) 1 (range 990))
        client (client-of (fn [_] (json-reply deep)))]
    (is (map? (on-new-thread #(ma/vaults-retrieve client "vlt_1"))) "a response of 990 levels")
    (is (map? (on-new-thread #(ma/vaults-create (client-of (fn [_] (json-reply {}))) deep))) "a request of 990 levels")
    (doseq [v [deep nested]]
      (is (string? (on-new-thread #(viz/render-message (viz/parse-response {"content" [{"type" "tool_use" "input" {"a" v}}]}) {:color? false})))
          "a tool input of 991 levels"))))
