(ns tools.agents.mcp.stdio
  "The stdio transport: one newline-delimited JSON-RPC message per line over
   a process's standard streams.

   THE SERVER HALF IS PORTABLE WITH NO LEAF AT ALL. It needs `read-line`,
   `println`, `*err*` and `flush`, every one of which is plain clojure.core
   on JVM Clojure and Babashka alike.

   THE CLIENT HALF LAUNCHES A SUBPROCESS via java.lang.ProcessBuilder, which
   both runtimes provide.

   FRAMING RULES THIS ENFORCES (specification/2026-07-28/basic/transports/stdio):

     - One message per line, and messages MUST NOT contain embedded newlines.
       `mcp/write-json` escapes every control character below 0x20, so no
       tool output can break the framing.
     - The server MUST NOT write anything to stdout that is not a valid MCP
       message. `log!` below is the sanctioned way to print — it writes to
       stderr, which the spec explicitly permits and which the client SHOULD
       NOT read as an error signal. This is the Clojure equivalent of the
       Python tutorial's 'never call print() in a STDIO server'.
     - The server MUST NOT write JSON-RPC *requests* to stdout. It cannot:
       nothing in tools.agents.mcp.server constructs one. Server-to-client
       interactions leave as InputRequiredResult replies.
     - The server SHOULD exit promptly when stdin reaches EOF. `serve!`
       returns at that point, and a script that called it then ends.
     - Notifications for a `subscriptions/listen` stream share the one
       channel with everything else, so each carries
       `io.modelcontextprotocol/subscriptionId`; `notify!` tags them.

   HANDLERS ON THE CLIENT SIDE. `connect!` runs `:on-notification` for one
   message at a time, in the order of the messages, on whichever thread waits
   in `:send!`. An answer is returned only after the handlers of all messages
   before it. So that a handler may use the transport itself, a `:send!` from
   inside a handler does not wait for that handler:

     - It gets its answer as soon as that is there. Messages behind the one
       being handled stay queued meanwhile, also those before the answer: they
       are handled when the handler is done. That holds on the handler's own
       thread and on a `future` it starts (bindings are conveyed), not on a
       bare `Thread.`.
     - Handlers on two threads do not meet, as there is one at a time. But a
       handler that waits for a request that a thread outside sent waits for
       ever, because that answer waits for the handler. The same goes for two
       transports whose handlers wait for each other, and for a
       `subscriptions/listen` sent by a handler, which holds up all others.
     - A handler that throws, or is interrupted, ends the `:send!` on whose
       thread it ran with that exception. The next message goes to another
       waiting thread, or waits for the next `:send!`.
     - `:close!` from a handler ends the server and returns; every `:send!`
       returns nil, the handler's own once the handler is done, and what is
       still queued is dropped. `client/cancel!` likewise, for one request.

   LEGACY-CLIENT COMPATIBILITY, opt-in via `serve!`'s `:legacy-handshake?`:
   `server/handle` implements only revision 2026-07-28 (SEP-2575), which
   removed the `initialize` handshake and protocol-level sessions entirely.
   A client still speaking an earlier revision's classic handshake gets a
   flat 32602 from `server/handle` on its very first message, since that
   revision's `initialize` request has no `_meta` at all. See
   `handle-line-legacy!` for what this mode adds, and its docstring for
   which real client this was found against."

  (:require [clojure.string :as str]
            [tools.agents.mcp :as mcp]
            [tools.agents.mcp.server :as server]))

;; ---------------------------------------------------------------------------
;; Output
;; ---------------------------------------------------------------------------

(defn log!
  "Write a line to stderr. THE ONLY safe way for a stdio server to print.
   Anything on stdout that is not an MCP message corrupts the stream."
  [& parts]
  (binding [*out* *err*]
    (println (apply str parts))
    (flush)))

