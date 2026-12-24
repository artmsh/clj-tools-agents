(ns tools.agents.simulation.red-test
  "RED until ruled on: laws of the core namespaces that do not hold yet, one
   test per defect. Not to be merged as it is."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.http :as http]
            [tools.agents.schema :as schema]
            [tools.agents.simulation :as sim :refer [pick many]]
            [tools.agents.test-support :refer [start-raw-server!]]
            [tools.agents.validate :as validate]))

(def ^:private answer "HTTP/1.1 200 OK\r\nconnection: close\r\ncontent-length: 2\r\n\r\n{}")

(deftest a-header-value-called-usable-arrives-unchanged
  (let [{:keys [port heads stop!]} (start-raw-server! answer)]
    (try
      (sim/check! "http, header text"
                  {:gen     (sim/mixed (fn [r] (str "k" (apply str (many r 0 3 #(pick r ["a" "-" (char 0xe9) (char 0x80) (char 0xff) (char 0x100)]))) "z")))
                   :check   (fn [value]
                              (when-not (validate/header-value-problem value)
                                (let [before (count @heads)]
                                  (http/request! {:method :get :url (str "http://127.0.0.1:" port "/p") :headers {"x-a" value}})
                                  (let [line (some #(when (str/starts-with? (str/lower-case %) "x-a:") (str/trim (subs % 4))) (get @heads before))]
                                    (when (not= value line) {:class :changed :detail line})))))
                   :smaller sim/smaller
                   :n       40})
      (finally (stop!)))))

(deftest a-query-is-sent-whatever-the-url-ends-with
  (let [{:keys [port heads stop!]} (start-raw-server! answer)]
    (try
      (sim/check! "http, query of a url"
                  {:gen     (sim/mixed (fn [r] (str "/p" (pick r ["" "?a=1" "?"]) (pick r ["" "#" "#f" "#f?x"]))))
                   :check   (fn [path]
                              (let [before (count @heads)]
                                (http/request! {:method :get :url (str "http://127.0.0.1:" port path) :query {"q" "1"}})
                                (let [line (first (get @heads before))]
                                  (when-not (re-find #"[?&]q=1 " line) {:class :lost :detail line}))))
                   :smaller sim/smaller
                   :n       30})
      (finally (stop!)))))

(deftest a-schema-loses-no-property
  (sim/check! "schema, names"
              {:gen   (sim/mixed (fn [r] (vec (distinct (many r 1 3 #(pick r ["a" :a "b" :b]))))))
               :check (fn [names]
                        (let [made (try (get (schema/object (into {} (map-indexed (fn [i n] [n {"title" (str i)}])) names)) "properties")
                                        (catch clojure.lang.ExceptionInfo _ :refused))]
                          (when-not (or (= :refused made) (= (count names) (count made))) {:class :lost :detail made})))
               :smaller sim/drop-each
               :n     100}))
