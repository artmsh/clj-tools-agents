(ns tools.agents.fusion.properties-test
  "Fusion gives the same result whatever the order in which providers end."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.fusion :as fusion]
            [tools.agents.simulation :as sim :refer [pick many cover!]])
  (:import [java.util ArrayList Collections]))

(defn- fuse-case [r]
  (let [outcomes (many r 0 5 #(pick r ["one" "two\nlines" " padded " "" "  " nil 5 :exception :error]))]
    {:outcomes outcomes
     :order    (vec (doto (ArrayList. ^java.util.Collection (range (count outcomes))) (Collections/shuffle r)))}))

(defn- specs "A spec per outcome; provider i ends after the one before it in order." [{:keys [outcomes order]}]
  (let [ended  (mapv (fn [_] (promise)) outcomes)
        before (into {} (map (fn [[a b]] [b a])) (partition 2 1 order))]
    (map-indexed (fn [i outcome]
                   {:id i :provider :fake
                    :call (fn [_ prompt]
                            (when-let [j (before i)] (deref (ended j) 5000 nil))
                            (deliver (ended i) true)
                            (case outcome
                              :exception (throw (ex-info "why" {:i i}))
                              :error     (throw (AssertionError. "why"))
                              {:text outcome :response [prompt i]}))})
                 outcomes)))

(defn- check-fuse [{:keys [outcomes] :as c}]
  (let [{:keys [status answer texts results]} (fusion/fuse (specs c) "p")
        want (filterv #(and (string? %) (not (str/blank? %))) outcomes)]
    (cover! [status (count outcomes)])
    (cond (not= want texts)                                      {:class :texts :detail texts}
          (not= (when (seq want) (str/join "\n" want)) answer)   {:class :answer :detail answer}
          (not= (if (seq want) :ok :error) status)               {:class :status :detail status}
          (not= (range (count outcomes)) (map :id results))      {:class :order :detail (map :id results)}
          :else (some (fn [[i outcome result]]
                        (when-not (if (keyword? outcome)
                                    (and (= :error (:status result)) (instance? Throwable (:error result)))
                                    (= [:ok outcome ["p" i]] ((juxt :status :text :response) result)))
                          {:class :result :detail [outcome result]}))
                      (map vector (range) outcomes results)))))

(deftest a-fusion-does-not-depend-on-who-ends-first
  (sim/check! "fusion, order" {:gen (sim/mixed fuse-case) :check check-fuse :n 120}))