(defn- write-line!
  "Write one framed message. Serialized against concurrent writers, because a
   `subscriptions/listen` stream is pushed from another thread while request
   handling writes from this one, and two interleaved half-lines are two
   corrupt messages. `out` is the stdout the connection was made with, since
   `*out*` is stderr while a handler runs.

   System/out keeps a write error to itself, so it is asked for one: a server
   whose client no longer reads has to end. (A StringWriter, as from
   with-out-str, is not the process's stdout.)"
  [lock out s]
  (locking lock
    (binding [*out* out]
      (println s)
      (flush))
    (when (and (not (instance? java.io.StringWriter out)) (.checkError System/out))
      (throw (java.io.IOException. "stdout is closed")))))

;; ---------------------------------------------------------------------------
;; Connection
;; ---------------------------------------------------------------------------

(defn connection
  "A stdio connection. Holds no protocol state — the protocol is stateless —
   only the bookkeeping the TRANSPORT genuinely owns: which
   `subscriptions/listen` streams are currently open on this process's
   stdout, and the lock that keeps concurrent writes from interleaving and
   a change notification from passing the acknowledgment or the cancellation
   of its stream. Messages go to the `*out*` of the thread that makes the connection."
  ([srv] (connection srv nil))
  ([srv {:keys [write-fn]}]
   (let [lock (Object.)
         out *out*
         write! (or write-fn (fn [s] (write-line! lock out s)))]
     {:server srv
      :lock lock
      :subscriptions (atom {})
      :write! write!
      :send! (let [write (:write (mcp/codec-of srv))]
               (fn [msg] (write! (write msg))))})))

(defn notify!
  "Push a change notification to every open subscription that opted into its
   type. Returns how many streams it went to.

   This is what a server calls from its own thread when something actually
   changes — a tool list edit, a resource update. It is deliberately the only
   way notifications reach a listen stream: `notifications/progress` and
   `notifications/message` are request-scoped and the spec forbids delivering
   them here, so they never pass through this function.

   Safe from any thread. A stream gets every change notified after its
   acknowledgment, once, and none after its cancellation was handled."
  [conn notification]
  (let [lock (:lock conn)]
    (locking lock
      (let [tagged (keep (fn [sub] (server/subscription-notification sub notification))
                         (vals @(:subscriptions conn)))]
        (doseq [n tagged] ((:send! conn) n))
        (count tagged)))))

(defn close-subscriptions!
  "End every open subscription gracefully — the server SHOULD answer the
   original `subscriptions/listen` request before the stream goes away, so
   the client can tell a clean close from a dropped transport."
  [conn]
  (let [lock (:lock conn)]
    (locking lock
      (let [ids (keys @(:subscriptions conn))]
        (reset! (:subscriptions conn) {})
        (doseq [id ids]
          ((:send! conn) (server/close-subscription id)))))))

(defn- send-response!
  "Write a response. One that JSON cannot hold (a handler returned a Date, a
   set, ...) goes out as -32603 with the same id, so every request is
   answered; the details go to stderr, because they may quote the value.
   Returns what was sent."
  [conn response]
  (let [encode (:write (mcp/codec-of (:server conn)))
        [sent line] (try [response (encode response)]
                         (catch Throwable t
                           (log! "tools.agents.mcp.stdio: a response cannot be encoded: " (mcp/throwable-text t))
                           ;; the built-in codec: the server's own may be what failed
                           (let [e (mcp/error-response (get response "id") mcp/internal-error
                                                       "Internal error: the result cannot be encoded as JSON")]
                             [e (mcp/write-json e)])))]
    ((:write! conn) line)
    sent))

(defn- dispatch! [conn message]
  (let [lock (:lock conn)
        ;; :emit! flushes each notification as it is produced rather than
        ;; after the handler returns, which is what makes progress reporting
        ;; on a long-running tool actually progressive.
        res (server/handle (:server conn) message {:emit! (:send! conn)})]
    (when-let [sub (:subscription res)]
      (swap! (:subscriptions conn) assoc (:id sub) sub))
    (when-let [cancelled (:cancelled res)]
      ;; On stdio, notifications/cancelled is also how a client closes a
      ;; subscription stream: it references the listen request's id.
      (locking lock
        (swap! (:subscriptions conn) dissoc (:request-id cancelled))))
    (if-let [r (:response res)]
      (assoc res :response (send-response! conn r))
      res)))

