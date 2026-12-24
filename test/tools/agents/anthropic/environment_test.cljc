(ns tools.agents.anthropic.environment-test
  "Which credential and base URL a client ends up with, from its options,
   the environment and the profile files. The environment is a map and the
   home directory a temporary one."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [err-type json-reply oauth-config recorder temp-dir thrown write-profile!]]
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
