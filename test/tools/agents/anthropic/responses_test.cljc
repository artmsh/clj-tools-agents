(ns tools.agents.anthropic.responses-test
  "What the client sends as headers and what it makes of odd but well-formed
   answers. Injected :http fn."
  (:require [clojure.test :refer [deftest is testing]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.batches :as batches]
            [tools.agents.anthropic.support :refer [err-type json-reply recorder thrown]]))

(defn- client-with
  "[client requests] over a transport that answers with reply, a map."
  ([reply] (client-with reply {:api-key "k"}))
  ([reply opts]
   (let [[http requests] (recorder (constantly reply))]
     [(a/client (merge {:http http :base-url "https://x.example" :max-retries 0} opts)) requests])))

;; ---------------------------------------------------------------------------
;; 2xx bodies of the wrong shape
;; ---------------------------------------------------------------------------

(def ^:private object-operations
  {"messages-create"   #(a/messages-create % {})
   "count-tokens"      #(a/count-tokens % {})
   "models-list"       a/models-list
   "models-list-all"   #(doall (a/models-list-all %))
   "models-retrieve"   #(a/models-retrieve % "m")
   "batches-create"    #(batches/batches-create % {})
   "batches-retrieve"  #(batches/batches-retrieve % "b")
   "batches-list"      batches/batches-list
   "batches-list-all"  #(doall (batches/batches-list-all %))
   "agents-retrieve"   #(ma/agents-retrieve % "a")
   "agents-list-all"   #(doall (ma/agents-list-all %))
   "environments-list" ma/environments-list
   "environments-list-all" #(doall (ma/environments-list-all %))
   "sessions-create"   #(ma/sessions-create % {})
   "events-list"       #(ma/sessions-events-list % "s")
   "events-list-all"   #(doall (ma/sessions-events-list-all % "s"))
   "send-message"      #(ma/send-message % "s" "hi")
   "vaults-retrieve"   #(ma/vaults-retrieve % "v")
   "vaults-list-all"   #(doall (ma/vaults-list-all %))
   "wait-for-idle"     #(ma/wait-for-idle-status % "s")})

(deftest body-that-is-no-object-is-an-invalid-response
  (doseq [[op call] object-operations
          body      ["null" "5" "\"ok\"" "true" "[]" "[{}]"]]
    (testing (str op " " body)
      (let [[client requests] (client-with (json-reply body))
            e (thrown #(call client))]
        (is (= [:tools.agents.anthropic.error/invalid-response 200 body] ((juxt :type :status :body) (ex-data e))))
        (is (= 1 (count @requests)) "not retried")))))

(deftest page-whose-data-is-no-list-is-an-invalid-response
  (doseq [op   ["models-list-all" "batches-list-all" "agents-list-all" "environments-list-all" "events-list-all"
                "vaults-list-all"]
          body ["{\"data\":5}" "{\"data\":{\"a\":1}}" "{\"data\":\"x\"}"]]
    (is (= :tools.agents.anthropic.error/invalid-response
           (err-type (thrown #((object-operations op) (first (client-with (json-reply body)))))))
        (str op " " body)))
  (is (= [] (ma/sessions-events-list-all (first (client-with (json-reply {}))) "s")) "absent is empty"))

(deftest request!-returns-whatever-json-came
  (doseq [[body value] {"null" nil "5" 5 "\"ok\"" "ok" "true" true "[1]" [1] "{\"a\":1}" {"a" 1}}]
    (is (= value (a/request! (first (client-with (json-reply body))) "t" {:path "/v1/x"})) body)))

;; ---------------------------------------------------------------------------
;; Headers
;; ---------------------------------------------------------------------------

(def ^:private managed "managed-agents-2026-04-01")
(def ^:private oauth "oauth-2025-04-20")

(deftest beta-flags-are-joined-and-sent-once
  (doseq [[opts headers expected]
          [[{:api-key "k"} {"anthropic-beta" "mine"} (str managed ",mine")]
           [{:api-key "k"} {"Anthropic-Beta" "mine"} (str managed ",mine")]
           [{:auth-token "t"} {"anthropic-beta" "mine"} (str oauth "," managed ",mine")]
           [{:auth-token "t" :betas ["b1"]} {"anthropic-beta" (str "mine, b1," managed)} (str oauth ",b1," managed ",mine")]
           [{:auth-token "t" :betas [oauth "b1" "b1"]} nil (str oauth ",b1," managed)]
           [{:api-key "k"} {"anthropic-beta" ""} managed]]]
    (testing (pr-str opts headers)
      (let [[client requests] (client-with (json-reply {}) (merge {:api-key nil} opts))]
        (ma/vaults-retrieve client "v" {:headers headers})
        (is (= [expected] (keep (fn [[k v]] (when (= "anthropic-beta" (.toLowerCase ^String k)) v))
                                (:headers (first @requests)))))))))

(deftest extra-header-replaces-the-generated-one-in-any-case
  (let [[client requests] (client-with (json-reply {}))]
    (a/request! client "t" {:path "/v1/x" :headers {"Anthropic-Version" "2099-01-01" "x-extra" "1"}})
    (is (= {"anthropic-version" "2099-01-01" "x-extra" "1" "x-api-key" "k" "content-type" "application/json"}
           (:headers (first @requests))))))

(deftest request-id-sent-twice-is-the-first
  (let [[client] (client-with (assoc (json-reply {}) :headers {"request-id" ["r1" "r2"]}))]
    (is (= "r1" (a/request-id (a/messages-create client {}))))))
