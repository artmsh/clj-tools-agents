(ns tools.agents.anthropic.environment-test
  "Which credential and base URL a client ends up with, from its options,
   the environment and the profile files. The environment is a map and the
   home directory a temporary one."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [err-type expired-creds json-reply leaks? oauth-config recorder thrown write-profile!]]
            [tools.agents.temp-files :refer [temp-dir]]
            [tools.agents.token :as token]))

(defn- client-in
  "(a/client opts) with env as the environment and home as user.home."
  ([env opts] (client-in env opts (temp-dir)))
  ([env opts home]
   (with-redefs [a/getenv env, a/user-home (constantly (str home))]
     (a/client opts))))

(def ^:private wif-env
  {"ANTHROPIC_FEDERATION_RULE_ID" "fdrl_1" "ANTHROPIC_ORGANIZATION_ID" "org" "ANTHROPIC_IDENTITY_TOKEN" "jwt"})

(defn- home-with-profile
  "A home directory with a default profile that has this base_url."
  [base-url]
  (let [home (temp-dir)]
    (write-profile! (java.io.File. home ".config/anthropic") "configs" (assoc oauth-config "base_url" base-url))
    home))

(def ^:private blank ["" "  "])

(deftest blank-base-url-in-the-environment-is-unset
  (doseq [b blank]
    (testing (pr-str b)
      (is (= a/default-base-url (:base-url (client-in {"ANTHROPIC_BASE_URL" b} {:api-key "k"}))))
      (is (= "https://profile.example"
             (:base-url (client-in {"ANTHROPIC_BASE_URL" b} {} (home-with-profile "https://profile.example"))))))))

