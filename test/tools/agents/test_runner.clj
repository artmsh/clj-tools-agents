(ns tools.agents.test-runner
  "Runs the test suites on either runtime: `clojure -M:test-core`, `bb test-core`, and the same for
   the other names in `suites`.

   Test files are found by their names, never listed: every test/**/*_test.clj or .cljc belongs to
   exactly one suite, so a new file is run without being registered anywhere. A suite owns
   test/tools/agents/<suite>_test.cljc and everything under test/tools/agents/<suite>/; whatever no
   other suite owns is core. Fails on a failure or an error, and also when a file has no tests, when
   a deftest sits in a file whose name would hide it, when fewer tests ran than there are (a fixture
   that does not call its function, a test-ns-hook), or when a test file changed clojure.test, whose
   counts decide here.

   No request of a test leaves the machine: java.net.http is told of a proxy on a closed loopback port
   for every host but loopback, so the connection is refused and no name is looked up. Only a *_LIVE
   variable with the value 1, which the live tests ask for, lifts that."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]))

(def suites ["core" "anthropic" "openai" "gemini" "mcp" "fusion" "typesafe"])

(def ^:private root "test/")

(defn- source-files
  "Paths of the Clojure files below the test root, relative to it."
  []
  (->> (file-seq (io/file root))
       (map #(str/replace (str %) "\\" "/"))
       (filter #(re-find #"\.clj[a-z]*$" %))
       (map #(subs % (count root)))
       sort))

(defn- test-file? [path] (boolean (re-find #"_test\.cljc?$" path)))

(defn- suite-of [path]
  (or (some (fn [suite]
              (when (or (str/starts-with? path (str "tools/agents/" suite "/"))
                        (re-matches (re-pattern (str "tools/agents/" suite "_test\\.cljc?")) path))
                suite))
            suites)
      "core"))

(defn- path->ns [path]
  (-> path (str/replace #"\.cljc?$" "") (str/replace "/" ".") (str/replace "_" "-") symbol))

(defn- hidden-tests
  "Files with a deftest whose name does not end in _test.clj or _test.cljc."
  [paths]
  (filter #(and (not (test-file? %))
                (re-find #"(?m)^\s*\((?:[\w.-]+/)?deftest\s" (slurp (str root %))))
          paths))

(defn- tests-in [ns-sym] (filter (comp :test meta) (vals (ns-interns ns-sym))))

(defn- clojure-test
  "What clojure.test consists of at the moment: the values of its vars and its report methods."
  []
  [(update-vals (ns-interns 'clojure.test) deref) (methods t/report)])

(defn- fail! [& message]
  (binding [*out* *err*] (println (apply str "test-runner: " message)))
  (System/exit 1))

(defn- live? []
  (boolean (some (fn [[k v]] (and (str/ends-with? k "_LIVE") (= "1" v))) (System/getenv))))

(defn- stay-on-this-machine! []
  (doseq [[k v] {"http.proxyHost"  "127.0.0.1" "http.proxyPort"  "9" ; the discard port, closed
                 "https.proxyHost" "127.0.0.1" "https.proxyPort" "9"
                 "http.nonProxyHosts" "localhost|127.*|[::1]"}] ; for https too
    (System/setProperty k v)))

(defn -main
  "Run one suite, or print the names of all of them with --list."
  [& [suite]]
  (when (= "--list" suite)
    (run! println suites)
    (System/exit 0))
  (when-not (some #{suite} suites)
    (fail! "no suite " (pr-str suite) "; there are " (str/join ", " suites)))
  (when-not (live?) (stay-on-this-machine!))
  (let [paths (source-files)]
    (when-let [hidden (seq (hidden-tests paths))]
      (fail! "rename to *_test.clj[c], these tests would never run: " (str/join ", " hidden)))
    (let [original (clojure-test)
          nses (->> paths (filter test-file?) (filter #(= suite (suite-of %))) (mapv path->ns))]
      (when (empty? nses) (fail! "no test files in suite " suite))
      (apply require nses)
      (when-let [empties (seq (remove (comp seq tests-in) nses))]
        (fail! "no tests in " (str/join ", " empties)))
      (let [{:keys [test fail error]} (apply t/run-tests nses)
            all (count (mapcat tests-in nses))]
        (when (not= original (clojure-test)) (fail! "a test file changes clojure.test"))
        (when (< test all) (fail! "only " test " of " all " tests ran"))
        (System/exit (if (and (pos? test) (zero? (+ fail error))) 0 1))))))
