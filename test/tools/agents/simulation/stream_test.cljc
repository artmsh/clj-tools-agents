(ns tools.agents.simulation.stream-test
  "tools.agents.stream/open-event-stream against a model of its docstring: what
   reaches the reducer, how the reduce ends and what outcome says, with close!
   at every place, on injected bodies and on sockets."
  (:require [clojure.test :refer [deftest]]
            [tools.agents.json :as json]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? drop-each cover!]]
            [tools.agents.stream :as stream]
            [tools.agents.test-support :refer [input-stream start-abort-server!]]))

(defn- gen
  "A stream of :kind :string, :bytes or :input from an injected request fn, or
   from a socket: :cut ends inside the chunked body, :silent stays open."
  [kinds]
  (fn [r]
    {:kind        (pick r kinds)
     :events      (many r 0 9 #(weighted r [[12 :data] [1 :done] [1 :undecodable] [1 :comment]]))
     :unfinished? (one-in? r 3)
     :per-chunk   (pick r [1 2 100])
     :done?       (one-in? r 2)
     :map-errors? (one-in? r 2)
     :act         (when-not (one-in? r 3) [(pick r [:close :close :close-elsewhere :close-throw :close-reduced :throw :reduced]) (pick r (range 6))])
     :closed?     (one-in? r 12)
     :then        (pick r [nil :reduce :close])}))

(defn- text [i event]
  (case event :data (str "data: " i "\n\n") :done "data: [DONE]\n\n" :undecodable "data: {x\n\n" :comment ": ping\n\n"))

(defn- model
  "[result of the reduce, events the reducer saw, outcome]."
  [{:keys [kind events done? act closed? map-errors?]}]
  (if closed?
    [:ok [] :cancelled]
    (loop [[[i event] & more :as left] (map-indexed vector events) seen []]
      (if (empty? left)
        (case kind
          :cut    [(if map-errors? :mapped :io) seen :failed]
          :silent [:ok seen :cancelled]
          [:ok seen :eof])
        (let [seen2 (conj seen i)]
          (cond
            (= event :comment)               (recur more seen)
            (and (= event :done) done?)      [:ok seen :done]
            (not= event :data)               [:undecodable seen :failed]
            (= (dec (count seen2)) (second act))
            (case (first act)
              (:close :close-elsewhere :close-reduced) [:ok seen2 :cancelled]
              :close-throw                             [:own seen2 :cancelled]
              :throw                                   [:own seen2 :failed]
              :reduced                                 [:ok seen2 :reduced])
            :else                            (recur more seen2)))))))

(defn- body [kind parts]
  (let [all (apply str parts)]
    (case kind
      :string all
      :bytes  (.getBytes ^String all "UTF-8")
      :input  (java.io.SequenceInputStream.
               (java.util.Collections/enumeration (java.util.ArrayList. ^java.util.Collection (mapv input-stream parts)))))))

(defn- open [{:keys [kind done? map-errors?]} parts port]
  (stream/open-event-stream
   (cond-> {:request {:method :get :url (str "http://127.0.0.1:" port "/")}
            :decode  #(try (json/read-json %) (catch Exception e (throw (ex-info "undecodable" {:kind :undecodable} e))))}
     (nil? port) (assoc :send! (fn [_] {:status 200 :headers {} :body (body kind parts)}))
     done?       (assoc :done? #(= "[DONE]" (:data %)))
     map-errors? (assoc :on-read-error #(ex-info "mapped" {:kind :mapped} %)))))

(defn- reducer [s seen [what at]]
  (fn [acc {:keys [data]}]
    (let [n   (count (swap! seen conj data))
          acc (conj acc data)
          own #(throw (ex-info "own" {:kind :own}))]
      (if (= n (some-> at inc))
        (case what
          :close           (do (stream/close! s) acc)
          :close-elsewhere (do (deref (future (stream/close! s)) 20000 nil) acc)
          :close-throw     (do (stream/close! s) (own))
          :close-reduced   (do (stream/close! s) (reduced acc))
          :throw           (own)
          :reduced         (reduced acc))
        acc))))

(defn- check [{:keys [kind events unfinished? per-chunk act closed? then] :as c}]
  (let [parts  (cond-> (mapv #(apply str %) (partition-all per-chunk (map-indexed text events))) unfinished? (conj "data: 9"))
        ;; A socket closed right after its last write can lose that write: see start-abort-server!.
        server (when (#{:cut :silent} kind)
                 (start-abort-server! 0 {:headers {"content-type" "text/event-stream"} :chunks parts :close-delay-ms (if (= kind :cut) 100 30000)}))]
    (try
      (let [[_ expected outcome :as m] (model c)
            s      (open c parts (:port server))
            seen   (atom [])
            _      (when closed? (stream/close! s))
            result (future (try (reduce (reducer s seen act) [] s) (catch Exception e e)))]
        ;; Nothing but close! ends the read of a silent server.
        (when (and (= kind :silent) (= outcome :cancelled) (not closed?))
          (let [end (+ (System/currentTimeMillis) 20000)]
            (while (and (< (count @seen) (count expected)) (< (System/currentTimeMillis) end)) (Thread/sleep 1)))
          (Thread/sleep 5)
          (stream/close! s))
        (let [r      (deref result 20000 :hangs)
              actual [(cond (vector? r)                    (if (= r expected) :ok [:returned r])
                            (instance? java.io.IOException r) :io
                            (instance? Exception r)        (or (:kind (ex-data r)) (str r))
                            :else                          r)
                      @seen (stream/outcome s)]
              later  (case then
                       :reduce (try (reduce conj [] s) (catch Exception e (:type (ex-data e))))
                       :close  (do (stream/close! s) (stream/outcome s))
                       nil)]
          (cover! [kind outcome])
          (cond (not= m actual) {:class [kind (mapv = m actual)] :detail [m actual]}
                (not= later (case then :reduce ::stream/consumed :close outcome nil)) {:class [:later then] :detail later})))
      (finally (when server ((:stop! server)))))))

(defn- smaller [c]
  (concat (map #(assoc c :events %) (drop-each (:events c)))
          (for [[k v] {:unfinished? false :then nil :done? false :map-errors? false :per-chunk 100 :act nil} :when (not= v (k c))]
            (assoc c k v))))

(deftest injected-bodies
  (sim/check! "stream, injected bodies" {:gen (gen [:string :bytes :input]) :check check :smaller smaller :n 1500}))

(deftest sockets
  (sim/check! "stream, sockets" {:gen (gen [:cut :silent]) :check check :smaller smaller :n 40}))
