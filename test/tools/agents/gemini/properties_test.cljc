(ns tools.agents.gemini.properties-test
  "Laws of the Gemini client: chunks join the same however the stream was cut,
   pages join the same however they were cut, and a model name keeps its segments."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.gemini :as g]
            [tools.agents.json :as json]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))

;; ---------------------------------------------------------------------------
;; Joining chunks
;; ---------------------------------------------------------------------------

(defn- cut "s in one to three pieces, some of them empty." [^java.util.Random r s]
  (let [at (sort (many r 0 2 #(.nextInt r (inc (count s)))))]
    (mapv (fn [[a b]] (subs s a b)) (partition 2 1 (concat [0] at [(count s)])))))

(defn- part-case
  "[kind value pieces]: a part of the joined response and the parts it came in."
  [r]
  (case (pick r [:text :text :thought :call :code :result])
    :text    (let [s (sim/text r 5)] [:text {"text" s} (mapv #(hash-map "text" %) (cut r s))])
    :thought (let [s (sim/text r 5)] [:thought {"text" s "thought" true} (mapv #(hash-map "text" % "thought" true) (cut r s))])
    :call    (let [p {"functionCall" {"name" "f" "args" (sim/json r 1)}}] [:call p [p]])
    :code    (let [s (sim/text r 4)] [:code {"executableCode" {"language" "PYTHON" "code" s}}
                                      (mapv #(hash-map "executableCode" {"language" "PYTHON" "code" %}) (cut r s))])
    :result  (let [s (sim/text r 4)] [:result {"codeExecutionResult" {"outcome" "OK" "output" s}}
                                      (mapv #(hash-map "codeExecutionResult" {"outcome" "OK" "output" %}) (cut r s))])))

(defn- unlike-neighbours "parts without one that would join the part before it." [parts]
  (reduce (fn [acc part] (if (and (peek acc) (not= :call (first part)) (= (first (peek acc)) (first part))) acc (conj acc part))) [] parts))

(defn- join-case [^java.util.Random r]
  (let [cands  (into {} (map (fn [i] [i (unlike-neighbours (many r 0 4 #(part-case r)))])) (range (inc (.nextInt r 3))))
        ;; Each candidate's pieces in order, candidates mixed.
        queues (loop [left (into {} (map (fn [[i parts]] [i (vec (mapcat #(nth % 2) parts))])) cands) acc []]
                 (if-let [ks (seq (keys (filter (comp seq val) left)))]
                   (let [i (pick r (vec ks)) n (inc (.nextInt r (count (left i))))]
                     (recur (update left i #(subvec % n)) (conj acc [i (subvec (left i) 0 n)])))
                   acc))
        chunk  (fn [i parts n] {"candidates" [(cond-> {"content" {"role" "model" "parts" parts}} (or (pos? i) (one-in? r 2)) (assoc "index" i))]
                                "usageMetadata" {"totalTokenCount" n} "modelVersion" "m"})]
    {:want   {"candidates"    (mapv (fn [[i parts]] {"index" i "finishReason" "STOP" "content" {"role" "model" "parts" (mapv second parts)}}) (sort cands))
              "usageMetadata" {"totalTokenCount" 99} "modelVersion" "m"}
     :chunks (-> (vec (map-indexed (fn [n [i parts]] (chunk i parts n)) queues))
                 (into (map (fn [i] {"candidates" [{"index" i "finishReason" "STOP" "content" {"role" "model"}}]})) (keys cands))
                 (conj {"usageMetadata" {"totalTokenCount" 99} "modelVersion" "m"}))}))

(defn- check-join [{:keys [want chunks]}]
  (let [got  (g/accumulate-stream chunks)
        text (apply str (keep #(when-not (get % "thought") (get % "text")) (get-in want ["candidates" 0 "content" "parts"])))
        indexed (update got "candidates" (partial mapv #(merge {"index" 0} %)))]
    (cover! [(count (get want "candidates")) (min 6 (count chunks))])
    (cond (not= want indexed)                     {:class :joined :detail [want indexed]}
          (not= text (str (g/output-text got)))   {:class :text :detail (g/output-text got)}
          (not (g/stream-complete? got))          {:class :complete}
          (g/stream-complete? (g/accumulate-stream (remove #(get-in % ["candidates" 0 "finishReason"]) chunks))) {:class :cut-complete})))

(deftest chunks-join-the-same-however-they-were-cut
  (sim/check! "gemini, chunks" {:gen join-case :check check-join :n 250}))

(def ^:private a-chunk
  {"candidates" [{"index" 0 "content" {"role" "model" "parts" [{"text" "a"} {"executableCode" {"code" "x"}} {"codeExecutionResult" {"output" "y"}}]} "finishReason" "STOP"}]
   "usageMetadata" {"totalTokenCount" 1}})

(deftest damaged-chunks-join-or-are-refused
  (sim/check! "gemini, damaged chunks"
              {:gen     (fn [r] (many r 1 4 #(if (one-in? r 3) a-chunk (sim/damage r a-chunk))))
               :check   (fn [chunks]
                          (let [e (thrown #(g/output-text (g/accumulate-stream chunks)))]
                            (cover! (some? e))
                            (when-not (or (nil? e) (some-> (:type (ex-data e)) namespace (= "tools.agents.gemini"))) {:class (class e) :detail (str e)})))
               :smaller sim/smaller
               :n       700}))

;; ---------------------------------------------------------------------------
;; Pages
;; ---------------------------------------------------------------------------

(defn- pages-case [r]
  {:pages  (many r 1 5 #(many r 0 3 (fn [] (sim/text r 2))))
   :params (pick r [nil {"pageSize" 2} {:pageSize 3}])
   :start  (pick r [nil nil "pageToken" :pageToken])
   :end    (pick r [nil ""])
   :repeat? (one-in? r 4)})

(defn- check-pages [{:keys [pages params start end repeat?]}]
  (let [params (cond-> params start (assoc start "t0"))
        asked  (atom [])
        client (g/client {:api-key "k" :base-url "http://127.0.0.1:1" :max-retries 0
                          :http (fn [req]
                                  (when (> (count @asked) 20) (throw (ex-info "it asks for ever" {})))
                                  (let [n (count @asked) next-token (cond (< (inc n) (count pages)) (str "t" (inc n)) (and repeat? (> n 0)) "t1" :else end)]
                                    (swap! asked conj (into {} (map (fn [[k v]] [(name k) v])) (:query req)))
                                    {:status 200 :headers {}
                                     :body (json/write-json (cond-> {"models" (mapv #(hash-map "name" %) (get pages n))} next-token (assoc "nextPageToken" next-token)))}))})
        all    (g/models-list-all client params)
        before (count @asked)
        got    (atom [])
        error  (thrown #(run! (fn [m] (swap! got conj (get m "name"))) all))
        loops? (and repeat? (> (count pages) 1))]
    (cover! [(count pages) (boolean loops?)])
    (cond (not= (apply concat pages) @got)              {:class :items :detail @got}
          (pos? before)                                 {:class :eager :detail before}
          (not= loops? (= :tools.agents.gemini/json-parse-error (:type (ex-data error)))) {:class :end :detail (str error)}
          (not= (count pages) (count @asked))           {:class :requests :detail @asked}
          (not= (map-indexed (fn [i _] (cond-> (into {} (map (fn [[k v]] [(name k) v])) (dissoc params start)) (or (pos? i) start) (assoc "pageToken" (str "t" i)))) pages) @asked)
          {:class :params :detail @asked})))

(deftest models-list-all-is-every-page-in-order
  (sim/check! "gemini, pages" {:gen pages-case :check check-pages :smaller (fn [c] (map #(assoc c :pages %) (remove empty? (sim/smaller (:pages c))))) :n 150}))

;; ---------------------------------------------------------------------------
;; Model names
;; ---------------------------------------------------------------------------

(defn- check-name [model]
  (let [url   (atom nil)
        error (thrown #(g/models-get (g/client {:api-key "k" :base-url "http://127.0.0.1:1" :http (fn [req] (reset! url (:url req)) {:status 200 :headers {} :body "{}"})}) model))
        path  (when @url (str/replace @url "http://127.0.0.1:1/v1beta/" ""))
        [_ prefix id] (when path (re-matches #"(models|tunedModels)/((?:[A-Za-z0-9\-._~!$'()*+,;=:@/]|%(?!2F)[0-9A-F]{2})+)" path))
        ;; URLDecoder reads forms, where a plus sign is a space.
        named (when id (java.net.URLDecoder/decode (str/replace id "+" "%2B") "UTF-8"))
        bad?  #(some #{"" "." ".."} (str/split % #"/" -1))
        usable? (not (or (re-find #"\.\.|[?&]" model) (bad? (str/replace-first model #"^(models|tunedModels)/" ""))))]
    (cover! (if path :sent :refused))
    (cond (not= usable? (nil? error)) {:class :usable :detail [path (str error)]}
          error (when (or path (not= :tools.agents.gemini/invalid-request (:type (ex-data error)))) {:class :refusal :detail (str error)})
          (nil? id) {:class :segments :detail path}
          (bad? named) {:class :dots :detail path}
          (not (contains? (cond-> #{(str prefix "/" named)} (= "models" prefix) (conj named)) model)) {:class :name :detail [model path]})))

(deftest a-model-name-keeps-its-segments-or-is-refused ; R122
  (sim/check! "gemini, model names" {:gen (fn [r] (str (pick r ["" "" "models/" "tunedModels/" "models"]) (weighted r [[3 (sim/text r 3)] [2 (str "gemini" (sim/text r 1))] [2 (str/join "/" (many r 1 3 #(pick r ["a" "b c" "%2F" "" "." ".." "é"])))] [1 (pick r ["" "." ".."])]])))
                                     :check check-name :smaller sim/smaller :n 700}))