(ns tools.agents.anthropic.token-faults-test
  "What a failing, odd or hostile token endpoint or credentials file does to
   the token exchange, the refresh and the file. Injected :http fn and
   clock, temporary profile directories."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [default-source err-type expired-creds json-reply leaks? oauth-config
                                                    oidc-config profile-dir profile-file recorder thrown]]
            [tools.agents.token :as token]))

(defn- token-request? [req] (str/ends-with? (:url req) "/v1/oauth/token"))

(def ^:private good-reply {"access_token" "NEWACCESSSECRET" "token_type" "Bearer" "expires_in" 600})

(defn- wif-source [http]
  (creds/workload-identity-source {:federation-rule-id "r" :organization-id "o" :http-fn http
                                   :identity-token-fn (constantly "ASSERTIONSECRET")}))

(def ^:private sources
  "How each kind of source is built, and how often it asks again on a 401
   of the token endpoint. A refresh token may be used only once."
  {"user_oauth"        [#(default-source (profile-dir oauth-config expired-creds) %) 1]
   "oidc_federation"   [#(default-source (profile-dir (oidc-config) nil) %) 2]
   "workload identity" [wif-source 2]})

;; ---------------------------------------------------------------------------
;; The request loop never retries an exchange
;; ---------------------------------------------------------------------------

(deftest failed-exchange-is-not-retried-by-the-request-loop
  (doseq [[kind [build on-401]] sources
          status    [400 401 408 409 429 500 503 nil]
          [op call] {"messages-create" #(a/messages-create % {}) "messages-stream" #(a/messages-stream % {})
                     "request!" #(a/request! % "t" {:path "/v1/x"})}]
    (testing (str kind " " status " " op)
      (let [[http requests] (recorder (fn [_] (if status
                                                (json-reply status {"error" "e"})
                                                (throw (java.net.ConnectException. "refused")))))
            slept (atom 0)
            e     (binding [a/*sleep-fn* (fn [_] (swap! slept inc))]
                    (thrown #(call (a/client {:credential-source (build http) :http http}))))]
        (is (= [:tools.agents.anthropic.error/token-exchange status] ((juxt :type :status) (ex-data e))))
        (is (every? token-request? @requests))
        (is (= [(if (= 401 status) on-401 1) 0] [(count @requests) @slept]) "[exchanges sleeps]")))))