(defn- listen!
  "Acknowledge a stream and register it under one lock, so that a change made
   as soon as the client has the acknowledgment reaches it. The id of an open
   stream cannot name a second one: the client could not tell them apart."
  [conn message]
  (let [lock (:lock conn)
        id (get message "id")]
    (locking lock
      (if (contains? @(:subscriptions conn) id)
        {:response (send-response! conn (mcp/error-response id mcp/invalid-request
                                                            "A subscriptions/listen stream with this id is open"))
         :notifications []}
        (dispatch! conn message)))))

(defn handle-message!
  "Dispatch one already-parsed message and write everything it produced.
   Returns the `handle` result map, so a caller can inspect it in a test
   without going anywhere near a real process.

   `*out*` is bound to `*err*` while the handler runs and its result is
   encoded, so its `println` cannot land between the messages. A thread made
   with `Thread.` does not see that binding: use `log!` there."
  [conn message]
  (binding [*out* *err*]
    (if (and (map? message) (= "subscriptions/listen" (get message "method")))
      (listen! conn message)
      (dispatch! conn message))))

(defn- parse-line
  "[message nil], or [nil throwable] for a line the codec cannot read. Catches
   Throwable: nesting that exhausts the stack is a bad line too."
  [conn line]
  (try
    [((:read (mcp/codec-of (:server conn))) line) nil]
    (catch Throwable t [nil t])))

(defn- answer-parse-error! [conn t]
  (send-response! conn (mcp/error-response nil mcp/parse-error
                                           (str "Parse error: " (mcp/throwable-text t))))
  {:response nil :notifications [] :parse-error t})

(defn handle-line!
  "Parse one line of the framing and dispatch it. A line that is not valid
   JSON gets a -32700 response without an `id` member: the id cannot be read,
   and the MCP schema has no null id."
  [conn line]
  (let [[message bad] (parse-line conn line)]
    (if bad
      (answer-parse-error! conn bad)
      (handle-message! conn message))))

;; ---------------------------------------------------------------------------
;; Legacy-handshake compatibility (opt-in)
;; ---------------------------------------------------------------------------

(def legacy-protocol-versions
  "The revisions that begin with `initialize`, newest first."
  ["2025-11-25" "2025-06-18" "2025-03-26" "2024-11-05"])

(defn legacy-initialize-response
  "A classic (pre-2026-07-28) InitializeResult for `srv`, answering `parsed`
   (an already-`mcp/read-json`'d `initialize` request).

   `protocolVersion` is the one the client asked for when it is one of
   `legacy-protocol-versions`, else the newest of them, which the client may
   accept or not. `capabilities` names what is registered, without
   `listChanged`, `subscribe` and `logging`: they need `subscriptions/listen`
   or a per-request log level, which those revisions do not have.
   `serverInfo` and `instructions` are the ones `server/handle` advertises."
  [srv id parsed]
  (let [requested (get-in parsed ["params" "protocolVersion"])]
    {"jsonrpc" mcp/jsonrpc-version
     "id" id
     "result" (mcp/prune
               {"protocolVersion" (or (some #{requested} legacy-protocol-versions)
                                      (first legacy-protocol-versions))
                "capabilities" (into {} (map (fn [k] [k {}]))
                                     (keys (select-keys (server/capabilities srv)
                                                        ["tools" "resources" "prompts" "completions"])))
                "serverInfo" (:info srv)
                "instructions" (:instructions srv)})}))

(defn legacy-stamp-meta
  "Fill in the two `_meta` fields `server/handle` requires (mcp.cljc's
   `request-meta`, minimal form: `io.modelcontextprotocol/protocolVersion`
   and `io.modelcontextprotocol/clientCapabilities`) on an already-parsed
   request, leaving every other `_meta` key untouched.

   Repairs per-field rather than replacing the whole `_meta` wholesale: a
   legacy client's `tools/call` typically DOES carry its own `_meta` (a
   `progressToken`) while never sending either field this revision
   requires, so an all-or-nothing 'stamp only if `_meta` is entirely
   absent' guard would stamp nothing on exactly the requests that need it —
   and clobbering the whole map instead would silently drop
   `progressToken`, which `server/handle` correlates progress
   notifications by.

   For a request whose `params` and `_meta` are objects or absent (see
   `server/envelope-error`)."
  [parsed]
  (update parsed "params"
          (fn [params]
            (let [params (or params {})
                  m (or (get params "_meta") {})]
              (assoc params "_meta"
                     (cond-> m
                       (not (string? (get m mcp/meta-protocol-version)))
                       (assoc mcp/meta-protocol-version mcp/latest-protocol-version)

                       (not (map? (get m mcp/meta-client-caps)))
                       (assoc mcp/meta-client-caps {})))))))

