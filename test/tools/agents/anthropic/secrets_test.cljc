(ns tools.agents.anthropic.secrets-test
  "No credential reaches an exception, a cause, or a host it was not meant
   for. The transport is an injected :http fn, so nothing here opens a
   socket."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.token :as token]))

(defn- ch [n] (str (char n)))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

(defn- err-type [e] (:type (ex-data e)))

(defn- everything
  "All the text an exception and its causes would show."
  [e]
  (str/join "\n" (for [e (take-while some? (iterate ex-cause e))]
                   (str e " " (pr-str (ex-data e))))))

(defn- leaks? [e secret] (str/includes? (everything e) secret))

(defn- recorder
  "[http-fn requests]: http-fn records every request and answers like the
   JDK's client: a header value it cannot build is an exception quoting it."
  [respond]
  (let [requests (atom [])]
    [(fn [req]
       (doseq [v (vals (:headers req)) :when (some #(< (int %) 32) (str v))]
         (throw (IllegalArgumentException. (str "invalid header value: \"" v "\""))))
       (swap! requests conj req)
       (respond req))
     requests]))

(def ^:private message-json "{\"id\":\"msg_1\",\"type\":\"message\",\"content\":[]}")

(defn- ok [_] {:status 200 :headers {} :body message-json})

(defn- source [& tokens]
  (let [left (atom tokens)]
    (reify token/TokenSource
      (-token [_] (let [t (first @left)] (when (next @left) (swap! left next)) t))
      (-invalidate [_ _] false))))

(def ^:private operations
  {"messages-create" #(a/messages-create % {"model" "m"})
   "messages-stream" #(a/messages-stream % {"model" "m"})
   "count-tokens"    #(a/count-tokens % {"model" "m"})
   "request!"        #(a/request! % "t" {:method :get :path "/v1/x"})
   "agents"          #(ma/sessions-retrieve % "sesn_1")})

;; ---------------------------------------------------------------------------
;; A credential that cannot be a header value
;; ---------------------------------------------------------------------------

(deftest unusable-credential-is-refused-before-any-request
  (doseq [[op call]  operations
          bad        ["TOPSECRET\n" "TOPSECRET\r\nx: y" (str "TOPSECRET" (ch 0)) (str (ch 1) "TOPSECRET")]
          [kind opt] {"api key" {:api-key bad} "auth token" {:auth-token bad}
                      "source" {:credential-source (source bad)}}]
    (testing (str op ", " kind)
      (let [[http requests] (recorder ok)
            slept (atom 0)
            e     (binding [a/*sleep-fn* (fn [_] (swap! slept inc))]
                    (thrown #(call (a/client (merge {:http http :base-url "https://x.example"} opt)))))]
        (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
        (is (not (leaks? e "TOPSECRET")))
        (is (= [0 []] [@slept @requests]) "neither sent nor retried")))))

(deftest credential-set-on-a-built-client-is-checked-too
  (let [[http requests] (recorder ok)
        client (a/client {:api-key "good" :http http :base-url "https://x.example"})
        e      (thrown #(a/messages-create (assoc client :api-key "TOPSECRET\n") {}))]
    (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
    (is (not (leaks? e "TOPSECRET")))
    (is (= [] @requests))))

(deftest source-without-a-usable-token-sends-nothing
  (doseq [[op call] operations
          bad       [nil "" "  " 5 {:token "TOPSECRET"}]]
    (testing (str op " " (pr-str bad))
      (let [[http requests] (recorder ok)
            e (thrown #(call (a/client {:credential-source (source bad) :http http :base-url "https://x.example"})))]
        (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
        (is (not (leaks? e "TOPSECRET")))
        (is (= [] @requests))))))

(deftest source-token-is-checked-at-every-attempt
  (let [[http requests] (recorder (constantly {:status 500 :headers {} :body "{}"}))
        e (binding [a/*sleep-fn* (fn [_])]
            (thrown #(a/messages-create (a/client {:credential-source (source "good" "TOPSECRET\n") :http http
                                                   :base-url "https://x.example"})
                                        {})))]
    (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)))
    (is (not (leaks? e "TOPSECRET")))
    (is (= 1 (count @requests)))))

(deftest environment-credentials-are-checked-when-resolved
  (doseq [k ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN"]]
    (let [e (thrown #(a/resolve-credentials {} {k "TOPSECRET\n"}))]
      (is (= :tools.agents.anthropic.error/invalid-credentials (err-type e)) k)
      (is (not (leaks? e "TOPSECRET"))))))

(deftest blank-credentials
  (testing "an explicit one is refused, also next to a good one"
    (doseq [opts [{:api-key ""} {:api-key "  "} {:auth-token ""} {:api-key "" :auth-token "t"} {:api-key "k" :auth-token ""}]]
      (is (= :tools.agents.anthropic.error/invalid-credentials
             (err-type (thrown #(a/resolve-credentials opts {"ANTHROPIC_API_KEY" "env"}))))
          (pr-str opts))))
  (testing "in the environment it is unset"
    (is (= {:auth-token "t"} (a/resolve-credentials {} {"ANTHROPIC_API_KEY" " " "ANTHROPIC_AUTH_TOKEN" "t"})))
    (is (= :tools.agents.anthropic.error/missing-credentials
           (err-type (thrown #(a/resolve-credentials {} {"ANTHROPIC_API_KEY" "" "ANTHROPIC_AUTH_TOKEN" " "})))))))
