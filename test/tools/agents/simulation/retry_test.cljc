(ns tools.agents.simulation.retry-test
  "The retry loop, and Gemini and TypeSafe on top of it, against models of
   their documents: which answers are sent again, how often, with which
   credential, and how a call ends."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.gemini :as g]
            [tools.agents.retry :as retry]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? drop-each cover!]]
            [tools.agents.token :as token]
            [tools.agents.typesafe :as ts]))

;; ---------------------------------------------------------------------------
;; tools.agents.retry/with-retries with every option at random
;; ---------------------------------------------------------------------------

(defn- loop-case [r]
  {:max (pick r [0 1 2 3 4]) :rethrow? (one-in? r 2) :refresh (pick r [nil true false]) :every? (one-in? r 2)
   :script (many r 1 12 #(weighted r [[2 :ok] [3 :401] [6 :bad] [3 :throw] [1 :typed] [1 :fatal]]))})

(defn- loop-model
  "[how it ended, what happened in order]; :refresh is what :on-unauthorized
   answers, nil for none."
  [{:keys [max rethrow? refresh every? script]}]
  (loop [[x & more] (concat script (repeat :ok)) n 0 refreshed? false log []]
    (let [log    (conj log [:prepare n] [:attempt n])
          first? (and (= x :401) (some? refresh) (not refreshed?))
          log2   (cond-> log (or first? (and (= x :401) refreshed? every?)) (conj :invalidate))]
      (cond
        (and (= x :typed) rethrow?)                    [:threw log]
        (and first? refresh)                           (recur more n true log2)
        (and (#{:bad :throw :typed} x) (< n max))      (recur more (inc n) refreshed? (conj log2 [:sleep n x]))
        :else                                          [[x n refreshed?] log2]))))

(defn- loop-actual [{:keys [max rethrow? refresh every? script]}]
  (let [log  (atom [])
        note (fn [x] (swap! log conj x) nil)
        left (atom (concat script (repeat :ok)))
        kind (fn [{:keys [response error]}] (or response (:kind (ex-data error))))
        end  (try
               (retry/with-retries
                (cond-> {:max-retries max
                         :prepare     (fn [n] (note [:prepare n]) n)
                         :attempt     (fn [n]
                                        (note [:attempt n])
                                        (let [x (first @left)]
                                          (swap! left rest)
                                          (if (#{:throw :typed} x) (throw (ex-info "boom" {:kind x})) x)))
                         :rethrow?    (fn [e] (and rethrow? (= :typed (:kind (ex-data e)))))
                         :unauthorized? #(= :401 (:response %))
                         :invalidate-every-401? every?
                         :retryable?  #(contains? #{:bad :throw :typed} (kind %))
                         :delay       (fn [o] [:sleep (:retries-taken o) (kind o)])
                         :sleep!      note
                         :finish      (juxt kind :retries-taken (comp boolean :auth-retried?))}
                  (some? refresh) (assoc :on-unauthorized (fn [_] (note :invalidate) refresh))))
               (catch Exception _ :threw))]
    [end @log]))

(defn- check-loop [c]
  (let [model (loop-model c) actual (loop-actual c)]
    (cover! (if (= :threw (first model)) :threw (ffirst model)))
    (when (not= model actual) {:class :loop :detail [model actual]})))

(defn- shorter-script [c] (map #(assoc c :script %) (remove empty? (drop-each (:script c)))))

(deftest the-loop-does-what-its-docstring-says
  (sim/check! "retry, loop" {:gen loop-case :check check-loop :smaller shorter-script :n 3000}))

;; ---------------------------------------------------------------------------
;; Clients. One entry of :script per exchange, one of :tokens per token asked
;; ---------------------------------------------------------------------------

(def ^:private retried {:gemini #{408 429 500 502 503 504} :gemini-stream #{408 429 500 502 503 504} :typesafe #{429 529}})

(defn- client-case [r]
  (let [client (pick r [:gemini :gemini-stream :typesafe])]
    {:client client
     :source? (and (not= client :typesafe) (not (one-in? r 3)))
     :max-retries (pick r [0 0 1 2 3 5 nil])
     :script (many r 1 12 #(weighted r [[4 200] [3 401] [6 503] [4 429] [2 500] [2 529] [1 408] [1 400] [1 404] [1 409] [1 302]
                                        [2 :io] [2 :timeout] [1 :runtime] [1 :interrupt]]))
     :tokens (many r 1 8 #(weighted r [[12 :ok] [1 :throws] [1 nil] [1 ""] [1 "a\nb"]]))}))

(defn- client-model [{:keys [client source? max-retries script tokens]}]
  (let [budget (or max-retries (if (= client :typesafe) 2 4))]
    (loop [i 0 retries 0 refreshed? false used []]
      (let [token (if source? (nth tokens i :ok) :ok)
            x     (nth script i 200)
            end   (fn [e used] {:end e :used used :sleeps retries})
            used2 (conj used (if source? (str "t" i) "key"))
            left? (< retries budget)]
        (cond
          (= token :throws)                       (end :fetch-failure used)
          (not= token :ok)                        (end [:type "invalid-credentials"] used)
          (= x 200)                               (end :ok used2)
          (= x :interrupt)                        (end :interrupted used2)
          (and (= x 401) source? (not refreshed?)) (recur (inc i) retries true used2)
          (and left? (or (keyword? x) ((retried client) x))) (recur (inc i) (inc retries) refreshed? used2)
          (keyword? x)                            (end [:type "api-connection-error" retries (= x :timeout)] used2)
          :else                                   (end [:status x retries] used2))))))

(defn- client-actual [{:keys [client source? max-retries script tokens]}]
  (let [asked  (atom -1)
        used   (atom [])
        sleeps (atom [])
        source (reify token/TokenSource
                 (-token [_] (let [i (swap! asked inc) x (nth tokens i :ok)]
                               (case x :ok (str "t" i) :throws (throw (ex-info "no token" {})) x)))
                 (-invalidate [_ _] true))
        http   (fn [{:keys [headers]}]
                 (let [x (nth script (count @used) 200)]
                   (swap! used conj (str/replace (or (get headers "authorization") (get headers "x-goog-api-key")) "Bearer " ""))
                   (case x
                     :io        (throw (java.io.IOException. "io"))
                     :timeout   (throw (java.net.http.HttpTimeoutException. "late"))
                     :runtime   (throw (IllegalStateException. "boom"))
                     :interrupt (throw (InterruptedException.))
                     {:status x :headers {} :body (if (= x 200) "{}" "")})))
        opts   (cond-> {:base-url "http://x" :http http}
                 max-retries   (assoc :max-retries max-retries)
                 source?       (assoc :credential-source source)
                 (not source?) (assoc :api-key "key"))
        end    (binding [g/*sleep-fn* #(swap! sleeps conj %) ts/*sleep-fn* #(swap! sleeps conj %)]
                 (try
                   (case client
                     :gemini        (g/generate-content (g/client opts) "m" {})
                     :gemini-stream (g/generate-content-stream (g/client opts) "m" {})
                     :typesafe      (ts/decide (ts/client opts) {}))
                   :ok
                   (catch InterruptedException _ :interrupted)
                   (catch Exception e
                     (let [{:keys [type status retries-taken timeout?]} (ex-data e)]
                       (cond (= "no token" (ex-message e))                 :fetch-failure
                             status                                        [:status status retries-taken]
                             (= "api-connection-error" (some-> type name)) [:type (name type) retries-taken (boolean timeout?)]
                             type                                          [:type (name type)]
                             :else                                         [:untyped (str e)])))))]
    {:end end :used @used :sleeps (count @sleeps) :delays @sleeps}))

(defn- delay-ok? [client n ms]
  (let [doubled (bit-shift-left 1 n)]
    (if (= client :typesafe)
      (<= (dec (* 3/4 (min 8000 (* 500 doubled)))) ms (min 8000 (* 500 doubled)))
      (<= (min 60000 (* 1000 doubled)) ms (min 60000 (* 1000 (inc doubled)))))))

(defn- check-client [{:keys [client] :as c}]
  (let [model (client-model c) actual (client-actual c)]
    (cover! (let [end (:end model)] (if (vector? end) (vec (take 2 end)) end)))
    (cond (not= model (dissoc actual :delays)) {:class (if (= (:end model) (:end actual)) :count [:end (:end model)]) :detail [model actual]}
          (not (every? true? (map-indexed #(delay-ok? client %1 %2) (:delays actual)))) {:class :delay :detail actual})))

(defn- simpler-client-case [c]
  (concat (shorter-script c)
          (map #(assoc c :tokens %) (remove empty? (drop-each (:tokens c))))
          (when-not (= 0 (:max-retries c)) [(assoc c :max-retries 0) (assoc c :max-retries 1)])))

(deftest clients-send-again-what-their-documents-say
  (sim/check! "retry, clients" {:gen client-case :check check-client :smaller simpler-client-case :n 2000}))
