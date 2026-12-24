(ns tools.agents.anthropic.properties-test
  "Laws of the Anthropic client beside the simulations: lists of pages, the
   fields of managed resources, beta flags, message builders, the renderer."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.agents :as ma]
            [tools.agents.anthropic.batches :as batches]
            [tools.agents.anthropic.support :refer [err-type json-reply thrown]]
            [tools.agents.anthropic.visualize :as viz]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]))

(defn- client-of [http & [opts]]
  (a/client (merge {:api-key "k" :base-url "https://x.example" :max-retries 0 :http http} opts)))

(defn- named-keys [m] (into {} (map (fn [[k v]] [(name k) v])) m))

;; ---------------------------------------------------------------------------
;; Pages
;; ---------------------------------------------------------------------------

(def ^:private lists
  "Name -> [cursor-parameter list-all]"
  {"models"       ["after_id" a/models-list-all]
   "batches"      ["after_id" batches/batches-list-all]
   "agents"       ["page" ma/agents-list-all]
   "versions"     ["page" #(ma/agents-versions-list-all %1 "agent_1" %2)]
   "environments" ["page" ma/environments-list-all]
   "sessions"     ["page" ma/sessions-list-all]
   "events"       ["page" #(ma/sessions-events-list-all %1 "sesn_1" %2)]
   "vaults"       ["page" ma/vaults-list-all]
   "credentials"  ["page" #(ma/vaults-credentials-list-all %1 "vlt_1" %2)]})

(defn- pages-case [r]
  {:list    (pick r (vec (sort (keys lists))))
   :sizes   (many r 1 5 #(weighted r [[1 0] [3 1] [3 2] [1 5]]))
   :params  (pick r [nil {"limit" 2} {"limit" 5 "order" "asc"}])
   :start   (pick r [nil nil "c0"])
   :repeat? (one-in? r 4)})

(defn- check-pages [{:keys [sizes params start repeat?] :as c}]
  (let [[cursor list-all] (lists (:list c))
        by-id?  (= "after_id" cursor)
        pages   (mapv (fn [i n] (mapv #(str "i" i "." %) (range n))) (range) sizes)
        ;; An empty page ends the list, whatever it says about a next one.
        reached (let [[full more] (split-with seq pages)] (vec (concat full (take 1 more))))
        ends?   (or (empty? (peek reached)) (not repeat?))
        next-of (fn [i] (if by-id? (or (peek (pages i)) "none") (str "p" (inc i))))
        asked   (atom [])
        answer  (fn [req]
                  (when (> (count @asked) 20) (throw (ex-info "it asks for ever" {})))
                  (let [i     (count @asked)
                        ids   (get pages i ["beyond"])
                        last? (>= (inc i) (count pages))
                        _     (swap! asked conj (dissoc (named-keys (:query req)) "beta"))
                        again (when (and last? repeat? (seq ids)) (if by-id? (peek ids) (get (peek @asked) cursor)))]
                    (json-reply
                     (merge {"data" (mapv #(hash-map "id" %) ids)}
                            (cond by-id? {"has_more" (or (not last?) (some? again)) "first_id" (first ids)
                                          ;; Its own cursor sent back by a server that is stuck.
                                          "last_id" (if (and again (seq (peek @asked))) (get (peek @asked) cursor (peek ids)) (peek ids))}
                                  :else  {"next_page" (if last? again (next-of i))})))))
        params  (cond-> params start (assoc cursor start))
        all     (list-all (client-of answer) params)
        before  (count @asked)
        got     (atom [])
        error   (thrown #(run! (fn [m] (swap! got conj (or (:id m) (get m "id")))) all))
        want    (map-indexed (fn [i _] (cond-> (or params {}) (pos? i) (assoc cursor (next-of (dec i))))) reached)
        ;; What the last page names was only followed before when there was a page before it, or a start.
        stuck?  (and (not ends?) (some? (get (last want) cursor)))]
    (cover! [(:list c) (cond stuck? :stuck ends? :ends :else :odd)])
    (when (or ends? stuck?)
      (cond (pos? before)                         {:class :eager :detail before}
            (not= (apply concat reached) @got)    {:class :items :detail @got}
            (not= want @asked)                    {:class :requests :detail [want @asked]}
            (not= (when stuck? :tools.agents.anthropic.error/invalid-response) (err-type error)) {:class :end :detail (str error)}))))

(deftest a-list-is-its-pages-in-order-however-they-are-cut
  (sim/check! "anthropic, pages" {:gen (sim/mixed pages-case) :check check-pages :n 250
                                  :smaller (fn [c] (map #(assoc c :sizes %) (remove empty? (sim/drop-each (:sizes c)))))}))

;; ---------------------------------------------------------------------------
;; The fields of a managed resource
;; ---------------------------------------------------------------------------

(def ^:private field-names
  ["id" "type" "display_name" "a_b_c" "_a" "a_" "a-b" "a/b" "" "A b" "a.b" ":a" "1" "metadata" "input_schema" "output_schema" "auth"])

(defn- wire-value [r depth]
  (weighted r [[3 (sim/text r 2)] [1 nil] [1 true] [1 7]
               [(if (pos? depth) 3 0) (when (pos? depth) (into {} (many r 0 4 #(vector (pick r field-names) (wire-value r (dec depth))))))]
               [(if (pos? depth) 2 0) (when (pos? depth) (many r 0 2 #(wire-value r (dec depth))))]]))

(defn- check-resource [wire]
  (let [sent     (atom nil)
        client   (client-of (fn [req] (when (= :post (:method req)) (reset! sent (a/read-json (:body req)))) (json-reply (or wire {}))))
        response (ma/vaults-retrieve client "vlt_1")
        error    (thrown #(ma/vaults-update client "vlt_1" response))]
    (cover! (min 6 (count wire)))
    (cond error                {:class :refused :detail (str error)}
          (not= wire @sent)    {:class :changed :detail [response @sent]}
          (not= (get wire "metadata") (:metadata response)) {:class :metadata :detail response}
          (and (contains? wire "display_name") (not (contains? response :display-name))) {:class :keyword :detail response})))

(deftest a-response-sent-back-is-what-the-server-sent
  (sim/check! "anthropic, resources" {:gen (sim/mixed (fn [r] (into {} (many r 0 6 #(vector (pick r field-names) (wire-value r 3))))))
                                      :check check-resource :smaller sim/smaller :n 200}))

;; ---------------------------------------------------------------------------
;; Beta flags
;; ---------------------------------------------------------------------------

(def ^:private flags ["b1" "b2" "b3" "managed-agents-2026-04-01" "oauth-2025-04-20"])

(defn- betas-case [r]
  {:auth   (pick r [:api-key :auth-token])
   :agents? (one-in? r 2)
   :betas  (many r 0 3 #(pick r (conj flags "b1,b3" " b2 " "")))
   :header (pick r ["anthropic-beta" "Anthropic-Beta" :anthropic-beta])
   :extra  (when (one-in? r 2) ((pick r [vec (partial str/join (pick r ["," ", " " , " ",,"]))]) (many r 0 3 #(pick r flags))))})

(defn- check-betas [{:keys [auth agents? betas header extra]}]
  (let [seen    (atom nil)
        client  (client-of (fn [req] (reset! seen (:headers req)) (json-reply {})) (merge {:api-key nil} {auth "k"} {:betas betas}))
        headers (cond-> {"x-a" "1"} extra (assoc header extra))
        _       (if agents?
                  (ma/vaults-retrieve client "vlt_1" {:headers headers})
                  (a/request! client "caller" {:method :get :path "/v1/x" :headers headers}))
        split   (fn [s] (remove str/blank? (map str/trim (str/split (str s) #","))))
        want    (into #{} (concat (mapcat split betas) (mapcat split (if (vector? extra) extra [extra])) (when agents? [ma/beta]) (when (= :auth-token auth) ["oauth-2025-04-20"])))
        sent    (filter (fn [[k v]] (and (some? v) (= "anthropic-beta" (str/lower-case (name k))))) @seen)
        got     (when (seq sent) (str/split (val (first sent)) #","))]
    (cover! [auth agents? (count want)])
    (cond (> (count sent) 1)                  {:class :twice :detail sent}
          (not= want (set got))               {:class :flags :detail [want got]}
          (not= (count got) (count want))     {:class :repeated :detail got}
          (not= "1" (get @seen "x-a"))        {:class :other :detail @seen})))

(deftest beta-flags-are-joined-and-never-replaced
  (sim/check! "anthropic, betas" {:gen (sim/mixed betas-case) :check check-betas :n 600}))

;; ---------------------------------------------------------------------------
;; Builders
;; ---------------------------------------------------------------------------

(defn- item-case [r]
  (weighted r [[4 (sim/text r 2)] [2 nil] [3 (a/text (sim/text r 2) {"cache_control" {"type" "ephemeral"}})]
               [3 (a/tool-use (pick r ["t1" "t2"]) "f" (sim/json r 1))] [1 (pick r [5 :a true ["a"]])]]))

(defn- check-builders [{:keys [items form before]}]
  (let [given   (case form :vector items :seq (seq items) :list (apply list items))
        bad?    (some #(not (or (nil? %) (string? %) (map? %))) items)
        blocks  (try (a/content-blocks given) (catch Exception e (err-type e)))
        want    (vec (for [x items :when (some? x)] (if (string? x) {"type" "text" "text" x} x)))
        history (reduce a/add-user-message [] before)]
    (cover! [(boolean bad?) (min 4 (count items))])
    (if bad?
      (when (not= :tools.agents.anthropic.error/invalid-content-block blocks) {:class :refusal :detail blocks})
      (let [calls   (a/tool-calls {"content" blocks})
            results (map (fn [{:keys [id input]}] {:tool-use-id id :content (str input) :is-error (nil? input)}) calls)
            turn    (peek (a/add-tool-results history results))]
        (cond (not= want blocks)                                         {:class :blocks :detail blocks}
              (not= blocks (a/content-blocks blocks))                    {:class :idempotent :detail blocks}
              (not= (conj history {"role" "assistant" "content" want}) (a/add-assistant-message history given)) {:class :append :detail history}
              (not= (map (fn [b] {:id (get b "id") :name "f" :input (get b "input")}) (filter #(= "tool_use" (get % "type")) want)) calls)
              {:class :calls :detail calls}
              (not= history (pop (a/add-tool-results history results)))  {:class :history}
              (not= (map (fn [{:keys [id input]}] [id (str input) (when (nil? input) true)]) calls)
                    (map (juxt #(get % "tool_use_id") #(get % "content") #(get % "is_error")) (get turn "content")))
              {:class :results :detail turn})))))

(deftest builders-keep-every-block-in-order
  (sim/check! "anthropic, builders" {:gen     (sim/mixed (fn [r] {:items (many r 0 5 #(item-case r)) :form (pick r [:vector :seq :list]) :before (many r 0 2 #(sim/text r 1))}))
                                     :check   check-builders
                                     :smaller (fn [c] (map #(assoc c :items %) (sim/drop-each (:items c))))
                                     :n       400}))

;; ---------------------------------------------------------------------------
;; The renderer
;; ---------------------------------------------------------------------------

(def ^:private a-response
  {"id" "msg_1" "type" "message" "role" "assistant" "model" "claude" "stop_reason" "end_turn"
   "usage" {"input_tokens" 1234567 "output_tokens" 12 "cache_read_input_tokens" 5}
   "content" [{"type" "text" "text" "hello"}
              {"type" "tool_use" "id" "t1" "name" "f" "input" {"a" [1 {"b" "c"}]} "caller" {"type" "direct"}}
              {"type" "server_tool_use" "id" "t2" "name" "code_execution" "input" {"code" "x = 1\nprint(x)"}}
              {"type" "bash_code_execution_tool_result" "tool_use_id" "t2" "content" {"type" "bash_code_execution_result" "stdout" "1\n" "stderr" "" "return_code" 0}}
              {"type" "code_execution_tool_result" "tool_use_id" "t2" "content" {"type" "code_execution_result" "stdout" "1\n2" "stderr" "e" "return_code" 0}}
              {"type" "tool_result" "tool_use_id" "t1" "content" [{"type" "text" "text" "r"}]}]})

(defn- one-line "v with no line end in a String, except below the keys that hold text of many lines." [v]
  (cond (string? v) (str/replace v "\n" " ")
        (map? v)    (into {} (map (fn [[k x]] [(one-line k) (if (and (string? x) (#{"text" "code" "stdout" "stderr"} k)) x (one-line x))])) v)
        (vector? v) (mapv one-line v)
        :else       v))

(defn- check-render [response]
  (let [shown  (viz/parse-response response)
        plain  (viz/render-message shown {:color? false})
        colour (viz/render-message shown {:color? true})
        lines  (str/split plain #"\n" -1)]
    (cover! (min 10 (quot (count lines) 5)))
    (cond (and (seq (:content shown)) (not (str/includes? plain "Block 1"))) {:class :empty :detail plain}
          (not= plain (str/replace colour (re-pattern (str (char 27) "\\[[0-9;]*m")) "")) {:class :colour :detail [plain colour]}
          (str/includes? plain (str (char 27)))   {:class :escape :detail plain}
          (not (apply = (map count lines)))       {:class :width :detail plain}
          (not (and (every? #(re-matches #"(?s)\| .* \|" %) (butlast (rest lines)))
                    (str/starts-with? (first lines) "+--")
                    (re-matches #"\+-+\+" (last lines)))) {:class :box :detail plain})))

(deftest every-line-of-a-rendered-message-is-as-wide-as-its-box
  (sim/check! "anthropic, renderer" {:gen     (sim/mixed (fn [r] (let [v (nth (iterate #(sim/damage r %) a-response) (.nextInt ^java.util.Random r 4))]
                                                                   (one-line (if (map? v) v a-response)))))
                                     :check   check-render
                                     :smaller #(filter map? (sim/smaller %))
                                     :n       70}))
