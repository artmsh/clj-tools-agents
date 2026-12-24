(ns tools.agents.mcp.server-rules-test
  "The rules of server/handle and of the client's loop that need many small
   cases: one table per rule."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [examples.mcp.everything :as everything]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.client :as client]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

(def ^:private ran "Names of the handlers that ran." (atom []))

(defn- running [n result] (fn [& _] (swap! ran conj n) (if (fn? result) (result) result)))

(defn- request
  ([method params] (request method params nil))
  ([method params meta] (mcp/request 1 method (assoc params "_meta" (merge (mcp/request-meta {}) meta)))))

(defn- outcome
  "The error code, or the result, of one message; and the handlers that ran."
  [srv message]
  (reset! ran [])
  (let [{:strs [error result]} (:response (server/handle srv message))]
    [(or (get error "code") result) @ran]))

(defn- failure [f]
  (try [:returned (f)] (catch Throwable e (or (:type (ex-data e)) (class e)))))

;; ---------------------------------------------------------------------------
;; Construction and discovery (MCP-1, 2)
;; ---------------------------------------------------------------------------

(def ^:private h (fn [& _] "x"))

(deftest a-server-that-cannot-work-is-not-built
  (let [tool {:name "a" :handler h} invalid :tools.agents.mcp.error/invalid-registration twice :tools.agents.mcp.error/duplicate-name
        options :tools.agents.mcp.error/invalid-options]
    (doseq [[expected config]
            [[invalid {:name nil}] [invalid {:name 5}]
             [invalid {:tools [{:handler h}]}] [invalid {:tools [{:name "a"}]}] [invalid {:tools [{:name "a" :handler 5}]}]
             [invalid {:resources [{:uri "x://1" :handler h}]}] [invalid {:resources [{:name "a" :uri "x://1"}]}]
             [invalid {:resource-templates [{:uri-template "x://{a}" :handler h}]}]
             [invalid {:resource-templates [{:name "a" :uri-template "x://{a}"}]}]
             [invalid {:resource-templates [{:name "a" :handler h}]}]
             [invalid {:prompts [{:handler h}]}] [invalid {:prompts [{:name "a"}]}]
             [twice {:tools [tool tool]}] [twice {:prompts [tool tool]}]
             [options {:json 5}] [options {:json {}}] [options {:json {:read h}}] [options {:json {:read h :write "x"}}]]]
      (is (= expected (failure #(server/server (merge {:name "s"} config)))) (pr-str config)))))

(deftest discover-names-what-is-registered
  (doseq [[config capabilities]
          [[{:tools [{:name "a" :handler h}]} {"tools" {}}]
           [{:resources [{:name "a" :uri "x://1" :handler h}]} {"resources" {}}]
           [{:resource-templates [{:name "a" :uri-template "x://{a}" :handler h}]} {"resources" {}}]
           [{:prompts [{:name "a" :handler h}] :prompts-list-changed? true} {"prompts" {"listChanged" true}}]
           [{:completions h :logging? true} {"completions" {} "logging" {}}]]
          :let [[result] (outcome (server/server (merge {:name "s"} config)) (request "server/discover" {}))]]
    (is (= capabilities (get result "capabilities")))
    (is (= ["2026-07-28"] (get result "supportedVersions")))
    (is (not (contains? result "instructions")))))

;; ---------------------------------------------------------------------------
;; What reaches a handler (MCP-10, 12, 33)
;; ---------------------------------------------------------------------------

(def ^:private strict
  (server/server {:name "s"
                  :tools [{:name "t" :handler (running :t "ok") :input-schema {"type" "object" "required" ["n"]}}]
                  :resources [{:name "r" :uri "x://r" :handler (running :r "body")}]
                  :prompts [{:name "p" :arguments [{:name "who" :required true} {:name "how"}] :handler (running :p "Hello")}]}))

(deftest a-bad-request-reaches-no-handler
  (let [call {"name" "t"}
        v mcp/meta-protocol-version c mcp/meta-client-caps]
    (doseq [[code message]
            [[-32602 (request "tools/call" {})] [-32602 (request "tools/call" {"name" 5})] [-32602 (request "tools/call" {"name" {"a" 1}})]
             [-32602 (request "tools/call" {"name" nil})] [-32602 (request "tools/call" {"name" "zzz"})]
             [-32602 (request "tools/call" {"name" "t" "arguments" "x"})]
             [-32602 (request "resources/read" {})] [-32602 (request "resources/read" {"uri" 5})] [-32602 (request "resources/read" {"uri" "x://no"})]
             [-32602 (request "prompts/get" {})] [-32602 (request "prompts/get" {"name" "zzz"})]
             [-32602 (request "prompts/get" {"name" "p"})] [-32602 (request "prompts/get" {"name" "p" "arguments" {"how" "x"}})]
             [-32602 (request "prompts/get" {"name" "p" "arguments" ["x"]})]
             [-32602 (request "tools/call" call {v 5})] [-32602 (request "tools/call" call {v nil})]
             [-32602 (request "tools/call" call {c []})] [-32602 (request "tools/call" call {c "x"})]
             [-32602 (mcp/request 1 "tools/call" call)] [-32602 (mcp/request 1 "tools/call" (assoc call "_meta" {v "2026-07-28"}))]
             [-32022 (request "tools/call" call {v "2025-06-18"})] [-32022 (request "tools/call" call {v "2099-01-01"})]
             [-32601 (request "tools/zap" call)] [-32601 (request "ping" {})] [-32601 (request "logging/setLevel" {"level" "debug"})]
             [-32601 (request "completion/complete" {"ref" {"type" "ref/prompt" "name" "p"} "argument" {"name" "who" "value" ""}})]]]
      (is (= [code []] (outcome strict message)) (pr-str message)))))

(deftest arguments-are-not-checked-against-the-schema
  (doseq [params [{"name" "t"} {"name" "t" "arguments" {}} {"name" "t" "arguments" {"n" "no number"}}]]
    (is (= [:t] (second (outcome strict (request "tools/call" params)))))))

(deftest a-prompt-handler-may-return-what-is-handy
  (let [message (mcp/user-message (mcp/text "Hello"))
        messages #(get (first (outcome (server/server {:name "s" :prompts [{:name "p" :handler (running :p %)}]})
                                       (request "prompts/get" {"name" "p"}))) "messages" :none)]
    (is (= [message] (messages "Hello") (messages [message]) (messages {"messages" [message]}))))
  (is (= [-32603 [:p]] (outcome (server/server {:name "s" :prompts [{:name "p" :handler (running :p 5)}]})
                                (request "prompts/get" {"name" "p"})))))

(deftest resource-contents-are-always-an-array
  (let [two [(mcp/text-contents "x://1" "a") (mcp/text-contents "x://1#b" "b")]
        read (fn [result]
               (first (outcome (server/server {:name "s" :resources [{:name "r" :uri "x://1" :handler (running :r result)}]
                                               :resource-templates [{:name "t" :uri-template "x://{id}" :handler (running :template "template")}]})
                               (request "resources/read" {"uri" "x://1"}))))]
    (doseq [[expected result] [[[(mcp/text-contents "x://1" "a")] "a"] [[(first two)] (first two)] [two two]]]
      (is (= expected (get (read result) "contents")))
      (is (= [0 "private"] ((juxt #(get % "ttlMs") #(get % "cacheScope")) (read result)))))
    (read "static")
    (is (= [:r] @ran) "a resource comes before a template that matches its URI too")
    (is (sequential? (get (read nil) "contents")))))

;; ---------------------------------------------------------------------------
;; Lists (MCP-20)
;; ---------------------------------------------------------------------------

(def ^:private kinds
  {:tools              ["tools/list" "tools" (fn [i] {:name (str i) :handler h})]
   :resources          ["resources/list" "resources" (fn [i] {:name (str i) :uri (str "x://" i) :handler h})]
   :resource-templates ["resources/templates/list" "resourceTemplates" (fn [i] {:name (str i) :uri-template (str "x://" i "/{a}") :handler h})]
   :prompts            ["prompts/list" "prompts" (fn [i] {:name (str i) :handler h})]})

(defn- walk
  "[names-of-page ...] along nextCursor, 20 pages at most."
  [srv method k]
  (loop [cursor nil pages []]
    (let [[result] (outcome srv (request method (if cursor {"cursor" cursor} {})))
          pages (conj pages (mapv #(get % "name") (get result k)))]
      (if (and (contains? result "nextCursor") (< (count pages) 20)) (recur (get result "nextCursor") pages) pages))))

(deftest a-walk-gives-every-item-once-and-in-order
  (doseq [[kind [method k item]] kinds
          n [0 1 2 3 4 5 6 7]
          size [3 {kind 3}]
          :let [names (mapv str (range n))]]
    (is (= (if (zero? n) [[]] (mapv vec (partition-all 3 names)))
           (walk (server/server {:name "s" kind (mapv item (range n)) :page-size size}) method k))
        (str method " " n " " size))))

(deftest a-cursor-nobody-gave-out-is-refused
  (doseq [[kind [method k item]] kinds
          :let [srv (server/server {:name "s" kind (mapv item (range 5)) :page-size 3})]]
    (doseq [bad ["" "o" "x1" "o-1" "o1 " " o1" "O3" "o999999999999999999999999" 7 {"a" 1} ["o3"] true]]
      (is (= -32602 (first (outcome srv (request method {"cursor" bad})))) (pr-str method bad)))
    (is (= 3 (count (get (first (outcome srv (request method {"cursor" nil}))) k))))))

;; ---------------------------------------------------------------------------
;; Many requests at once, progress (MCP-4, 25)
;; ---------------------------------------------------------------------------

(deftest parallel-calls-keep-to-themselves
  (let [srv (server/server {:name "s" :tools [{:name "t" :handler (fn [ctx args]
                                                                    ((:progress! ctx) 1)
                                                                    (Thread/yield)
                                                                    ((:progress! ctx) 2)
                                                                    (str (get args "n")))}]})
        call (fn [i] (server/handle srv (mcp/request i "tools/call" {"name" "t" "arguments" {"n" i} "_meta" (mcp/request-meta {:progress-token (str "p" i)})})))
        results (mapv (fn [t] (let [p (promise)]
                                (.start (Thread. (fn [] (deliver p (mapv (juxt identity call) (range (* 10 t) (* 10 (inc t))))))))
                                p))
                      (range 10))]
    (doseq [p results, [i {:keys [response notifications]}] (deref p 20000 [[:late nil]])]
      (is (= [i (str i)] [(get response "id") (mcp/output-text (get response "result"))]))
      (is (= [[(str "p" i) 1] [(str "p" i) 2]]
             (mapv (juxt #(get-in % ["params" "progressToken"]) #(get-in % ["params" "progress"])) notifications))))))

(deftest progress-is-on-the-wire-while-the-tool-still-runs
  (doseq [[token expected] [["p" 1] [0 1] [nil 0]]]
    (let [written (atom []) during (atom nil)
          srv (server/server {:name "s" :tools [{:name "t" :handler (fn [ctx _] ((:progress! ctx) 1) (reset! during @written) "x")}]})]
      (stdio/handle-message! (stdio/connection srv {:write-fn #(swap! written conj (mcp/read-json %))})
                             (request "tools/call" {"name" "t"} (when (some? token) {"progressToken" token})))
      (is (= (repeat expected token) (map #(get-in % ["params" "progressToken"]) @during)))
      (is (= (inc expected) (count @written))))))

;; ---------------------------------------------------------------------------
;; Input requests (MCP-34, 39, 41)
;; ---------------------------------------------------------------------------

(defn- asking
  "A server whose handlers ask for input until (enough? ctx), then say what
   they were sent."
  [enough? ask]
  (let [f (fn [ctx & _] (if (enough? ctx) (pr-str [(:request-state ctx) (:input-responses ctx)]) (ask)))]
    (server/server {:name "s" :tools [{:name "t" :handler f}] :resources [{:name "r" :uri "x://r" :handler f}] :prompts [{:name "p" :handler f}]})))

(def ^:private roots (mcp/input-required {:input-requests {"k" (mcp/list-roots)} :request-state "s1"}))
(def ^:private ways
  {"tools/call" [{"name" "t"} #(mcp/output-text %)]
   "resources/read" [{"uri" "x://r"} #(get-in % ["contents" 0 "text"])]
   "prompts/get" [{"name" "p"} #(get-in % ["messages" 0 "content" "text"])]})

(deftest every-kind-of-handler-can-ask-for-input
  (let [srv (asking :request-state (constantly roots)) caps {mcp/meta-client-caps {"roots" {}}}]
    (doseq [[method [params text]] ways]
      (testing method
        (let [[asked] (outcome srv (request method params caps))]
          (is (= ["input_required" "s1" ["k"]] [(get asked "resultType") (get asked "requestState") (keys (get asked "inputRequests"))])))
        (testing "state and answers arrive as they were sent, also changed ones and unknown keys"
          (doseq [[state answers] [["s1" {"k" {"roots" []}}] ["changed" {"other" 5}] ["s1" {}] ["s1" "text"] ["s1" [1 {"k" 2}]]]]
            (is (= (pr-str [state answers])
                   (text (first (outcome srv (request method (assoc params "requestState" state "inputResponses" answers) caps))))))))))))

(deftest a-request-for-nothing-is-answered-as-the-failure-it-is
  (is (= :tools.agents.mcp.error/invalid-input-required (failure #(mcp/input-required {}))))
  (let [srv (asking (constantly false) #(mcp/input-required {}))]
    (is (true? (get-in (outcome srv (request "tools/call" {"name" "t"})) [0 "isError"])))
    (is (= -32603 (first (outcome srv (request "prompts/get" {"name" "p"})))))))

(defn- looped
  "A client in front of srv, and the requests it sent."
  [srv opts]
  (let [sent (atom [])]
    [(client/client (merge {:name "c" :send! (fn [m] (swap! sent conj m) (:response (server/handle srv m)))} opts)) sent]))

(deftest the-client-answers-as-many-rounds-as-it-was-told
  (doseq [[opts rounds] [[{} 5] [{:max-rounds 2} 2] [{:max-rounds 0} 0]]]
    (let [answered (atom 0)
          [c sent] (looped (asking (constantly false) (constantly roots))
                           (merge {:capabilities {"roots" {}} :input-handlers {"roots/list" (fn [_] (swap! answered inc) {"roots" []})}} opts))]
      (is (= :tools.agents.mcp.error/mrtr-exhausted (failure #(client/call-tool! c "t"))))
      (is (= [rounds (inc rounds)] [@answered (count @sent)])))))

(deftest state-goes-back-only-when-the-last-answer-had-one
  (let [answers (atom [{:input-requests {"k" (mcp/list-roots)} :request-state "s1"} {:input-requests {"k" (mcp/list-roots)}} nil])
        srv (server/server {:name "s" :tools [{:name "t" :handler (fn [_ args]
                                                                    (let [[a] @answers] (swap! answers rest) (if a (mcp/input-required a) (get args "m"))))}]})
        [c sent] (looped srv {:capabilities {"roots" {}} :input-handlers {"roots/list" (fn [_] {"roots" []})}})]
    (is (= "mine" (mcp/output-text (client/call-tool! c "t" {"m" "mine"}))))
    (is (= [nil "s1" nil] (map #(get-in % ["params" "requestState"]) @sent)))
    (is (= [false true false] (map #(contains? (get % "params") "requestState") @sent)))
    (is (every? #(= {"m" "mine"} (get-in % ["params" "arguments"])) @sent))
    (is (= 3 (count (distinct (map #(get % "id") @sent)))))))

(deftest a-request-the-client-cannot-answer-is-not-repeated
  (doseq [[expected opts] [[:tools.agents.mcp.error/undeclared-input-request {}]
                           [:tools.agents.mcp.error/no-input-handler {:capabilities {"roots" {}}}]]]
    (let [asked (atom 0) handled (atom 0)
          c (client/client (merge {:name "c" :send! (fn [m] (swap! asked inc) (mcp/result-response (get m "id") roots))
                                   :input-handlers {"sampling/createMessage" (fn [_] (swap! handled inc) {})}} opts))]
      (is (= expected (failure #(client/call-tool! c "t"))))
      (is (= [1 0] [@asked @handled])))))

;; ---------------------------------------------------------------------------
;; What the client makes of an answer (MCP-89, 93)
;; ---------------------------------------------------------------------------

(deftest a-tool-error-is-a-result-and-a-broken-answer-is-not
  (let [answer (fn [m] (client/client {:name "c" :send! (fn [req] (if (map? m) (merge {"jsonrpc" "2.0" "id" (get req "id")} m) m))}))
        failed {"content" [] "isError" true}]
    (is (= [:returned (assoc failed "resultType" "complete")] (failure #(client/call-tool! (answer {"result" failed}) "t"))))
    (doseq [m [{} [] "x" 5 {"result" [1]} {"result" "x"} {"result" nil}]]
      (is (= :tools.agents.mcp.error/protocol-violation (failure #(client/call-tool! (answer m) "t"))) (pr-str m)))
    (doseq [m [{"error" {}} {"error" {"message" "x"}} {"error" {"code" -1}} {"error" "x"}]]
      (is (= "tools.agents.mcp.error" (some-> (failure #(client/call-tool! (answer m) "t")) namespace)) (pr-str m)))))

(deftest a-probe-that-gets-nothing-means-an-older-server
  (doseq [send! [(fn [_] nil) (fn [_] (throw (java.io.IOException. "gone"))) (fn [m] (mcp/error-response (get m "id") -32601 "no"))]]
    (is (= :legacy (:era (client/probe! (client/client {:name "c" :send! send!})))))))

;; ---------------------------------------------------------------------------
;; Streams and the older handshake on one connection (MCP-47, 63, 64)
;; ---------------------------------------------------------------------------

(defn- over-stdio
  "The answers of srv to messages on one connection."
  [srv handle-line! messages]
  (let [written (atom [])
        conn (stdio/connection srv {:write-fn #(swap! written conj (mcp/read-json %))})]
    (doseq [m messages] (handle-line! conn (mcp/write-json m)))
    [@written conn]))

(deftest a-cancellation-that-names-no-stream-changes-nothing
  (let [srv (server/server {:name "s" :tools [{:name "t" :handler h}] :tools-list-changed? true})]
    (doseq [params [{} {"requestId" 99} {"requestId" nil} {"requestId" "1"}]]
      (let [[written conn] (over-stdio srv stdio/handle-line!
                                       [(request "subscriptions/listen" {"notifications" {"toolsListChanged" true}})
                                        (mcp/notification "notifications/cancelled" params)])]
        (is (= 1 (count written)))
        (is (= 1 (stdio/notify! conn mcp/tools-list-changed-notification)) (pr-str params))))))

(deftest a-ping-returns-its-id
  (doseq [id [0 "a" 9 -1 ""]]
    (is (= [{"jsonrpc" "2.0" "id" id "result" {}}]
           (first (over-stdio strict stdio/handle-line-legacy! [{"jsonrpc" "2.0" "id" id "method" "ping"}]))))))

(deftest a-modern-client-is-served-the-same-with-and-without-the-older-handshake
  (let [messages [(request "server/discover" {}) (request "tools/list" {}) (request "tools/call" {"name" "t"})
                  (request "resources/read" {"uri" "x://r"}) (request "prompts/get" {"name" "p" "arguments" {"who" "me"}})
                  (request "subscriptions/listen" {"notifications" {}}) (request "tools/call" {"name" "t"} {mcp/meta-protocol-version "2025-06-18"})
                  (mcp/notification "notifications/initialized")]]
    (is (= (first (over-stdio strict stdio/handle-line! messages))
           (first (over-stdio strict stdio/handle-line-legacy! messages))))))

(deftest an-older-session-reaches-everything-it-was-told-of
  (let [srv (everything/everything-server {})
        classic (fn [id method params] {"jsonrpc" "2.0" "id" id "method" method "params" params})
        session [(classic 0 "initialize" {"protocolVersion" "2025-06-18" "capabilities" {} "clientInfo" {"name" "old" "version" "1"}})
                 {"jsonrpc" "2.0" "method" "notifications/initialized"}
                 (classic 1 "tools/list" {}) (classic 2 "resources/list" {}) (classic 3 "resources/templates/list" {}) (classic 4 "prompts/list" {})
                 (classic 5 "resources/read" {"uri" "demo://resource/dynamic/text/1"})
                 (classic 6 "prompts/get" {"name" "simple-prompt"})
                 (classic 7 "completion/complete" {"ref" {"type" "ref/prompt" "name" "completable-prompt"} "argument" {"name" "department" "value" "E"}})
                 (classic 8 "tools/call" {"name" "echo" "arguments" {"message" "hi"} "_meta" {"progressToken" 1}})
                 (classic 9 "logging/setLevel" {"level" "debug"}) (classic 10 "resources/subscribe" {"uri" "x://1"})]
        [answers] (over-stdio srv stdio/handle-line-legacy! (map #(if (= {} (get % "params")) (dissoc % "params") %) session))
        by-id (into {} (map (juxt #(get % "id") identity)) answers)]
    (is (= (range 11) (map #(get % "id") answers)) "nothing answers the notification")
    (is (= #{"tools" "resources" "prompts" "completions"} (set (keys (get-in by-id [0 "result" "capabilities"])))))
    (is (= [16 10 3 4] [(count (get-in by-id [1 "result" "tools"])) (count (get-in by-id [2 "result" "resources"]))
                        (count (get-in by-id [3 "result" "resourceTemplates"])) (count (get-in by-id [4 "result" "prompts"]))]))
    (doseq [id (range 9)] (is (contains? (by-id id) "result") (pr-str (by-id id))))
    (doseq [id [9 10]] (is (= -32601 (get-in by-id [id "error" "code"]))))
    (is (str/includes? (mcp/output-text (get (by-id 8) "result")) "hi"))))
