(ns examples.openai.agents-sandbox-task
  "Port of the Agents API quickstart's directory-tree task
   (https://developers.openai.com/api/docs/guides/agents-api/quickstart),
   using OpenAI-hosted-sandbox polling instead of the doc's SSE `stream: true`
   (the streaming equivalent is `(await-root-turn (sessions-create-stream
   client request))`; this example shows the polling path):

     with client.beta.agents.sessions.create(
         agent={\"model\": \"gpt-6-astra\",
                \"instructions\": \"Write clean code, run it, and report the actual output.\"},
         environment={\"type\": \"openai_hosted\"},
         input=\"Create tree.py, a Python script that prints a readable tree of the
files in the current directory. Run it and show me the output.\",
         stream=True,
     ) as events:
         for event in events:
             print(event.to_json(indent=None), flush=True)

   `run-example` instead creates the session with `stream` omitted, polls
   the root turn with `poll-root-turn` (not the session's status), and
   returns that turn with the assistant's final text pulled from
   `sessions-items-list`. The turn is the outcome: a failed turn leaves the
   session \"idle\"."
  (:require [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]))

(def model "gpt-6-astra")

(def task
  (str "Create tree.py, a Python script that prints a readable tree of the "
       "files in the current directory. Run it and show me the output."))

(defn create-task-session
  "Start the task in a fresh OpenAI-hosted sandbox and return the created
   session."
  [client]
  (agents/sessions-create
   client
   {"agent" {"model" model
             "instructions" "Write clean code, run it, and report the actual output."}
    "environment" {"type" "openai_hosted"}
    "input" task}))

(defn poll-until-done
  "Wait for the session's root turn with `agents/poll-root-turn`, then read
   the session once. Returns `{:session .. :turn ..}`. `opts` go to
   `poll-root-turn` unchanged (:interval-ms, :timeout-ms, :sleep-fn,
   :now-fn); a deadline throws `:tools.agents.openai/poll-timeout`.

   A failed or cancelled turn is returned rather than thrown, so the caller
   sees the turn's \"status\" and \"error\": `poll-root-turn` throws
   `:tools.agents.openai/turn-failed` / `turn-cancelled` with the turn in
   `:turn`, which this unwraps. The session's status is read only for the
   report: a failed turn leaves it \"idle\"."
  ([client session-id] (poll-until-done client session-id {}))
  ([client session-id opts]
   (let [turn (try (agents/poll-root-turn client session-id opts)
                   (catch clojure.lang.ExceptionInfo e
                     (if (contains? #{:tools.agents.openai/turn-failed :tools.agents.openai/turn-cancelled}
                                    (:type (ex-data e)))
                       (:turn (ex-data e))
                       (throw e))))]
     {:session (agents/sessions-retrieve client session-id) :turn turn})))

(defn run-example
  "Create the task session, poll it to completion, and return the session's
   `\"status\"`, the root turn that ran (`:turn`, whose \"status\" and
   \"error\" say whether it succeeded) and the assistant's final text (via
   `items-output-text`)."
  ([client] (run-example client {}))
  ([client poll-opts]
   (let [session        (create-task-session client)
         {final :session
          turn  :turn}  (poll-until-done client (get session "id") poll-opts)
         items          (agents/sessions-items-list client (get session "id") {"order" "asc"})]
     {:status (get final "status")
      :turn   turn
      :output (agents/items-output-text items)})))

;; JVM-only manual entry point (not exercised by the automated suite, and
;; never run against the real network by this repo) — credentials come only
;; from OPENAI_API_KEY, never a literal in source. Creating a real
;; OpenAI-hosted sandbox costs real container time; run this deliberately,
;; e.g. `clojure -M -e "(require 'examples.openai.agents-sandbox-task) (examples.openai.agents-sandbox-task/-main)"`.
(defn -main [& _]
  (let [{:keys [status turn output]} (run-example (oai/client))]
    (println "status:" status "turn:" (get turn "status") (or (get turn "error") ""))
    (println output)))
