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

;; ---------------------------------------------------------------------------
;; Replies and files with values that cannot be used
;; ---------------------------------------------------------------------------

(defn- refresh-with
  "Refresh the expired default profile with a reply of m: [token exception
   file-before file-after]."
  [m]
  (let [dir    (profile-dir oauth-config expired-creds)
        file   (profile-file dir "credentials")
        before (slurp file)
        src    (default-source dir (constantly (json-reply m)))
        token  (atom nil)
        e      (thrown #(reset! token (token/token! src)))]
    [@token e before (slurp file)]))

(deftest unusable-rotated-refresh-token-never-replaces-the-stored-one
  (doseq [bad [{"x" 1} 5 true ["ROTATEDSECRET"] "  "]]
    (testing (pr-str bad)
      (let [[_ e before after] (refresh-with (assoc good-reply "refresh_token" bad))]
        (is (= :tools.agents.anthropic.error/token-exchange (err-type e)))
        (is (not (or (leaks? e "NEWACCESSSECRET") (leaks? e "ROTATEDSECRET"))))
        (is (= before after)))))
  (doseq [none [good-reply (assoc good-reply "refresh_token" nil) (assoc good-reply "refresh_token" "")]]
    (let [[token e _ after] (refresh-with none)]
      (is (= ["NEWACCESSSECRET" nil "REFRESHSECRET"] [token e (get (a/read-json after) "refresh_token")])))))

(def ^:private out-of-range
  ["1e30" "-1e30" "9223372036854775807" "123456789012345678901234567890" "\"9223372036854775807\""])

(deftest lifetime-out-of-range-is-a-token-exchange-error
  (doseq [n           out-of-range
          [kind [build]] sources]
    (testing (str kind " " n)
      (let [http (constantly (json-reply (str "{\"access_token\":\"NEWACCESSSECRET\",\"expires_in\":" n "}")))
            e    (thrown #(token/token! (build http)))]
        (is (= :tools.agents.anthropic.error/token-exchange (err-type e)))
        (is (not (leaks? e "NEWACCESSSECRET"))))))
  (let [[_ _ before after] (refresh-with "{\"access_token\":\"x\",\"expires_in\":1e30}")]
    (is (= before after))))

(deftest stored-expiry-out-of-range
  (doseq [n out-of-range]
    (testing (str "user_oauth: a profile error, " n)
      (let [dir (profile-dir oauth-config (str "{\"access_token\":\"OLDACCESSSECRET\",\"refresh_token\":\"r\",\"expires_at\":" n "}"))
            e   (thrown #(token/token! (default-source dir (constantly (json-reply good-reply)))))]
        (is (= [:tools.agents.anthropic.error/profile (str (profile-file dir "credentials"))]
               ((juxt :type :path) (ex-data e))))
        (is (not (leaks? e "OLDACCESSSECRET")))))
    (testing (str "oidc_federation: the cached token is not used, " n)
      (let [dir (profile-dir (oidc-config) (str "{\"access_token\":\"OLDACCESSSECRET\",\"expires_at\":" n "}"))]
        (is (= "NEWACCESSSECRET" (token/token! (default-source dir (constantly (json-reply good-reply))))))))))

;; ---------------------------------------------------------------------------
;; Secrets in the wrong place
;; ---------------------------------------------------------------------------

(deftest credentials-file-error-never-quotes-a-value
  (doseq [extra [{"type" "MISPLACEDSECRET"} {"type" {"v" "MISPLACEDSECRET"}} {"expires_at" "MISPLACEDSECRET"}
                 {"expires_at" ["MISPLACEDSECRET"]}]]
    (let [dir (profile-dir oauth-config (merge expired-creds extra))
          e   (thrown #(token/token! (default-source dir (constantly (json-reply good-reply)))))]
      (is (= [:tools.agents.anthropic.error/profile (str (profile-file dir "credentials"))]
             ((juxt :type :path) (ex-data e))))
      (is (not-any? #(leaks? e %) ["MISPLACEDSECRET" "OLDACCESSSECRET" "REFRESHSECRET"]) (pr-str extra)))))

(deftest failed-refresh-scrubs-the-old-access-token
  (doseq [body [{"error" "invalid_grant" "error_description" "OLDACCESSSECRET is expired"}
                "<html>OLDACCESSSECRET REFRESHSECRET</html>"]]
    (let [e (thrown #(token/token! (default-source (profile-dir oauth-config expired-creds)
                                                   (constantly (json-reply 400 body)))))]
      (is (= [:tools.agents.anthropic.error/token-exchange 400] ((juxt :type :status) (ex-data e))))
      (is (str/includes? (ex-message e) "[REDACTED]"))
      (is (not-any? #(leaks? e %) ["OLDACCESSSECRET" "REFRESHSECRET"]) (pr-str body)))))

;; ---------------------------------------------------------------------------
;; The credentials file as a source of tokens
;; ---------------------------------------------------------------------------

(deftest unusable-stored-access-token-is-a-profile-error
  (doseq [bad           [5 true {"v" "STOREDSECRET"} "  " "STOREDSECRET\n"]
          [kind config] {"user_oauth" oauth-config "externally rotated" (update oauth-config "authentication" dissoc "client_id")
                         "oidc_federation" (oidc-config)}
          expires-at    (if (= "user_oauth" kind) [1 9999999999] [9999999999])]
    (testing (str kind " " (pr-str bad) " " expires-at)
      (let [dir (profile-dir config {"access_token" bad "refresh_token" "r" "expires_at" expires-at})
            [http requests] (recorder (constantly (json-reply good-reply)))
            e (thrown #(token/token! (default-source dir http)))]
        (is (= [:tools.agents.anthropic.error/profile (str (profile-file dir "credentials"))]
               ((juxt :type :path) (ex-data e))))
        (is (not (leaks? e "STOREDSECRET")))
        (is (= [] @requests))))))

(deftest unusable-stored-refresh-token-is-not-posted
  (doseq [bad [5 true {"v" "STOREDSECRET"} "  "]]
    (let [[http requests] (recorder (constantly (json-reply good-reply)))
          e (thrown #(token/token! (default-source (profile-dir oauth-config (assoc expired-creds "refresh_token" bad)) http)))]
      (is (= :tools.agents.anthropic.error/token-exchange (err-type e)) (pr-str bad))
      (is (not (leaks? e "STOREDSECRET")))
      (is (= [] @requests)))))

(deftest symlink-as-oidc-cache-is-refused-also-when-it-dangles
  (doseq [target [(java.io.File. (str (profile-dir oauth-config expired-creds)) "missing")
                  (profile-file (profile-dir oauth-config expired-creds) "credentials")]]
    (let [dir  (profile-dir (oidc-config) nil)
          link (.toPath (profile-file dir "credentials"))]
      (.mkdirs (.getParentFile (profile-file dir "credentials")))
      (java.nio.file.Files/createSymbolicLink link (.toPath ^java.io.File target)
                                              (make-array java.nio.file.attribute.FileAttribute 0))
      (is (= :tools.agents.anthropic.error/profile
             (err-type (thrown #(token/token! (default-source dir (constantly (json-reply good-reply))))))))
      (is (java.nio.file.Files/isSymbolicLink link) "left as it was"))))

;; ---------------------------------------------------------------------------
;; A 401 while the file is being read again
;; ---------------------------------------------------------------------------

(deftest invalidation-during-a-disk-re-read-still-forces-a-refresh
  (let [now   (atom 0)
        ;; Called by the clock: the second reading after it is set is the
        ;; expiry check of the file that was just read.
        hook  (atom nil)
        calls (atom 0)
        clock (fn []
                (when-let [f @hook]
                  (when (= 2 (swap! calls inc))
                    (reset! hook nil)
                    (f)))
                @now)
        dir   (profile-dir oauth-config {"access_token" "REVOKED" "refresh_token" "r" "expires_at" 1000})
        [http requests] (recorder (constantly (json-reply good-reply)))
        src   (default-source dir http {:now-ms clock})]
    (is (= "REVOKED" (token/token! src)))
    (reset! now 900000) ; inside the refresh window, so the file is read again
    (reset! hook #(deref (future (token/invalidate! src "REVOKED")) 5000 nil))
    (is (= "NEWACCESSSECRET" (token/token! src)))
    (is (= "NEWACCESSSECRET" (token/token! src)))
    (is (= 1 (count @requests)))))