(defn handle-line-legacy!
  "`handle-line!`, plus the two things a classic (pre-2026-07-28) client
   needs that revision 2026-07-28 removed:

     - `initialize` is answered locally with `legacy-initialize-response`
       rather than reaching `server/handle`, which has no method for it at
       all (SEP-2575 removed the handshake outright).
     - `ping` gets an empty result. `server/handle` has no `\"ping\"`
       method — the stateless revision has no session to keep alive — but a
       legacy client's keepalive MUST get a prompt response or it may drop
       the connection mid-session; that failure mode is invisible to a
       startup-time smoke test since it only shows up minutes into a real
       session.

   Every other request is stamped with `legacy-stamp-meta` (the required
   `_meta` a legacy client never sends) and handed to `handle-message!`
   exactly as `handle-line!` would. Notifications, `notifications/initialized`
   among them, and messages of the wrong shape go there as they are: the first
   get no answer, the second the same errors as from `handle-line!`."
  [conn line]
  (let [srv (:server conn)
        [message bad] (parse-line conn line)]
    (cond
      bad
      (answer-parse-error! conn bad)

      (or (server/envelope-error message) (mcp/notification? message))
      (handle-message! conn message)

      (= "initialize" (get message "method"))
      {:response (send-response! conn (legacy-initialize-response srv (get message "id") message))
       :notifications []}

      (= "ping" (get message "method"))
      {:response (send-response! conn {"jsonrpc" mcp/jsonrpc-version "id" (get message "id") "result" {}})
       :notifications []}

      :else
      (handle-message! conn (legacy-stamp-meta message)))))

;; ---------------------------------------------------------------------------
;; Server loop
;; ---------------------------------------------------------------------------

