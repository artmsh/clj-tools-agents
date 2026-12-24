(ns tools.agents.simulation.sse-test
  "tools.agents.sse, and tools.agents.stream over bytes, against the WHATWG
   algorithm applied to the whole text at once."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? drop-each cover!]]
            [tools.agents.sse :as sse]
            [tools.agents.stream :as stream]))

(def ^:private bom (str (char 0xfeff)))
(def ^:private nul (str (char 0)))

(defn- text->lines
  "The lines of s, ended by CRLF, LF or CR, and what follows the last one."
  [s]
  (let [parts (str/split s #"\r\n|\n|\r" -1)] (cond-> parts (= "" (peek parts)) pop)))

(defn- model [s]
  (loop [[line & more :as lines] (text->lines (cond-> s (str/starts-with? s bom) (subs 1)))
         data [] type "" id nil retry nil events []]
    (cond
      (empty? lines) events
      (= "" line)    (recur more [] "" id retry
                            (cond-> events
                              (seq data) (conj {:event (if (= "" type) "message" type) :data (str/join "\n" data) :id id :retry retry})))
      :else
      (let [[_ field value] (re-matches #"(?s)([^:]*)(?::[ ]?(.*))?" line)
            value           (or value "")]
        (case field
          "data"  (recur more (conj data value) type id retry events)
          "event" (recur more data value id retry events)
          "id"    (recur more data type (if (str/includes? value nul) id value) retry events)
          "retry" (recur more data type id (or (when (re-matches #"[0-9]+" value) (parse-long (str/replace value #"^0+(?=.)" ""))) retry) events)
          (recur more data type id retry events))))))

(def ^:private values
  ["" " " "x" "  two" "{\"a\":1}" "a:b" ":" (str (char 0xe9)) (str (char 0xd83c) (char 0xdf89))
   (str "u" (char 0x2028) "v" (char 0x85) "w") nul (str bom "b") "\t" "[DONE]" "\f"])

(def ^:private retries ["10" "007" "" "-1" "1.5" "99999999999999999999" "9223372036854775807" (str (char 0x661)) "+3" " 5"])

(defn- line [r]
  (weighted r [[10 (str (pick r ["data:" "data: " "data: " "data: " "data:  " "data" "data :" "Data: "]) (pick r values))]
               [3  (str (pick r ["event:" "event: " "event"]) (pick r values))]
               [2  (str (pick r ["id:" "id: " "id"]) (pick r values))]
               [2  (str (pick r ["retry:" "retry: "]) (pick r retries))]
               [2  (str ":" (pick r values))]
               [1  (str (pick r ["foo: " " data: "]) (pick r values))]
               [11 ""]]))

(defn- gen [r]
  {:bom    (weighted r [[8 ""] [1 bom] [1 (str bom bom)]])
   :lines  (many r 0 24 #(vector (line r) (pick r ["\n" "\r" "\r\n"])))
   :cut?   (one-in? r 4)
   :cuts   (many r 0 12 #(.nextInt ^java.util.Random r 1000))
   :empty? (one-in? r 2)})

(defn- text [{:keys [bom lines cut?]}]
  (let [s (apply str bom (apply concat lines))] (cond-> s (and cut? (seq s)) (subs 0 (dec (count s))))))

(defn- pieces "The ranges between random places of 0 to n." [n cuts]
  (partition 2 1 (sort (distinct (concat [0 n] (map #(rem % (inc n)) cuts))))))

(defn- byte-stream [^String s cuts]
  (let [bs (.getBytes s "UTF-8")]
    (java.io.SequenceInputStream.
     (java.util.Collections/enumeration
      (java.util.ArrayList.
       ^java.util.Collection (mapv (fn [[a b]] (java.io.ByteArrayInputStream. bs (int a) (int (- b a)))) (pieces (count bs) cuts)))))))

(defn- check [{:keys [cuts empty?] :as c}]
  (let [s        (text c)
        expected (model s)
        chunks   (cond->> (map (fn [[a b]] (subs s a b)) (pieces (count s) cuts)) empty? (interpose ""))
        parsed   (vec (sse/chunks->events chunks))
        streamed (into [] (stream/open-event-stream {:request {} :send! (fn [_] {:status 200 :headers {} :body (byte-stream s cuts)})}))]
    (cover! [:events (min 5 (count expected))])
    (when (some #(str/ends-with? % "\r") (butlast chunks)) (cover! :cut-after-cr))
    (cond (not= expected parsed)   {:class :chunks :detail [expected parsed]}
          (not= expected streamed) {:class :bytes :detail [expected streamed]})))

(defn- smaller [c]
  (concat (map #(assoc c :lines %) (drop-each (:lines c)))
          (map #(assoc c :cuts %) (drop-each (:cuts c)))
          (for [[k v] {:bom "" :empty? false :cut? false} :when (not= v (k c))] (assoc c k v))))

(deftest events-do-not-depend-on-how-the-text-is-cut
  (sim/check! "sse" {:gen gen :check check :smaller smaller :n 1500}))
