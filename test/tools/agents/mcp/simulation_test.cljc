(ns tools.agents.mcp.simulation-test
  "Random messages, streams, lists and answers against the model in
   tools.agents.mcp.simulation. The seeds are fixed, so a run repeats itself.
   A longer one, or one with other seeds:

     MCP_SIM_SEED=100 MCP_SIM_SEEDS=50 MCP_SIM_FACTOR=10 bb test-mcp

   runs seeds 100 to 149 with ten times the steps. A failure names its seed and
   the smallest case that still shows it."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.mcp.simulation :as simulation]))

(defn- setting [name default] (or (some-> (System/getenv name) parse-long) default))

(def ^:private seeds (let [first-seed (setting "MCP_SIM_SEED" 1)] (range first-seed (+ first-seed (setting "MCP_SIM_SEEDS" 3)))))
(def ^:private factor (setting "MCP_SIM_FACTOR" 1))

(deftest what-happens-is-what-the-model-says
  (doseq [[name [target steps]] simulation/targets]
    (testing (str name ", seeds " (first seeds) " to " (last seeds) ", factor " factor)
      (let [{:keys [failures] :as run} (binding [*err* (java.io.StringWriter.)]
                                         (simulation/run target {:seeds seeds :steps (* factor steps)}))]
        (is (<= (* steps (count seeds)) (:steps run)))
        (is (empty? failures)
            (str/join "\n" (for [[signature {:keys [count seed shrunk]}] failures]
                             (str (pr-str signature) ", " count " times, first with seed " seed ": " (pr-str shrunk)))))))))

(deftest the-cases-reach-what-they-are-made-for
  ;; a generator that lost its interesting cases would pass everything
  (doseq [[name expected] {:stdio [:echo :throw :date :print :not-json :array :no-usable-id :bad-meta :incomplete-meta :other-version :notification]
                           :stdio-legacy [:initialize :ping :echo]
                           :http [:param-header :name-header :method-header :version-header :foreign-origin :echo :notification]
                           :http-headers [:param-header :name-header :echo]
                           :streams [:listen :listen-badly :cancel :notify :call :end]
                           :lists [:ours :theirs]
                           :waiting [:ok :slow :throw :ask :answer :cancel]
                           :answers [:result :error :other-id :not-json :no-result :unknown-result-type]}
          :let [[{:keys [generate classes]} steps] (simulation/targets name)
                seen (set (mapcat classes (generate (java.util.Random. 1) (* 2 steps))))]]
    (is (empty? (remove seen expected)) name)))