(defn serve!
  "Run the server on stdin/stdout until EOF. Blocks.

   `:on-start` is called once with the connection before the loop begins —
   that is where a server spawns whatever thread pushes `notify!` updates.
   `:on-stop` is called once after EOF, or when a message cannot be written
   because the client is gone, before the graceful close of any open
   subscription.

   One message is handled at a time, in the order they arrive: a tool that
   takes long keeps the next request waiting, and a cancellation is read only
   after it.

   Blank lines are skipped rather than answered with a parse error: they are
   framing noise, not messages, and answering one would put a response on
   the wire that no request asked for.

   `:legacy-handshake?` (default false) routes each line through
   `handle-line-legacy!` instead of `handle-line!` — opt into this when the
   client on the other end still speaks the pre-2026-07-28 `initialize`
   handshake, which this library's `server/handle` does not implement at
   all (see `handle-line-legacy!`'s docstring). Concretely: as of this
   writing, every general-purpose MCP client this library has been tested
   against (Claude Code's own) still needs this — `server/handle` alone
   32602s such a client's very first message. Leave it off for a
   revision-2026-07-28-native client, or a test harness driving the server
   directly through JSON that already carries `_meta`."
  ([srv] (serve! srv nil))
  ([srv {:keys [on-start on-stop conn legacy-handshake?]}]
   (let [conn (or conn (connection srv))
         handle-line! (if legacy-handshake? handle-line-legacy! handle-line!)]
     ;; stdout belongs to the messages: whatever :on-start, :on-stop or a
     ;; handler prints goes to stderr.
     (binding [*out* *err*]
       (when on-start (on-start conn))
       (try
         (try
           (loop []
             (let [line (read-line)]
               (cond
                 (nil? line) nil                       ;; EOF — exit promptly
                 (= "" (str/trim line)) (recur)
                 :else (do (handle-line! conn line) (recur)))))
           ;; Whatever a message or a handler does wrong has been answered:
           ;; what gets here is a write that failed.
           (catch java.io.IOException e
             (log! "tools.agents.mcp.stdio: the client is gone: " (mcp/throwable-text e))))
         (finally
           (try
             (when on-stop (on-stop conn))
             (finally
               (try
                 (close-subscriptions! conn)
                 (catch java.io.IOException _ nil)))))))
     conn)))

;; ---------------------------------------------------------------------------
;; Client side — launches the server as a subprocess (JVM Clojure / Babashka)
;; ---------------------------------------------------------------------------

(def default-close-timeout-ms
  "Default `:close-timeout-ms` of `connect!`."
  2000)

(def ^:private max-unread
  "How many notifications the reader keeps for a caller that does not wait at
   the moment. Then it stops reading, and the pipe fills, until one does."
  1024)

(defn- daemon!
  "Run f on a DAEMON thread, not `future`: clojure.core/future runs on the
   agent send-off pool, whose non-daemon threads keep a JVM alive for a full
   minute after main returns. A transport must not hold its host open."
  [f]
  (doto (Thread. ^Runnable f) (.setDaemon true) (.start)))

(defn- invalid-connect-option! [option problem]
  (throw (ex-info (str "tools.agents.mcp.stdio/connect!: " problem)
                  {:type :tools.agents.mcp.error/invalid-options :option option})))

(defn- transport-error
  ([problem request] (transport-error problem request nil))
  ([problem request cause]
   (ex-info (str "tools.agents.mcp.stdio: " problem)
            {:type :tools.agents.mcp.error/transport :request request}
            cause)))

(defn- start-process ^Process [command env]
  (when-not (and (sequential? command) (seq command) (every? string? command))
    (invalid-connect-option! :command "the command must be a non-empty vector of strings"))
  (let [pb (java.lang.ProcessBuilder. ^java.util.List (vec command))]
    (when (seq env)
      (let [m (.environment pb)]
        (doseq [[k v] env] (.put m (str (if (keyword? k) (name k) k)) (str v)))))
    (try (.start pb)
         (catch java.io.IOException e
           (throw (transport-error (str "the server cannot be started: " (ex-message e)) nil e))))))

(defn- end-process!
  "Ends proc as the specification asks: wait for it, SIGTERM, wait, SIGKILL.
   The signals go to everything it started as well. Its exit code."
  [^Process proc timeout-ms]
  (let [exited? (fn [] (.waitFor proc (long timeout-ms) java.util.concurrent.TimeUnit/MILLISECONDS))]
    (when-not (exited?)
      (let [family (into [(.toHandle proc)] (iterator-seq (.iterator (.descendants (.toHandle proc)))))
            alive (fn [] (filter #(.isAlive ^java.lang.ProcessHandle %) family))]
        (run! #(.destroy ^java.lang.ProcessHandle %) family)
        (loop [polls (quot timeout-ms 10)]
          (when (and (seq (alive)) (pos? polls))
            (Thread/sleep 10)
            (recur (dec polls))))
        (run! #(.destroyForcibly ^java.lang.ProcessHandle %) (alive))))
    (.waitFor proc)))

;; What the reader and the callers share, in one atom that is changed under
;; its own lock. Every change replaces :signal and delivers the old one, which
;; is how those who wait for a change notice it.
;;
;;   :waiting    {request id -> {:outcome [:answer m] or [:throw e], once there
;;                                is one, :after the :queued of that moment,
;;                               :nested? asked by the handler that runs}}
;;   :abandoned  ids whose caller has gone (cancelled, interrupted): a late
;;               answer is expected and dropped
;;   :unread     messages for :on-notification, oldest first
;;   :queued     how many messages have been put into :unread
;;   :handled    how many of them on-notification has returned from
;;   :handling   what stands for the message it is in now, or nil
;;   :writing    how many :send!s are writing
;;   :lines      how many lines the reader has dealt with, :line? whether it
;;               is dealing with one
;;   :ended      nil, or why no more will come: {:cause e}
;;   :closed?    close! was called
(defn- new-state []
  (atom {:waiting {} :abandoned #{} :unread clojure.lang.PersistentQueue/EMPTY
         :queued 0 :handled 0 :handling nil :writing 0 :lines 0
         :ended nil :closed? false :signal (promise)}))

(def ^:private ^:dynamic *handling*
  "The messages, of every transport, in whose handlers this code runs."
  #{})

(defn- nested?
  "Is this called by the handler that runs now? Then waiting for that handler
   would be waiting for ever."
  [{:keys [handling]}]
  (contains? *handling* handling))

(defn- change! [state f]
  (locking state
    (let [{:keys [signal] :as before} @state]
      (reset! state (assoc (f before) :signal (promise)))
      (deliver signal true))))

(defn- abandon
  "Nobody waits for the answer to id any more."
  [s id]
  (if (contains? (:waiting s) id)
    (-> s (update :waiting dissoc id) (update :abandoned conj id))
    s))

(defn- settle [{:keys [queued] :as s} outcome ids]
  (update s :waiting #(reduce (fn [m id] (update m id assoc :outcome outcome :after queued)) % ids)))

(defn- received
  "The state after message m from the server."
  [{:keys [waiting abandoned] :as s} m]
  (let [id (get m "id")
        pending (keep (fn [[id {:keys [outcome]}]] (when-not outcome id)) waiting)]
    (cond
      (or (contains? m "method") (not (or (contains? m "result") (contains? m "error"))))
      (-> s (update :unread conj m) (update :queued inc))

      (contains? abandoned id) (update s :abandoned disj id)
      (some #{id} pending)     (settle s [:answer m] [id])

      ;; The server could not read the id: with one request under way it is
      ;; clear which one that was.
      (and (nil? id) (contains? m "error") (= 1 (count pending)))
      (settle s [:answer m] pending)

      :else
      (settle s [:throw (ex-info "tools.agents.mcp.stdio: the server answered a request that was not made"
                                 {:type :tools.agents.mcp.error/protocol-violation :response m})]
              pending))))

(defn- full?
  "Does the reader leave the rest in the pipe for now? Not while a request is
   being written: the server may read it only when it has got rid of what it
   says. And not while the handler that runs waits for an answer, since nobody
   takes a message before that handler is done."
  [{:keys [unread writing waiting]}]
  (and (<= max-unread (count unread))
       (zero? writing)
       (not-any? :nested? (vals waiting))))

(defn- end
  "The state after the server's last message. What was said first, holds."
  [s cause]
  (update s :ended #(or % {:cause cause})))

(defn- read-loop!
  "Reads the server's messages into state until its output ends. A line that
   is no JSON object is no message: a server that logs to stdout breaks the
   specification, but no request."
  [state ^java.io.BufferedReader reader read-json]
  (let [cause (try
                (loop []
                  (let [{:keys [signal closed? ended] :as s} @state]
                    (cond
                      (or closed? ended) nil
                      (full? s) (do @signal (recur))
                      :else (when-let [line (.readLine reader)]
                              (change! state #(assoc % :line? true))
                              (let [m (try (read-json line) (catch Throwable _ nil))]
                                (change! state #(cond-> (-> % (update :lines inc) (assoc :line? false))
                                                  (and (map? m) (not (:ended %))) (received m)))
                                (recur))))))
                (catch java.io.IOException e e))]
    (change! state #(end % cause))))

(def ^:private exit-poll-ms 500)
(def ^:private exit-polls
  "How often, at most, more output of a server that has exited is waited for."
  4)

(defn- end-with-process!
  "Ends the state soon after proc has exited, for the case that a child of it
   holds its stdout open, so that the reader sees no end. What the server said
   is read first: until nothing more comes, or for 2 s of reading."
  [state ^Process proc]
  (.waitFor proc)
  (loop [polls exit-polls lines nil]
    (let [s @state]
      (cond
        (or (:ended s) (:closed? s)) nil
        (or (full? s) (:line? s)) (do (Thread/sleep (long exit-poll-ms)) (recur polls nil))
        (or (zero? polls) (= lines (:lines s))) (change! state #(end % nil))
        :else (do (Thread/sleep (long exit-poll-ms)) (recur (dec polls) (:lines s)))))))

(defn- next-step
  "What the caller waiting for id does next, taken out of the state."
  [state id]
  (locking state
    (let [{:keys [waiting unread queued handled handling ended signal] :as s} @state
          {:keys [outcome after]} (get waiting id)
          outcome (or outcome (when ended [:throw nil]))]
      (cond
        ;; cancelled, or the transport was closed
        (not (contains? waiting id)) [:return nil]

        ;; every message before it has been handled, or this is asked by the
        ;; handler that the next one waits for
        (and outcome (or (<= (or after queued) handled) (nested? s)))
        (do (change! state (if (= :answer (first outcome))
                             #(update % :waiting dissoc id)
                             #(abandon % id)))
            outcome)

        (and (nil? handling) (seq unread))
        (let [token (Object.)]
          (change! state #(-> % (update :unread pop) (assoc :handling token)))
          [:notify [(peek unread) token]])

        :else [:wait signal]))))

(defn- handle!
  "Runs on-notification for the message that next-step handed out. However it
   ends, the next one may begin then."
  [state on-notification [m token]]
  (try
    (binding [*handling* (conj *handling* token)] (on-notification m))
    (finally
      (change! state #(-> % (assoc :handling nil) (update :handled inc))))))

(defn- await-answer
  [state msg on-notification]
  (let [id (get msg "id")]
    (loop []
      (let [[step x] (next-step state id)]
        (case step
          :return nil
          :answer x
          :throw  (throw (or x (transport-error "server closed its output stream before responding"
                                                msg (:cause (:ended @state)))))
          :notify (do (handle! state on-notification x) (recur))
          :wait   (do (deref x) (recur)))))))

(defn connect!
  "Launch `command` (a vector of program + args) as an MCP server subprocess
   and return a transport map:

     {:send! f  :process p  :close! f}

   `:send!` goes straight into `tools.agents.mcp.client/client`. It writes
   the message and, for a request, waits for the response with its id. It may
   be called from several threads at once, a `subscriptions/listen` among
   them, which waits as long as its stream is open.

   Everything else the server writes is handed to `:on-notification`, one
   message at a time and in order, on a thread that waits in `:send!` (any one
   of them); an answer is returned when the handlers of all earlier messages
   are done. What a handler throws, that `:send!` throws; the other requests go
   on. A line that is no JSON object is skipped.

   A HANDLER MAY USE THE TRANSPORT, see the namespace docstring: `:send!` of a
   request, cancel it, or `:close!`. It must not wait for a request that
   another thread sent.

   ENDING. Sending `notifications/cancelled` (`client/cancel!`) makes the
   `:send!` of the request it names return nil at once, and a late answer to it
   is dropped. `:close!` makes every waiting `:send!` return nil, closes the
   server's stdin and waits `:close-timeout-ms` (default 2000) for it to exit;
   then it sends SIGTERM to the server and all it started, waits as long
   again, and sends SIGKILL to what is left. It returns the exit code, and may
   be called at any time and again. An interruption of its thread does not cut
   it short; the thread's flag is set when it returns.

   ERRORS. ::error/transport, with the IOException as cause, when the server
   cannot be started, does not read, or ends before it has answered (it has
   ended when its process has exited, also if a child of it keeps its stdout
   open), and for a `:send!` after `:close!`. ::error/protocol-violation when it answers a request
   that was not made: every request that waits gets it, because the answer may
   have been theirs. ::error/invalid-options for a command that is no vector
   of strings, a bad option, and an id that is already waiting. An interrupted
   `:send!` throws InterruptedException, with the thread's flag cleared.

   The server's stderr is drained on its own thread into `:on-stderr`, line
   by line (default: discard; what it throws is ignored). The spec says a
   client SHOULD NOT treat stderr output as indicating an error.

   `:env` is a map added to the environment of the server.

   `:json` is the codec {:read (fn [s]) :write (fn [v])} for the framed
   messages; default the built-in codec. Its :write must never emit a raw
   newline (the framing). A non-codec throws ::error/invalid-options."
  [command {:keys [on-notification on-stderr env close-timeout-ms]
            :or {on-notification (fn [_]) close-timeout-ms default-close-timeout-ms}
            :as opts}]
  (mcp/validate-json-option! "tools.agents.mcp.stdio/connect!" opts)
  (when-not (nat-int? close-timeout-ms)
    (invalid-connect-option! :close-timeout-ms ":close-timeout-ms must be a number of milliseconds, zero or more"))
  (let [codec (mcp/codec-of opts)
        proc (start-process command env)
        writer (java.io.BufferedWriter. (java.io.OutputStreamWriter. (.getOutputStream proc) "UTF-8"))
        reader (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream proc) "UTF-8"))
        errors (java.io.BufferedReader. (java.io.InputStreamReader. (.getErrorStream proc) "UTF-8"))
        state (new-state)
        write-lock (Object.)
        close-lock (Object.)
        exit-code (atom nil)
        write! (fn [msg]
                 (let [^String line ((:write codec) msg)]
                   (change! state #(update % :writing inc))
                   (try
                     (locking write-lock
                       (.write writer line)
                       (.newLine writer)
                       (.flush writer))
                     (catch java.io.IOException e
                       ;; close! while this was being written: as if cancelled
                       (when-not (:closed? @state)
                         (throw (transport-error "the server does not read any more" msg e))))
                     (finally (change! state #(update % :writing dec))))))]
    (daemon! (fn []
               (try
                 (loop []
                   (when-let [line (.readLine errors)]
                     ;; The pipe has to be drained whatever becomes of a line,
                     ;; or the server blocks when it is full.
                     (when on-stderr (try (on-stderr line) (catch Throwable _ nil)))
                     (recur)))
                 (catch java.io.IOException _ nil))))
    (daemon! (fn [] (read-loop! state reader (:read codec))))
    (daemon! (fn [] (end-with-process! state proc)))
    {:process proc
     :close!
     (fn []
       (change! state #(assoc % :closed? true :waiting {} :abandoned #{}))
       (locking close-lock
         (or @exit-code
             (do
               ;; Not here: it waits for a write that the server does not take.
               (daemon! (fn [] (try (.close writer) (catch java.io.IOException _ nil))))
               (reset! exit-code (mcp/uninterrupted #(end-process! proc close-timeout-ms)))))))
     :send!
     (fn [msg]
       (let [id (get msg "id")]
         (when (:closed? @state)
           (throw (transport-error "the transport is closed" msg)))
         (if-not (mcp/request? msg)
           (do (when (= "notifications/cancelled" (get msg "method"))
                 (change! state #(abandon % (get-in msg ["params" "requestId"]))))
               (write! msg)
               nil)
           (do
             (locking state
               (when (contains? (:waiting @state) id)
                 (invalid-connect-option! :id (str "a request with the id " (pr-str id) " is still waiting")))
               (change! state #(-> % (assoc-in [:waiting id] {:nested? (nested? %)}) (update :abandoned disj id))))
             (try
               (write! msg)
               (await-answer state msg on-notification)
               (finally
                 ;; still there only when something was thrown
                 (change! state #(abandon % id))))))))}))
