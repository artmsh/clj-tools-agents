(ns tools.agents.openai.path-ids-test
  "Every function that puts a caller's id into a URL path: an id that would
   address another resource is refused before any request, and any other id
   stays exactly one segment. The path is read from the :url an injected
   :http gets, because both mock servers may decode it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.batches :as batches]
            [tools.agents.openai.files :as files]
            [tools.agents.openai.fine-tuning :as ft]
            [tools.agents.test-support :refer [recording-http]]))

(def ^:private id-fns
  "[name path f]: (f client & ids), the ids filling the ID segments of path."
  [["models-retrieve" "/models/ID" oai/models-retrieve]
   ["models-delete" "/models/ID" oai/models-delete]
   ["files-retrieve" "/files/ID" files/files-retrieve]
   ["files-delete" "/files/ID" files/files-delete]
   ["files-content" "/files/ID/content" files/files-content]
   ["files-wait-for-processing" "/files/ID" #(files/files-wait-for-processing %1 %2 {:sleep-fn (fn [_])})]
   ["batches-retrieve" "/batches/ID" batches/batches-retrieve]
   ["batches-cancel" "/batches/ID/cancel" batches/batches-cancel]
   ["jobs-retrieve" "/fine_tuning/jobs/ID" ft/jobs-retrieve]
   ["jobs-cancel" "/fine_tuning/jobs/ID/cancel" ft/jobs-cancel]
   ["jobs-pause" "/fine_tuning/jobs/ID/pause" ft/jobs-pause]
   ["jobs-resume" "/fine_tuning/jobs/ID/resume" ft/jobs-resume]
   ["jobs-list-events" "/fine_tuning/jobs/ID/events" ft/jobs-list-events]
   ["jobs-checkpoints-list" "/fine_tuning/jobs/ID/checkpoints" ft/jobs-checkpoints-list]
   ["checkpoints-permissions-create" "/fine_tuning/checkpoints/ID/permissions" #(ft/checkpoints-permissions-create %1 %2 {"project_ids" ["p"]})]
   ["checkpoints-permissions-list" "/fine_tuning/checkpoints/ID/permissions" ft/checkpoints-permissions-list]
   ["checkpoints-permissions-delete" "/fine_tuning/checkpoints/ID/permissions/ID" ft/checkpoints-permissions-delete]
   ["agents-retrieve" "/agents/ID" agents/agents-retrieve]
   ["agents-update" "/agents/ID" #(agents/agents-update %1 %2 {"name" "n"})]
   ["agents-delete" "/agents/ID" agents/agents-delete]
   ["sessions-retrieve" "/agents/sessions/ID" agents/sessions-retrieve]
   ["sessions-delete" "/agents/sessions/ID" agents/sessions-delete]
   ["sessions-update" "/agents/sessions/ID" #(agents/sessions-update %1 %2 {"metadata" nil})]
   ["sessions-events-create" "/agents/sessions/ID/events" #(agents/sessions-events-create %1 %2 {"events" []})]
   ["send-message" "/agents/sessions/ID/events" #(agents/send-message %1 %2 "hi")]
   ["cancel-turn" "/agents/sessions/ID/events" agents/cancel-turn]
   ["send-tool-result" "/agents/sessions/ID/events"
    #(agents/send-tool-result %1 %2 {:turn-id "t" :call-id "c" :success true :output "o"})]
   ["sessions-items-list" "/agents/sessions/ID/items" agents/sessions-items-list]
   ["sessions-turns-list" "/agents/sessions/ID/turns" agents/sessions-turns-list]
   ["sessions-turns-retrieve" "/agents/sessions/ID/turns/ID" agents/sessions-turns-retrieve]
   ["sessions-events-stream" "/agents/sessions/ID/events" agents/sessions-events-stream]
   ["sessions-subagents-list" "/agents/sessions/ID/subagents" agents/sessions-subagents-list]
   ["sessions-subagents-retrieve" "/agents/sessions/ID/subagents/ID" agents/sessions-subagents-retrieve]
   ["sessions-subagents-items-list" "/agents/sessions/ID/subagents/ID/items" agents/sessions-subagents-items-list]
   ["sessions-subagents-turns-list" "/agents/sessions/ID/subagents/ID/turns" agents/sessions-subagents-turns-list]
   ["sessions-subagents-turns-retrieve" "/agents/sessions/ID/subagents/ID/turns/ID" agents/sessions-subagents-turns-retrieve]
   ["sessions-subagents-turns-items-list" "/agents/sessions/ID/subagents/ID/turns/ID/items" agents/sessions-subagents-turns-items-list]
   ["environments-retrieve" "/agents/environments/ID" agents/environments-retrieve]
   ["environments-files-list" "/agents/environments/ID/files" agents/environments-files-list]
   ["environments-files-create" "/agents/environments/ID/files"
    #(agents/environments-files-create %1 %2 {"type" "file_id" "path" "/workspace/x" "file_id" "f"})]
   ["sessions-artifacts-list" "/agents/sessions/ID/artifacts" agents/sessions-artifacts-list]
   ["sessions-artifacts-retrieve" "/agents/sessions/ID/artifacts/ID" agents/sessions-artifacts-retrieve]
   ["sessions-artifacts-content" "/agents/sessions/ID/artifacts/ID/content" agents/sessions-artifacts-content]
   ["sessions-artifacts-delete" "/agents/sessions/ID/artifacts/ID" agents/sessions-artifacts-delete]
   ["environments-templates-retrieve" "/agents/environments/templates/ID" agents/environments-templates-retrieve]
   ["environments-templates-update" "/agents/environments/templates/ID" #(agents/environments-templates-update %1 %2 {"name" "n"})]
   ["environments-templates-delete" "/agents/environments/templates/ID" agents/environments-templates-delete]
   ["vaults-retrieve" "/vaults/ID" agents/vaults-retrieve]
   ["vaults-delete" "/vaults/ID" agents/vaults-delete]
   ["vaults-credentials-create" "/vaults/ID/credentials" #(agents/vaults-credentials-create %1 %2 {"name" "n"})]
   ["vaults-credentials-list" "/vaults/ID/credentials" agents/vaults-credentials-list]
   ["vaults-credentials-retrieve" "/vaults/ID/credentials/ID" agents/vaults-credentials-retrieve]
   ["vaults-credentials-update" "/vaults/ID/credentials/ID" #(agents/vaults-credentials-update %1 %2 %3 {"name" "n"})]
   ["vaults-credentials-delete" "/vaults/ID/credentials/ID" agents/vaults-credentials-delete]])

(def ^:private sent-by
  "Functions whose request another function sends, which the message names."
  {"files-wait-for-processing" "files-retrieve"
   "send-message" "sessions-events-create"
   "cancel-turn" "sessions-events-create"
   "send-tool-result" "sessions-events-create"})

(def ^:private not-get
  {:post   #{"batches-cancel" "jobs-cancel" "jobs-pause" "jobs-resume" "checkpoints-permissions-create" "agents-update"
             "sessions-update" "sessions-events-create" "send-message" "cancel-turn" "send-tool-result"
             "environments-files-create" "environments-templates-update" "vaults-credentials-create" "vaults-credentials-update"}
   :delete #{"models-delete" "files-delete" "checkpoints-permissions-delete" "agents-delete" "sessions-delete"
             "sessions-artifacts-delete" "environments-templates-delete" "vaults-delete" "vaults-credentials-delete"}})

(defn- places
  "Positions of the ID segments in a path split on /."
  [segments]
  (keep-indexed (fn [i s] (when (= "ID" s) i)) segments))

(defn- call
  "Call f with ids; {:type :message :paths :calls}, the raw paths it requested."
  [f ids]
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{\"status\":\"processed\"}"}))
        c (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 0})
        e (try (apply f c ids) nil (catch Exception e e))]
    {:type (:type (ex-data e)) :message (ex-message e) :calls @calls
     :paths (mapv #(subs (:url %) (count "https://fake.example/v1")) @calls)}))

(deftest an-id-that-addresses-another-resource-is-refused-before-any-request
  (doseq [[fname path f] id-fns
          :let [n (count (places (str/split path #"/")))]
          pos (range n)
          bad [nil "" "." ".." 42 :id]]
    (testing (str fname " id " pos " " (pr-str bad))
      (let [{:keys [type message paths]} (call f (assoc (vec (repeat n "id")) pos bad))]
        (is (= :tools.agents.openai/invalid-request type))
        (is (= [] paths))
        (is (str/includes? (str message) (str "/" (get sent-by fname fname) ": ")))))))

(deftest each-function-sends-its-method-and-the-agents-ones-their-beta-header
  (doseq [[fname path f] id-fns]
    (testing fname
      (let [{:keys [type calls paths]} (call f (repeat (count (places (str/split path #"/"))) "ID"))
            {:keys [method headers]} (first calls)]
        (is (nil? type))
        (is (= [path] (map #(first (str/split % #"\?")) paths)))
        (is (= (or (some (fn [[m fnames]] (when (fnames fname) m)) not-get) :get) method))
        (is (= (when (re-find #"^/(agents|vaults)/" path) "agents=v1") (get headers "openai-beta")))))))

(deftest json-that-is-no-object-is-an-invalid-response
  (doseq [[fname _ f :as entry] id-fns
          :when (not (contains? #{"files-content" "sessions-artifacts-content" "sessions-events-stream"
                                  "sessions-events-create" "send-message" "cancel-turn" "send-tool-result"} fname))
          body ["[]" "null"]]
    (testing (str fname " " body)
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body body}))
            c   (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 2})
            ids (repeat (count (places (str/split (second entry) #"/"))) "ID")
            e   (try (apply f c ids) nil (catch Exception e e))]
        (is (= [:tools.agents.openai/invalid-response 200 body] ((juxt :type :status :body) (ex-data e))))
        (is (= 1 (count @calls)))))))

(deftest a-conflict-in-the-agents-api-is-openais-conflict-error
  (doseq [[fname path f] (concat id-fns
                                 [["agents-create" "/agents" #(agents/agents-create % {"name" "n"})]
                                  ["sessions-create" "/agents/sessions" #(agents/sessions-create % {"input" "hi"})]
                                  ["sessions-create-stream" "/agents/sessions" #(agents/sessions-create-stream % {"input" "hi"})]
                                  ["environments-templates-create" "/agents/environments/templates" #(agents/environments-templates-create % {})]
                                  ["vaults-create" "/vaults" #(agents/vaults-create % {})]])
          :when (re-find #"^/(agents|vaults)\b" path)]
    (testing fname
      (let [{:keys [http calls]} (recording-http (fn [_] {:status 409 :headers {"retry-after-ms" "1"}
                                                          :body "{\"error\":{\"message\":\"busy\"}}"}))
            c   (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 1})
            ids (repeat (count (places (str/split path #"/"))) "ID")
            e   (try (apply f c ids) nil (catch Exception e e))]
        (is (= [:tools.agents.openai/conflict-error 409 1] ((juxt :type :status :retries-taken) (ex-data e))))
        (is (= (str "tools.agents.openai.agents/" (get sent-by fname fname) ": HTTP 409 busy") (ex-message e)))
        (is (= 2 (count @calls)) "retried like every 409")))))

(defn- decode [segment]
  (java.net.URLDecoder/decode ^String (str/replace segment "+" "%2B") "UTF-8"))

(deftest any-other-id-is-one-percent-encoded-segment
  (doseq [[fname path f] id-fns
          :let [segments (str/split path #"/")]
          [pos place] (map-indexed vector (places segments))
          id ["a/b" "a/../b" "a?b=c" "a#b" "a%2Fb" "a b" " " "é" "ft:gpt:org::x" "a+b" "..x" "a;b"]]
    (testing (str fname " id " pos " " (pr-str id))
      (let [{:keys [type paths]} (call f (assoc (vec (repeat (count (places segments)) "ID")) pos id))
            sent (str/split (str (first paths)) #"/" -1)]
        (is (nil? type))
        (is (= (assoc segments place id) (mapv decode sent)))
        (is (not (str/includes? (str (nth sent place nil)) (if (= "a+b" id) " " "+")))
            "a space is %20, + would be a plus sign in a path")))))
