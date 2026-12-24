(ns tools.agents.anthropic.wire-test
  "What one call puts on the wire, how often, and what it makes of each
   status: the scenarios of docs/qa/anthropic.md that need no socket.
   Injected :http fn."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.batches :as batches]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.anthropic.support :refer [default-source err-type expired-creds json-reply leaks? oauth-config
                                                    oidc-config profile-dir profile-file recorder thrown]]
            [tools.agents.token :as token]))

(defn- run
  "(call client) over a transport that answers with replies in order, the last
   one for ever; a Throwable among them is thrown. Returns {:value or :error,
   :requests, :slept}."
  [replies opts call]
  (let [left  (atom replies)
        [http requests] (recorder (fn [_]
                                    (let [r (first @left)]
                                      (when (next @left) (swap! left next))
                                      (if (instance? Throwable r) (throw r) r))))
        slept (atom [])
        value (atom nil)
        e     (binding [a/*sleep-fn* #(swap! slept conj %)]
                (thrown #(reset! value (call (a/client (merge {:api-key "k" :http http :base-url "https://x.example"} opts))))))]
    {:value @value :error e :requests @requests :slept @slept}))

(defn- body-of [r] (a/read-json (:body (first (:requests r)))))

;; ---------------------------------------------------------------------------
;; Requests
;; ---------------------------------------------------------------------------

(deftest body-is-the-request-map-as-it-is ; ANT-1
  (doseq [[op call path] [["messages-create" a/messages-create "/v1/messages"]
                          ["count-tokens" a/count-tokens "/v1/messages/count_tokens"]]]
    (testing op
      (let [r (run [(json-reply {"ok" 1})] {}
                #(call % {:model "m" :max_tokens 5 :max-tokens 6 "future_field" {:a_b [nil {"c-d" nil}]} "n" nil}))]
        (is (= {"model" "m" "max_tokens" 5 "max-tokens" 6 "future_field" {"a_b" [nil {"c-d" nil}]} "n" nil} (body-of r)))
        (is (= [[:post (str "https://x.example" path)]] (map (juxt :method :url) (:requests r))))
        (is (not (str/includes? (:body (first (:requests r))) "\"k\"")) "no credential in the body")))))

(deftest one-credential-header-and-each-beta-flag-once ; ANT-2
  (doseq [[opts expected]
          {{:api-key "k"}                                         {"x-api-key" "k"}
           {:api-key "k" :betas ["a" "b"]}                        {"x-api-key" "k" "anthropic-beta" "a,b"}
           {:api-key "k" :auth-token "t"}                         {"x-api-key" "k"}
           {:api-key nil :auth-token "t"}                         {"authorization" "Bearer t" "anthropic-beta" "oauth-2025-04-20"}
           {:api-key nil :auth-token "t" :betas ["a" "oauth-2025-04-20"]}
           {"authorization" "Bearer t" "anthropic-beta" "oauth-2025-04-20,a"}}]
    (is (= expected (select-keys (:headers (first (:requests (run [(json-reply {})] opts #(a/messages-create % {})))))
                                 ["x-api-key" "authorization" "anthropic-beta"]))
        (pr-str opts))))

(deftest stream-flag ; ANT-3
  (doseq [k [:stream "stream"]]
    (let [r (run [(json-reply {})] {} #(a/messages-create % {k true}))]
      (is (= [:tools.agents.anthropic.error/streaming-unsupported []] [(err-type (:error r)) (:requests r)])))
    (is (= {"stream" false} (body-of (run [(json-reply {})] {} #(a/messages-create % {k false})))))
    (doseq [v [true false nil]]
      (let [body (:body (first (:requests (run [{:status 200 :headers {} :body ""}] {} #(a/messages-stream % {k v})))))]
        (is (= [{"stream" true} 1] [(a/read-json body) (count (re-seq #"stream" body))]) (pr-str k v))))))

(def ^:private message-calls
  {"messages-create" #(a/messages-create % {}) "messages-stream" #(a/messages-stream % {})
   "agents-update" #(ma/agents-update % "a" {"version" 1})})

(deftest batch-and-model-requests ; ANT-24
  (doseq [[call method path]
          [[#(batches/batches-create % {}) :post "/v1/messages/batches"]
           [#(batches/batches-retrieve % "b") :get "/v1/messages/batches/b"]
           [#(batches/batches-list % {"limit" 5}) :get "/v1/messages/batches"]
           [#(batches/batches-cancel % "b") :post "/v1/messages/batches/b/cancel"]
           [#(batches/batches-delete % "b") :delete "/v1/messages/batches/b"]
           [#(doall (batches/batches-results % "b")) :get "/v1/messages/batches/b/results"]
           [#(a/models-list % {"limit" 5}) :get "/v1/models"]
           [#(a/models-retrieve % "m") :get "/v1/models/m"]]]
    (testing path
      (let [{:keys [requests error]} (run [(json-reply {})] {} call)]
        (is (nil? error))
        (is (= [[method (str "https://x.example" path) nil]]
               (map (juxt :method :url #(get-in % [:headers "anthropic-beta"])) requests)))))))

;; ---------------------------------------------------------------------------
;; Answers
;; ---------------------------------------------------------------------------

(deftest body-that-is-no-json-is-a-parse-error-after-one-request ; ANT-6, ANT-35
  (doseq [body      ["" "  " "{\"a\":" "<html>"]
          [op call] {"messages-create" #(a/messages-create % {}) "agents-list" ma/agents-list "vaults-retrieve" #(ma/vaults-retrieve % "v")}]
    (let [r (run [(json-reply body)] {} call)]
      (is (= [:tools.agents.anthropic.error/json-parse 1 []] [(err-type (:error r)) (count (:requests r)) (:slept r)])
          (str op " " (pr-str body))))))

(deftest every-status-has-its-type-and-its-number-of-attempts ; ANT-7, ANT-35
  (doseq [[status type attempts] [[302 "api-status" 1] [400 "bad-request" 1] [401 "authentication" 1]
                                  [403 "permission-denied" 1] [404 "not-found" 1] [408 "api-status" 3] [409 "api-status" 3]
                                  [413 "api-status" 1] [422 "unprocessable-entity" 1] [429 "rate-limit" 3]
                                  [500 "internal-server" 3] [503 "internal-server" 3] [529 "internal-server" 3]]
          [op call] message-calls]
    (testing (str op " " status)
      (let [body  (a/write-json {"error" {"type" "t" "message" "the reason"}})
            reply {:status status :headers {"request-id" "r"} :body body}
            {:keys [error requests slept]} (run [reply] {} call)]
        (is (= [(keyword "tools.agents.anthropic.error" type) status body {"request-id" "r"}]
               ((juxt :type :status :body :headers) (ex-data error))))
        (is (str/ends-with? (str (ex-message error)) (str "HTTP " status " the reason")))
        (is (= [attempts (dec attempts)] [(count requests) (count slept)]))
        (is (= 1 (count (distinct requests))) "the same request each time")
        (is (= 1 (count (:requests (run [reply] {:max-retries 0} call)))))
        (when (= 3 attempts)
          (is (= [nil 3] ((juxt :error (comp count :requests)) (run [reply reply (json-reply {})] {} call)))
              "the third attempt succeeds"))))))

(deftest lost-connection-is-retried-and-then-typed ; ANT-35
  (doseq [[op call] message-calls]
    (let [{:keys [error requests]} (run [(java.net.ConnectException. "refused")] {} call)]
      (is (= [:tools.agents.anthropic.error/api-connection 3] [(err-type error) (count requests)]) op))))

(deftest error-text-is-the-message-else-the-body-else-the-status ; ANT-7
  (doseq [[body text] {"{\"error\":{\"message\":\"m\"}}" "HTTP 400 m" "{\"error\":\"m\"}" "HTTP 400 {\"error\":\"m\"}"
                       "plain" "HTTP 400 plain" "" "HTTP 400"}]
    (is (str/ends-with? (ex-message (:error (run [(json-reply 400 body)] {} #(a/messages-create % {})))) text))))

(deftest retry-after-decides-the-pause ; ANT-36
  (doseq [[value ok?] {"7" #(== 7 %) "0" #(== 0 %) "0.5" #(== 0.5 %) "60" #(== 60 %) "61" #(== 60 %) "86400" #(== 60 %)
                       "1e1" #(== 10 %) "1e400" #(== 60 %) ".5" #(== 0.5 %) "7." #(== 7 %) "+5" #(== 5 %) "+.0E+3" #(== 0 %) "-0" #(== 0 %) ["3" "9"] #(== 3 %)
                       "-5" #(<= 0.375 % 0.5) "NaN" #(<= 0.375 % 0.5) "soon" #(<= 0.375 % 0.5) "" #(<= 0.375 % 0.5)
                       "Wed, 21 Oct 2026 07:28:00 GMT" #(<= 0.375 % 0.5)}]
    (testing (pr-str value)
      (let [reply {:status 429 :headers {"retry-after" value} :body "{}"}
            {:keys [slept error]} (run [reply] {:max-retries 1} #(a/messages-create % {}))]
        (is (= 1 (count slept)))
        (is (ok? (first slept)) (pr-str slept))
        (is (= :tools.agents.anthropic.error/rate-limit (err-type error)))))))

(deftest retry-after-in-a-spelling-of-java-is-ignored ; ANT-36, R108
  (doseq [value ["5d" "5D" "1f" "0x1p3" "Infinity" "+Infinity" "-Infinity" "+-5" "+" "1e" "5, 10" "." (str (char 0x665))]]
    (let [{:keys [slept]} (run [{:status 429 :headers {"retry-after" value} :body "{}"}] {:max-retries 1} #(a/messages-create % {}))]
      (is (and (= 1 (count slept)) (<= 0.375 (first slept) 0.5)) (str (pr-str value) " " slept)))))

(deftest long-retry-after-is-read-in-linear-time ; ANT-36, R108
  (doseq [digits [(str/join (repeat 200000 "1"))]
          value  [digits (str digits "x") (str "1." digits "x") (str "1e" digits "x")]]
    (let [t0 (System/nanoTime)]
      (run [{:status 429 :headers {"retry-after" value} :body "{}"}] {:max-retries 1} #(a/messages-create % {}))
      (is (< (quot (- (System/nanoTime) t0) 1000000) 2000) (subs value 0 5)))))

;; ---------------------------------------------------------------------------
;; Many answers in one
;; ---------------------------------------------------------------------------

(deftest batch-results-cut-in-the-last-line ; ANT-25
  (let [r (run [(json-reply (str "{\"custom_id\":\"b\",\"result\":{\"type\":\"succeeded\"}}\r\n\n"
                                 "{\"custom_id\":\"a\",\"result\":{\"type\":\"errored\"}}\n{\"custom_id\":\"c\",\"re"))]
            {} #(batches/batches-results % "b"))
        s (:value r)]
    (is (= [["b" "succeeded"] ["a" "errored"]] (map (juxt #(get % "custom_id") #(get-in % ["result" "type"])) (take 2 s))))
    (is (= [:tools.agents.anthropic.error/json-parse 4] ((juxt :type :line) (ex-data (thrown #(dorun s))))))
    (is (= 1 (count (:requests r))))))

(def ^:private list-alls
  "[call wire-cursor-page], the page saying that \"i2\" comes next."
  (let [ids  {"data" [{"id" "i1"} {"id" "i2"}] "has_more" true "first_id" "i1" "last_id" "i2"}
        next {"data" [{"id" "i1"} {"id" "i2"}] "next_page" "p2"}]
    {"models" [#(a/models-list-all %) ids] "batches" [#(batches/batches-list-all %) ids]
     "agents" [#(ma/agents-list-all %) next] "agent versions" [#(ma/agents-versions-list-all % "a") next]
     "environments" [#(ma/environments-list-all %) next] "sessions" [#(ma/sessions-list-all %) next]
     "events" [#(ma/sessions-events-list-all % "s") next] "vaults" [#(ma/vaults-list-all %) next]
     "credentials" [#(ma/vaults-credentials-list-all % "v") next]}))

(deftest failure-on-the-second-page-comes-after-the-first ; ANT-27
  (doseq [[what [call page]] list-alls]
    (testing what
      (let [{:keys [value error]} (run [(json-reply page) (json-reply 400 {"error" {"message" "no"}})] {} call)
            seen (atom [])]
        (is (nil? error))
        (is (= :tools.agents.anthropic.error/bad-request
               (err-type (thrown #(doseq [item value] (swap! seen conj (or (get item "id") (:id item))))))))
        (is (= ["i1" "i2"] @seen))))))

;; ---------------------------------------------------------------------------
;; Requests that cannot be built, answers that do not end, interruption
;; ---------------------------------------------------------------------------

(deftest request-that-cannot-be-built-is-the-callers-error-and-sent-once ; R74
  (doseq [[what opts req expected]
          [["a base URL with a space" {:base-url "http://127.0.0.1:1/a b"} {} [:invalid-options :base-url nil]]
           ["a base URL without a scheme" {:base-url "127.0.0.1"} {} [:invalid-options :base-url nil]]
           ["a header value" {} {:headers {"x-mine" "SECRET\n"}} [:invalid-request nil "x-mine"]]
           ["a header name" {} {:headers {"x mine" "SECRET"}} [:invalid-request nil "x mine"]]
           ["a header the JDK sets itself" {} {:headers {"host" "SECRET"}} [:invalid-request nil "host"]]
           ["a credential header" {} {:headers {"X-Api-Key" "SECRET\n"}} [:invalid-credentials nil "x-api-key"]]
           ["the other credential header" {} {:headers {"authorization" "SECRET\n"}} [:invalid-credentials nil "authorization"]]
           ["a method" {} {:method "GE T"} [:invalid-request nil nil]]
           ;; R89: the base URL is blamed only when it is unusable by itself.
           ["a path with a space" {} {:path "/v1/SECRET x"} [:invalid-request nil nil]]
           ["a path with a bad escape" {:base-url "http://127.0.0.1:1/api/"} {:path "/v1/%zz"} [:invalid-request nil nil]]
           ["both" {:base-url "http://127.0.0.1:1/a b"} {:path "/v1/a b"} [:invalid-options :base-url nil]]
           ["a timeout of the request" {} {:timeout-ms ##Inf} [:invalid-options :timeout-ms nil]]]]
    (testing what
      (let [slept (atom 0)
            e     (binding [a/*sleep-fn* (fn [_] (swap! slept inc))]
                    ;; The built-in transport: it fails before it connects.
                    (thrown #(a/request! (a/client (merge {:api-key "k" :base-url "http://127.0.0.1:1"} opts)) "t"
                                         (merge {:path "/v1/x"} req))))
            [type & more] expected]
        (is (= (into [(keyword "tools.agents.anthropic.error" (name type))] more) ((juxt :type :option :header) (ex-data e))))
        (is (str/starts-with? (str (ex-message e)) "t: "))
        (is (= 0 @slept) "not retried")
        (is (not (leaks? e "SECRET")))))))

(deftest path-that-does-not-begin-with-a-slash-is-refused ; R90
  (doseq [path ["@evil.example/x" ".evil.example/x" ":80/x" "v1/x" "" " /v1/x" "https://evil.example/x" "?a=b" nil :v1 5]
          base ["https://x.example" "https://x.example/"]
          as   [:json :stream]]
    (let [{:keys [error requests slept]} (run [(json-reply {})] {:base-url base} #(a/request! % "t" {:path path :as as}))]
      (is (= [:tools.agents.anthropic.error/invalid-request [] []] [(err-type error) requests slept]) (pr-str base path))
      (is (str/starts-with? (str (ex-message error)) "t: ")))))

(deftest error-body-of-a-stream-has-to-end-in-time ; R75
  (doseq [[op call] {"messages-stream" #(a/messages-stream % {}) "events-stream" #(ma/sessions-events-stream % "s")}]
    (let [writer (java.io.PipedOutputStream.)
          reader (java.io.PipedInputStream. writer)
          client (a/client {:api-key "k" :max-retries 0 :timeout-ms 100
                            :http (constantly {:status 400 :headers {} :body reader})})
          e      (deref (future (thrown #(call client))) 10000 nil)]
      (is (= [:tools.agents.anthropic.error/api-connection true] ((juxt :type :timeout?) (ex-data e))) op)
      (.close writer))))

(deftest interruption-reaches-the-caller-and-nothing-is-sent-again ; R24
  (doseq [[what opts] {"a request" {:api-key "k"}
                       "a token exchange" {:credential-source nil}}
          [op call] message-calls]
    (testing (str what " " op)
      (let [[http requests] (recorder (fn [_] (throw (InterruptedException. "stop"))))
            opts (cond-> opts
                   (contains? opts :credential-source)
                   (assoc :credential-source (creds/workload-identity-source
                                              {:federation-rule-id "r" :organization-id "o" :http-fn http
                                               :identity-token-fn (constantly "jwt")})))]
        (is (instance? InterruptedException
                       (try (call (a/client (assoc opts :http http))) nil
                            (catch Exception e e)
                            (finally (Thread/interrupted)))))
        (is (= 1 (count @requests)))))))

(defn- stored [dir field] (get (a/read-json (slurp (profile-file dir "credentials"))) field))

(defn- rotating-server
  "A token endpoint that takes each refresh token once and answers when
   :release is delivered. A status in :failing is answered once, instead."
  [& {:keys [failing]}]
  (let [s {:posts (atom []) :arrived (promise) :release (promise) :failing (atom failing)}]
    (assoc s :http (fn [{:keys [body]}]
                     (let [sent (get (a/read-json body) "refresh_token")
                           n    (count (swap! (:posts s) conj sent))]
                       (deliver (:arrived s) true)
                       @(:release s)
                       (if-let [status @(:failing s)]
                         (do (reset! (:failing s) nil) (json-reply status {"error" "server_error"}))
                         (if (= n (count (distinct @(:posts s))))
                           (json-reply {"access_token" (str "AT" n) "refresh_token" (str "RT" n) "expires_in" 600})
                           (json-reply 400 {"error" "invalid_grant"}))))))))

(defn- caller
  "A thread asking src for a token: {:thread :result}, :result a promise of the
   token or the exception."
  [src]
  (let [result (promise)]
    {:result result
     :thread (doto (Thread. ^Runnable (fn [] (deliver result (try (token/token! src) (catch Throwable e e)))))
               (.setDaemon true)
               (.start))}))

(defn- result-of [{:keys [result]}] (deref result 20000 :no-answer))
(defn- interrupt! [{:keys [^Thread thread] :as c}] (.interrupt thread) (class (result-of c)))

(defn- eventually [f]
  (loop [n 0] (or (f) (when (< n 1000) (Thread/sleep 10) (recur (inc n))))))

(deftest interrupted-refresh-runs-to-its-end-and-is-posted-once ; C1, R81
  (doseq [waiters [0 1 3]]
    (testing (str waiters " waiting callers")
      (let [{:keys [http posts arrived release]} (rotating-server)
            dir     (profile-dir oauth-config expired-creds)
            src     (default-source dir http)
            first-  (caller src)
            _       (deref arrived 20000 nil)
            others  (mapv (fn [_] (caller src)) (range waiters))]
        (is (= InterruptedException (interrupt! first-)) "at once: the server has not answered")
        (let [late (caller src)]
          (deliver release true)
          (is (= (repeat (inc waiters) "AT1") (map result-of (conj others late)))))
        (is (= ["AT1" "RT1"] [(stored dir "access_token") (stored dir "refresh_token")]))
        (is (= "AT1" (token/token! src)))
        (is (= ["REFRESHSECRET"] @posts))))))

(deftest refresh-that-outlives-its-only-caller-is-used-by-the-next ; C1, R81
  (doseq [forced? [false true]]
    (testing (if forced? "forced by a 401" "expired")
      (let [{:keys [http posts arrived release]} (rotating-server)
            dir   (profile-dir oauth-config (cond-> expired-creds forced? (assoc "expires_at" 99999999999)))
            src   (default-source dir http)]
        (when forced? (token/invalidate! src (token/token! src)))
        (let [c (caller src)]
          (deref arrived 20000 nil)
          (is (= InterruptedException (interrupt! c))))
        (when forced? (token/invalidate! src "OLDACCESSSECRET"))
        (deliver release true)
        (is (eventually #(= "RT1" (stored dir "refresh_token"))))
        (is (= "AT1" (token/token! src)))
        (is (= ["REFRESHSECRET"] @posts))
        (testing "a later 401 refreshes again, with the new token"
          (token/invalidate! src "AT1")
          (is (= "AT2" (token/token! src)))
          (is (= ["REFRESHSECRET" "RT1"] @posts)))))))

(deftest refresh-that-fails-is-not-kept ; C1, R81
  (doseq [waiting? [true false]]
    (let [{:keys [http posts arrived release failing]} (rotating-server :failing 500)
          dir    (profile-dir oauth-config expired-creds)
          src    (default-source dir (fn [req] (let [r (http req)] (swap! posts #(if (= 500 (:status r)) [] %)) r)))
          c      (caller src)
          _      (deref arrived 20000 nil)
          waiter (when waiting? (caller src))]
      (when waiting? (Thread/sleep 100))
      (is (= InterruptedException (interrupt! c)))
      (when waiting? (Thread/sleep 100))
      (deliver release true)
      (when waiting?
        (is (= :tools.agents.anthropic.error/token-exchange (err-type (result-of waiter)))))
      (is (eventually #(nil? @failing)))
      (is (= "AT1" (eventually #(try (token/token! src) (catch clojure.lang.ExceptionInfo _ nil)))))
      (is (= "RT1" (stored dir "refresh_token"))))))

(deftest refresh-that-ends-while-a-caller-looks-at-it ; C1, R117
  ;; The caller has read the promise of a running refresh, which ends before it
  ;; asks whether it has. An atom that still holds the ended one looks the same.
  (let [failure (ex-info "refresh failed" {:type :tools.agents.anthropic.error/token-exchange})
        fetch   (fn [ended force?]
                  (let [[http requests] (recorder (fn [_] (json-reply {"access_token" "AT1" "expires_in" 600})))
                        dir     (profile-dir oauth-config (assoc expired-creds "expires_at" 99999999999))
                        refresh (atom (doto (promise) (deliver ended)))
                        call    #(#'creds/fetch-user-oauth {:credentials-file (profile-file dir "credentials") :profile "default"
                                                            :config oauth-config :now-ms (constantly 0) :refresh refresh :http-fn http
                                                            :base-url "https://x.example" :timeout-ms 1000}
                                                           force?)]
                    [(try (:token (call)) (catch Exception e e)) (count @requests) @refresh]))]
    (doseq [force? [true false]]
      (is (= [failure 0 nil] (fetch {:error failure} force?)) "its error, not the token that was to be replaced")
      (is (= ["OLDACCESSSECRET" 0 nil] (fetch {:value {:token "AT0"}} force?)) "what the file holds after a good one"))))

(deftest refresh-is-not-begun-for-an-interrupted-caller ; C1, R81
  (let [posted (promise)
        src    (default-source (profile-dir oauth-config expired-creds) (fn [_] (deliver posted true) (json-reply {})))]
    (.interrupt (Thread/currentThread))
    (is (instance? InterruptedException (try (token/token! src) (catch Exception e e) (finally (Thread/interrupted)))))
    ;; A refresh posts on a thread of its own, after the caller has gone.
    (is (= :nothing (deref posted 500 :nothing)))))

(deftest interruption-does-not-cost-the-login ; R24
  (testing "between the exchange and the write-back: the new token is stored"
    (let [dir   (profile-dir (oidc-config) expired-creds)
          src   (default-source dir (fn [_]
                                      (.interrupt (Thread/currentThread))
                                      (json-reply {"access_token" "new" "expires_in" 600})))
          token (try (token/token! src) (catch Exception e e))
          flag  (Thread/interrupted)]
      (is (= ["new" true] [token flag]) "the caller still learns that it was interrupted")
      (is (= "new" (stored dir "access_token")))))
  (testing "before the file is read"
    (let [src (default-source (profile-dir oauth-config (assoc expired-creds "expires_at" 99999999999)) (constantly nil))]
      (.interrupt (Thread/currentThread))
      (let [token (try (token/token! src) (catch Exception e e))]
        (is (= ["OLDACCESSSECRET" true] [token (Thread/interrupted)]))))))

(deftest beta-header-may-be-a-vector ; C2, R82
  (doseq [[value expected] {["a" "b"] "mine,a,b", ["a,mine" nil "b"] "mine,a,b", '("a") "mine,a", "a, b" "mine,a,b", [] "mine", nil "mine"}
          [op call] {"request!" #(a/request! %1 "t" {:path "/v1/x" :headers %2})
                     "vaults-list" #(ma/vaults-list %1 {} {:headers %2})}]
    (let [{:keys [requests error]} (run [(json-reply {"data" []})] {:betas ["mine"]} #(call % {"Anthropic-Beta" value "x-other" ["1" "2"]}))
          {:strs [anthropic-beta x-other]} (:headers (first requests))]
      (is (nil? error))
      (is (= expected (str/replace anthropic-beta #",managed-agents-[^,]*" "")) (str op " " (pr-str value)))
      (is (= ["1" "2"] x-other) "another header keeps its vector"))))

(deftest client-changed-by-assoc-is-checked-at-each-request ; C4, R83
  (doseq [[change type option]
          [[{:base-url "https://USR:PWSECRET@x.example"} :invalid-options :base-url]
           [{:base-url "  "} :invalid-options :base-url]
           [{:base-url nil} :invalid-options :base-url]
           [{:max-retries -1} :invalid-max-retries nil]
           [{:max-retries "3"} :invalid-max-retries nil]
           [{:api-key "PWSECRET\n"} :invalid-credentials nil]
           [{:api-key nil :auth-token " "} :invalid-credentials nil]
           [{:api-key nil :credential-source "PWSECRET"} :invalid-credentials nil]]
          [op call] (assoc message-calls
                           "request!" #(a/request! % "t" {:path "/v1/x"})
                           "sessions-events-stream" #(ma/sessions-events-stream % "s"))]
    (let [{:keys [error requests]} (run [(json-reply {})] {} #(call (merge % change)))]
      (is (= [(keyword "tools.agents.anthropic.error" (name type)) option []]
             [(err-type error) (:option (ex-data error)) requests])
          (str op " " (pr-str change)))
      (is (not (leaks? error "PWSECRET"))))))

(def ^:private every-way-to-send
  (assoc message-calls
         "count-tokens" #(a/count-tokens % {})
         "request!" #(a/request! % "t" {:path "/v1/x"})
         "vaults-retrieve" #(ma/vaults-retrieve % "v")
         "sessions-events-stream" #(ma/sessions-events-stream % "s")
         "wait-for-idle-status" #(ma/wait-for-idle-status % "s" 300)
         "batches-results" #(batches/batches-results % "b")))

(deftest transport-and-codec-changed-by-assoc-are-checked-at-each-request ; ANT-40, R113
  (doseq [[option bad] {:http [5 false "PWSECRET" :kw {} {:url "PWSECRET"}]
                        :json [{} false "PWSECRET" {:read identity} {:read "PWSECRET" :write identity}]}
          value    bad
          [op call] every-way-to-send]
    (let [fetched (atom 0)
          source  (reify token/TokenSource (-token [_] (swap! fetched inc) "t") (-invalidate [_ _] false))
          {:keys [error requests slept]}
          ;; Loopback: without :http the built-in transport would be used.
          (run [(json-reply {})] {:api-key nil :credential-source source :base-url "http://127.0.0.1:1"} #(call (assoc % option value)))]
      (is (= [:tools.agents.anthropic.error/invalid-options option [] [] 0]
             [(err-type error) (:option (ex-data error)) requests slept @fetched])
          (str op " " option " " (pr-str value)))
      (is (not (leaks? error "PWSECRET"))))))

(deftest nil-transport-or-codec-on-a-client-is-the-built-in-one ; ANT-40, R116
  (doseq [[op call] every-way-to-send]
    ;; Nothing listens there: the built-in transport tried.
    (let [{:keys [error requests]} (run [(json-reply {})] {:base-url "http://127.0.0.1:1" :max-retries 0} #(call (assoc % :http nil)))]
      (is (= [:tools.agents.anthropic.error/api-connection []] [(err-type error) requests]) (str op " " error)))
    (let [{:keys [error requests]} (run [(json-reply {"status" "idle"})] {} #(call (assoc % :json nil)))]
      (is (= [nil 1] [error (count requests)]) op))))

(deftest token-is-taken-from-any-2xx-answer ; R85, R124
  (doseq [status [200 201 202 299]
          config [(oidc-config) oauth-config]
          :let [reply (fn [body] (constantly (assoc (json-reply body) :status status)))]]
    (testing (str status " " (get-in config ["authentication" "type"]))
      (let [dir (profile-dir config expired-creds)
            src (default-source dir (reply {"access_token" "NEW" "refresh_token" "ROTATED" "expires_in" 600}))]
        (is (= "NEW" (try (token/token! src) (catch Exception e (ex-message e)))))
        (is (= "NEW" (stored dir "access_token")))
        (when (= config oauth-config)
          (is (= "ROTATED" (stored dir "refresh_token")) "a used refresh token must not stay")))
      (let [e (thrown #(token/token! (default-source (profile-dir config expired-creds) (reply "{\"access_token\":\"NEWSECRET"))))]
        (is (= [:tools.agents.anthropic.error/token-exchange status] ((juxt :type :status) (ex-data e))))
        (is (not (leaks? e "NEWSECRET")) "a success that cannot be used is not quoted")))))

(deftest token-is-taken-from-a-2xx-answer-only ; C8, R85
  (doseq [status [nil 100 199 300 302 304 399]
          config [(oidc-config) oauth-config]]
    (let [src (default-source (profile-dir config expired-creds)
                              (constantly (assoc (json-reply {"access_token" "NEWSECRET" "refresh_token" "r" "expires_in" 600}) :status status)))
          e   (thrown #(token/token! src))]
      (is (= [:tools.agents.anthropic.error/token-exchange status] ((juxt :type :status) (ex-data e))) (pr-str status))
      (is (not (leaks? e "NEWSECRET"))))))

(deftest blank-frame-of-a-stream-is-skipped ; C9, R87
  (let [sse  (str "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"content\":[]}}\n\n"
                  "data:  \n\nevent: ping\ndata:\ndata:\n\nevent: error\ndata:  \n\n"
                  "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n")
        read (fn [open] (let [{:keys [value error]} (run [{:status 200 :headers {} :body sse}] {} #(into [] (open %)))]
                          (or error (mapv #(get % "type") value))))]
    (is (= ["message_start" "message_stop"] (read #(a/messages-stream % {}))))
    (is (= ["message_start" "message_stop"] (read #(ma/sessions-events-stream % "s"))))))

(deftest request-body-that-is-no-json-is-refused-before-any-request ; R67, and one spelling per field
  (doseq [body   [{:messages (java.io.ByteArrayInputStream. (byte-array 1))} (java.io.ByteArrayInputStream. (byte-array 1))
                  {:model "a" "model" "b"}]
          [op call] {"messages-create" #(a/messages-create %1 %2) "request!" #(a/request! %1 "t" {:path "/v1/x" :body %2})}]
    (let [{:keys [error requests]} (run [(json-reply {})] {} #(call % body))]
      (is (= [:tools.agents.anthropic.error/json-encode []] [(err-type error) requests]) (str op " " (type body))))))

(deftest interrupted-refresh-of-a-profile ; R24
  (let [dir (profile-dir oauth-config expired-creds)
        src (default-source dir (fn [_] (throw (InterruptedException. "stop"))))]
    (is (instance? InterruptedException (try (token/token! src) nil (catch Exception e e) (finally (Thread/interrupted)))))))