(deftest unusable-base-url-option-is-refused
  (doseq [b (conj blank 5)]
    (is (= [:tools.agents.anthropic.error/invalid-options :base-url]
           ((juxt :type :option) (ex-data (thrown #(client-in {} {:api-key "k" :base-url b})))))
        (pr-str b)))
  (is (= a/default-base-url (:base-url (client-in {} {:api-key "k" :base-url nil})))))

(defn- exchange-body [env]
  (let [[http requests] (recorder (constantly (json-reply {"access_token" "at" "expires_in" 60})))]
    (token/token! (creds/workload-identity-from-env {:getenv env :http-fn http}))
    [(:url (first @requests)) (a/read-json (:body (first @requests)))]))

(deftest blank-workload-identity-variables-are-unset
  (doseq [b blank]
    (testing (pr-str b)
      (doseq [k (keys wif-env)]
        (is (nil? (creds/workload-identity-from-env {:getenv (assoc wif-env k b)})) k))
      (is (= ["https://api.anthropic.com/v1/oauth/token"
              #{"grant_type" "assertion" "federation_rule_id" "organization_id"}]
             (update (exchange-body (merge wif-env (zipmap ["ANTHROPIC_SERVICE_ACCOUNT_ID" "ANTHROPIC_WORKSPACE_ID"
                                                            "ANTHROPIC_IDENTITY_TOKEN_FILE" "ANTHROPIC_BASE_URL"]
                                                           (repeat b))))
                     1 (comp set keys)))))
    (testing "blanked after the client was built"
      (let [env (atom wif-env)
            src (creds/workload-identity-from-env {:getenv #(get @env %) :http-fn (constantly nil)})]
        (swap! env assoc "ANTHROPIC_IDENTITY_TOKEN" b)
        (is (= :tools.agents.anthropic.error/identity-token (err-type (thrown #(token/token! src)))))))))

(deftest blank-variables-do-not-hide-the-default-profile
  (let [home (home-with-profile "https://profile.example")]
    (doseq [b blank]
      (is (= "https://profile.example"
             (:base-url (client-in (merge (assoc wif-env "ANTHROPIC_IDENTITY_TOKEN" b)
                                          (zipmap ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "ANTHROPIC_PROFILE"
                                                   "ANTHROPIC_CONFIG_DIR"] (repeat b)))
                                   {} home)))
          (pr-str b)))))

;; ---------------------------------------------------------------------------
;; The chain, neighbour by neighbour
;; ---------------------------------------------------------------------------

(defn- credential-of [client]
  (cond (:api-key client) :api-key
        (:auth-token client) :auth-token
        (:credential-source client) (token/token! (:credential-source client))))

(deftest earlier-credential-wins-and-building-sends-nothing ; ANT-38
  (let [home    (home-with-profile "https://default.example")
        dir     (java.io.File. home ".config/anthropic")
        [http requests] (recorder (fn [{:keys [url]}] (json-reply {"access_token" (str "from " url) "expires_in" 60})))
        key-env {"ANTHROPIC_API_KEY" "ek"}
        tok-env {"ANTHROPIC_AUTH_TOKEN" "et"}
        chosen  {"ANTHROPIC_PROFILE" "named"}]
    (doseq [[name token] {"named" "NAMED" "default" "DEFAULT"}]
      (spit (java.io.File. dir (str "configs/" name ".json"))
            (a/write-json {"version" "1.0" "authentication" {"type" "user_oauth"}}))
      (.renameTo (write-profile! dir "credentials" {"access_token" token})
                 (java.io.File. dir (str "credentials/" name ".json"))))
    (doseq [[env opts expected]
            [[(merge key-env tok-env chosen wif-env) {:auth-token "o"} :auth-token]
             [(merge key-env tok-env chosen wif-env) {} :api-key]
             [(merge tok-env chosen wif-env) {} :auth-token]
             [(merge chosen wif-env) {} "NAMED"]
             [wif-env {} "from https://api.anthropic.com/v1/oauth/token"]
             [{} {} "DEFAULT"]]]
      (let [client (client-in env (assoc opts :http http) home)]
        (is (= [] @requests) "nothing is sent while the client is built")
        (is (= expected (credential-of client)) (pr-str (keys env) opts))
        (reset! requests [])))
    (is (= :tools.agents.anthropic.error/missing-credentials (err-type (thrown #(client-in {} {})))))))

(deftest broken-profile-stops-the-chain-only-when-it-was-chosen ; ANT-38
  (let [home (temp-dir)
        dir  (java.io.File. home ".config/anthropic")]
    (write-profile! dir "configs" "{broken")
    (doseq [env [{"ANTHROPIC_PROFILE" "default"} {"ANTHROPIC_PROFILE" "missing"} {"ANTHROPIC_CONFIG_DIR" (str dir)}]]
      (is (= :tools.agents.anthropic.error/profile (err-type (thrown #(client-in (merge env wif-env) {} home)))) (pr-str env)))
    (is (:credential-source (client-in wif-env {} home)) "workload identity comes before the default profile")
    (is (= :tools.agents.anthropic.error/missing-credentials (err-type (thrown #(client-in {} {} home)))))))

(deftest cleartext-client-url-with-the-default-profile-is-refused ; ANT-38, R16
  (let [home (home-with-profile "https://profile.example")]
    (doseq [[env opts] [[{} {:base-url "http://gateway.example"}] [{"ANTHROPIC_BASE_URL" "http://gateway.example"} {}]]]
      (is (= :tools.agents.anthropic.error/profile (err-type (thrown #(client-in env opts home))))))
    (is (= "http://gateway.example" (:base-url (client-in {} {:base-url "http://gateway.example" :api-key "k"} home)))
        "a key goes where the caller says")))

(deftest options-that-conflict-or-cannot-be-used ; ANT-40
  (let [source (reify token/TokenSource (-token [_] "s") (-invalidate [_ _] false))]
    (doseq [[opts expected]
            {{:profile "p" :credential-source source}      [:invalid-credentials nil]
             {:profile "p" :api-key "SECRET"}              [:invalid-credentials nil]
             {:profile "p" :auth-token "SECRET"}           [:invalid-credentials nil]
             {:credential-source source :api-key "SECRET"} [:invalid-credentials nil]
             {:credential-source source :auth-token "SECRET"} [:invalid-credentials nil]
             {:credential-source "SECRET"}                 [:invalid-credentials nil]
             {:api-key "SECRET" :max-retries 1.5}          [:invalid-max-retries nil]
             {:api-key "SECRET" :max-retries ##Inf}        [:invalid-max-retries nil]
             {:api-key "SECRET" :max-retries "2"}          [:invalid-max-retries nil]
             {:api-key "SECRET" :timeout-ms 0}             [:invalid-options :timeout-ms]
             {:api-key "SECRET" :timeout-ms -1}            [:invalid-options :timeout-ms]
             {:api-key "SECRET" :connect-timeout-ms "5"}   [:invalid-options :connect-timeout-ms]
             {:api-key "SECRET" :http 5}                   [:invalid-options :http]
             {:api-key "SECRET" :json {}}                  [:invalid-options :json]}]
      (let [e (thrown #(client-in {} opts))]
        (is (= (update expected 0 #(keyword "tools.agents.anthropic.error" (name %))) ((juxt :type :option) (ex-data e)))
            (pr-str (keys opts)))
        (is (not (leaks? e "SECRET")) (pr-str (keys opts))))))
  (is (= {:api-key "k"} (select-keys (client-in {} {:api-key "k" :auth-token "t"}) [:api-key :auth-token])) "the key wins"))

(deftest base-url-order-and-the-host-of-the-refresh ; ANT-43
  (let [home (home-with-profile "https://profile.example/")
        dir  (java.io.File. home ".config/anthropic")]
    (doseq [[env opts expected] [[{} {} "https://profile.example"]
                                 [{"ANTHROPIC_BASE_URL" "https://env.example/"} {} "https://env.example"]
                                 [{"ANTHROPIC_BASE_URL" "https://env.example/"} {:base-url "https://option.example/"} "https://option.example"]]]
      (write-profile! dir "credentials" expired-creds)
      (let [[http requests] (recorder (constantly (json-reply {"access_token" "n" "expires_in" 60})))]
        (a/messages-create (client-in env (assoc opts :http http) home) {})
        (is (= ["https://profile.example/v1/oauth/token" (str expected "/v1/messages")] (map :url @requests))
            "the refresh goes to the profile's own host")))))
