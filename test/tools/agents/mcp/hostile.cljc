(ns tools.agents.mcp.hostile
  "A server whose handlers misbehave in every way the transports have to
   survive, for the tests in this directory, and a -main that serves it over
   stdio in a process of its own (`legacy` as argument for the older
   handshake)."
  (:require [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]
            [tools.agents.mcp.stdio :as stdio]))

(def marker "Text that is only in ex-data and must not reach a client." "MARK-7f3a")

(defn- recurse [n] (+ 1 (recurse (inc n))))

(def misbehaviour
  "What each handler does, by name. The same functions stand behind tools,
   resources, prompts and extension methods."
  {"assert"  (fn [] (assert false "nope"))
   "recurse" (fn [] (recurse 0))
   "boom"    (fn [] (throw (ex-info "kaboom" {:secret marker})))
   "nilmsg"  (fn [] (throw (ex-info nil {:secret marker})))
   "npe"     (fn [] (throw (NullPointerException.)))
   "date"    (fn [] {"content" [] "structuredContent" {"v" (java.util.Date. 0)}})
   "set"     (fn [] {"content" [] "structuredContent" {"v" #{1}}})
   "ratio"   (fn [] {"content" [] "structuredContent" {"v" 1/3}})
   "fn"      (fn [] {"content" [] "structuredContent" {"v" inc}})
   "lazy"    (fn [] {"content" (map (fn [_] (throw (ex-info "late" {:secret marker}))) [1])})})

(defn hostile-server
  ([] (hostile-server nil))
  ([overrides]
   (server/server
    (merge
     {:name "hostile"
      :logging? true
      :tools (into [{:name "echo" :handler (fn [_ args] (str (get args "m" "ok")))}
                    {:name "print" :handler (fn [_ _] (println "debug!") "printed")}
                    {:name "log-date" :handler (fn [ctx _] ((:log! ctx) "error" (java.util.Date. 0)) "logged")}]
                   (map (fn [[n f]] {:name n :handler (fn [_ _] (f))}))
                   misbehaviour)
      :resources (mapv (fn [[n f]] {:name n :uri (str "h://" n) :handler (fn [_ _] (f))}) misbehaviour)
      :prompts (mapv (fn [[n f]] {:name n :handler (fn [_ _] (f))}) misbehaviour)
      :completions (fn [_ ref _ _] ((get misbehaviour (get ref "name"))))
      :methods (into {} (map (fn [[n f]] [(str "x/" n) (fn [_ _] (f))])) misbehaviour)}
     overrides))))

(def full-meta (mcp/request-meta {:protocol-version mcp/latest-protocol-version :client-capabilities {}}))

(defn request
  "A complete request map."
  ([id method] (request id method nil))
  ([id method params] (mcp/request id method (assoc (or params {}) "_meta" full-meta))))

(defn requests
  "One request per way in to the handler called n."
  [n]
  {:tool       (request 1 "tools/call" {"name" n})
   :resource   (request 1 "resources/read" {"uri" (str "h://" n)})
   :prompt     (request 1 "prompts/get" {"name" n})
   :completion (request 1 "completion/complete" {"ref" {"type" "ref/prompt" "name" n} "argument" {"name" "a" "value" ""}})
   :method     (request 1 (str "x/" n))})

(defn -main [& [mode]]
  (stdio/serve! (hostile-server) {:legacy-handshake? (= "legacy" mode)
                                  :on-stop (fn [_] (stdio/log! "on-stop"))}))
