(ns static-check
  "Loads the code the way a user of the library would, on the runtime this file is run with:

     clojure -Sdeps '{:aliases {:root {:extra-paths [\".\"]}}}' -M:root script/static_check.clj
     bb -cp src:. script/static_check.clj

   - every namespace under src loads, under the name its path implies; on the JVM the compiler must
     have nothing to say about it (reflection, boxed loop arguments);
   - every namespace under examples loads (their -main, which would need a key, is not called);
   - deps.edn names no runtime dependency but Clojure itself (checked on the JVM run), and neither does
     .proposed-deps.edn, the deps.edn of a commit that the merge gate judges by main's checks;
   - under script/check.sh, the Java properties that keep the checks away from the user's home directory and
     from the network have reached this process.

   script/live_check.clj is left out: it calls a real endpoint when it is loaded. Lint reads it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def babashka? (some? (System/getProperty "babashka.version")))

(defn- namespaces
  "Names of the Clojure files below dir, relative to root (\"\" or \"src/\")."
  [root dir]
  (->> (file-seq (io/file (str root dir)))
       (map str)
       (filter #(re-find #"\.cljc?$" %))
       (map #(-> % (subs (count root)) (str/replace #"\.cljc?$" "") (str/replace "/" ".") (str/replace "_" "-") symbol))
       sort))

(defn- load-problem
  "nil when ns-sym loads silently, else what went wrong."
  [ns-sym]
  (let [err (java.io.StringWriter.)]
    (try
      (binding [*err* err] (require ns-sym))
      (when-not (str/blank? (str err)) (str err))
      (catch Throwable e
        (str ns-sym " does not load: " (str/join ": " (keep ex-message (take-while some? (iterate ex-cause e)))))))))

(defn- check! [what ns-syms]
  (println (count ns-syms) "namespaces under" what)
  (if (empty? ns-syms)
    [(str "no namespaces under " what)]
    (keep load-problem ns-syms)))

(defn- isolation-problems
  "What is wrong with the properties script/check.sh passes, when it started this process."
  []
  (when-let [tmp (System/getenv "CHECK_TMP")]
    (concat
     (for [property ["user.home" "java.io.tmpdir"]
           :let [value (System/getProperty property)]
           :when (not (str/starts-with? (str value) tmp))]
       (str property " is " value ", not below " tmp))
     (for [property ["http.proxyHost" "https.proxyHost"]
           :when (not= "127.0.0.1" (System/getProperty property))]
       (str property " is not set, so the checks could reach the network")))))

(defn- dependency-problems []
  (for [file ["deps.edn" ".proposed-deps.edn"]
        :when (.exists (io/file file))
        :let [deps (keys (:deps (edn/read-string (slurp file))))]
        :when (not= '[org.clojure/clojure] deps)]
    (str file " has runtime dependencies: " (str/join ", " deps))))

(let [problems (concat
                (isolation-problems)
                (when-not babashka? (dependency-problems))
                (binding [*warn-on-reflection* (not babashka?)]
                  (doall (check! "src" (namespaces "src/" "tools"))))
                (doall (check! "examples" (namespaces "" "examples"))))]
  (run! println problems)
  (when (seq problems) (System/exit 1)))
