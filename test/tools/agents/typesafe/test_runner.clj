(ns tools.agents.typesafe.test-runner
  "Entry point for `clojure -M:test-typesafe` and `bb test-typesafe`."
  (:require [clojure.test :as t]
            tools.agents.typesafe-test))

(def suites
  ['tools.agents.typesafe-test])

(defn -main [& _]
  (let [{:keys [fail error]} (apply t/run-tests suites)]
    (System/exit (if (pos? (+ fail error)) 1 0))))
