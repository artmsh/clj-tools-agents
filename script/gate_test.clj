(ns gate-test
  "The test of the merge gate (hooks/), one of the gate's own checks: bb script/gate_test.clj

   Every test makes a repository in a temporary directory, with this checkout's hooks/, script/check.sh,
   script/lint.sh and script/test-all.sh, and stub tools on PATH: clojure, bb and clj-kondo that fail when
   the tree holds a file named after the fault. So the real scripts decide, in a second instead of a minute.

   The real repository is out of reach: git gets an environment of its own without any GIT_ variable of
   the caller, looks for no repository above the temporary directory, and is not started outside it."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [clojure.test :as t :refer [deftest is testing]]))

(def here (fs/canonicalize (fs/parent (fs/parent *file*))))

(def ^:dynamic *tmp* "The temporary directory of the running test." nil)
(def ^:dynamic *env* "Added to the environment of every command." {})

(def real-bb "The bb this test runs on; the others use the stub." (str (fs/which "bb")))

(defn- repo [] (fs/path *tmp* "repo"))
(defn- stubs [] (str (fs/path *tmp* "bin")))

(defn- run
  "Run a command below *tmp*. Returns {:exit n :out <stdout and stderr>}."
  [dir & command]
  (assert (and *tmp* (fs/starts-with? (fs/canonicalize dir) *tmp*)) (str "not a throwaway directory: " dir))
  (-> (apply process/shell
             {:dir (str dir) :continue true :out :string :err :out
              :extra-env nil
              :env (merge {"PATH" (str (stubs) ":/usr/bin:/bin") "GATE_PATH" (str (stubs) ":/usr/bin:/bin")
                           "HOME" (str (fs/path *tmp* "home")) "TMPDIR" (str (fs/path *tmp* "tmp"))
                           "GIT_CEILING_DIRECTORIES" (str *tmp*) "GIT_CONFIG_NOSYSTEM" "1" "GIT_CONFIG_GLOBAL" "/dev/null"
                           "GIT_AUTHOR_NAME" "t" "GIT_AUTHOR_EMAIL" "t@t" "GIT_COMMITTER_NAME" "t" "GIT_COMMITTER_EMAIL" "t@t"
                           "GIT_EDITOR" "true"
                           ;; what the checks must never see
                           "OPENAI_API_KEY" "secret" "ANTHROPIC_LIVE" "1" "GOOGLE_GEMINI_BASE_URL" "http://real.invalid"}
                          *env*)}
             command)
      (select-keys [:exit :out])))

(defn- git* [& args] (apply run (repo) "git" args))

(defn- git
  "git, which must succeed; returns its output."
  [& args]
  (let [{:keys [exit out]} (apply git* args)]
    (when-not (zero? exit) (throw (ex-info (str "git " (str/join " " args) ": " out) {:exit exit})))
    (str/trim out)))

(defn- head ([] (head "main")) ([rev] (git "rev-parse" rev)))
(defn- spit-in [path content]
  (let [f (fs/path (repo) path)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) content)))

(defn- commit!
  "Commit new files, each holding its own name, on the current branch."
  [& files]
  (doseq [f files] (spit-in f f))
  (git "add" "-A")
  (git "commit" "-q" "--allow-empty" "-m" (str "add " (str/join " " files))))

(defn- branch!
  "A branch off main with one commit that adds the files; main is checked out again."
  [name & files]
  (git "checkout" "-q" "-b" name "main")
  (apply commit! files)
  (git "checkout" "-q" "main"))

(defn- runs
  "How often the checks ran, as far as the static checks: each run starts them once on the JVM."
  []
  (let [f (fs/path *tmp* "runs")]
    (if (fs/exists? f) (count (fs/read-all-lines f)) 0)))

(defn- stub! [name & lines]
  (let [f (fs/path (stubs) name)]
    (spit (str f) (str "#!/bin/sh\n[ \"$1\" = --version ] || [ \"$1\" = -version ] && { echo stub 1; exit 0; }\n"
                       (str/join "\n" lines) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")))

(defn- install-stubs!
  "Tools that find their faults as files in the directory they run in."
  []
  (fs/create-dirs (stubs))
  (doseq [tool ["git" "bash" "perl"]]
    (fs/create-sym-link (fs/path (stubs) tool) (or (fs/which tool) (throw (ex-info (str "no " tool) {})))))
  (stub! "java")
  (let [tests ["[ ! -e early-exit ] || exit 0"
               "for a; do case $a in *test-*) suite=${a##*test-} ;; esac; done"
               "[ ! -e \"red-${0##*/}-$suite\" ] || { echo 'FAIL in (a-test)'; exit 1; }"
               "[ ! -e red-test ] || { echo 'FAIL in (a-test)'; exit 1; }"
               "[ ! -e no-tests ] || { echo 'Ran 0 tests containing 0 assertions.'; exit 0; }"
               "echo 'Ran 3 tests containing 4 assertions.'"]]
    (stub! "clj-kondo"
           "[ ! -e .clj-kondo/imports ] || echo 'imported configuration in force'"
           (str "[ ! -e src/hang ] || { sleep 600 & echo $! >'" (fs/path *tmp* "sleeper") "'; wait; }")
           "[ ! -e src/lint ] || { echo 'src/lint: warning'; exit 2; }")
    (apply stub! "clojure"
           "[ -z \"$OPENAI_API_KEY$ANTHROPIC_LIVE$GOOGLE_GEMINI_BASE_URL$GIT_DIR$GIT_INDEX_FILE\" ] || { echo 'the environment leaks'; exit 1; }"
           (str "[ \"$HOME\" != '" (fs/path *tmp* "home") "' ] || { echo 'HOME is not temporary'; exit 1; }")
           (str "case $* in *static_check.clj*) echo run >>'" (fs/path *tmp* "runs") "'")
           "[ ! -e red-static ] && ! grep -qs a-dependency deps.edn .proposed-deps.edn; exit ;; esac"
           "grep -qs switched-off deps.edn && { echo 'Ran 1 tests'; exit 0; }"
           tests)
    (apply stub! "bb"
           "case $* in *--list*) echo core; echo anthropic; exit 0 ;; *gate_test.clj*) [ ! -e red-gate ] && echo 'Ran 1 tests'; exit ;;"
           "*static_check.clj*) exit 0 ;; esac"
           "grep -qs switched-off bb.edn && { echo 'Ran 1 tests'; exit 0; }"
           tests)))

(defn- with-repo [f]
  (binding [*tmp* (fs/canonicalize (fs/create-temp-dir {:prefix "gate-test."}))]
    (try
      (doseq [d ["repo" "home" "tmp"]] (fs/create-dirs (fs/path *tmp* d)))
      (install-stubs!)
      (git "init" "-q" "-b" "main")
      (fs/copy-tree (fs/path here "hooks") (fs/path (repo) "hooks"))
      (fs/create-dirs (fs/path (repo) "script"))
      (doseq [s ["check.sh" "lint.sh" "test-all.sh"]] (fs/copy (fs/path here "script" s) (fs/path (repo) "script" s)))
      (doseq [f ["src/tools/agents/a.cljc" "test/tools/agents/b.cljc" "examples/c.clj"]] (spit-in f "(ns a)\n"))
      (doseq [f [".clj-kondo/config.edn" "deps.edn" "bb.edn"]] (spit-in f "{}"))
      (commit! "base")
      (is (zero? (:exit (run (repo) "hooks/install"))))
      (f)
      (finally (fs/delete-tree *tmp* {:force true})))))

(t/use-fixtures :each with-repo)

(defn- refused
  "The command fails, says why, and main stays."
  [says & args]
  (let [before (head)
        {:keys [exit out]} (apply git* args)]
    (is (not (zero? exit)) (str "went through: git " (str/join " " args)))
    (is (str/includes? out says) (str "git " (str/join " " args) ": " out))
    (is (= before (head)) (str "main moved: git " (str/join " " args)))
    out))

(defn- tidy!
  "Back to main as it is, whatever a refused command left behind."
  []
  (doseq [op ["merge" "rebase"]] (git* op "--abort"))
  (git "checkout" "-qf" "main")
  (git "reset" "-q" "--hard" "main"))

(def routes
  "Every way to move main to the branch work: [detached? & git arguments]."
  [[false "merge" "-q" "--ff-only" "work"]
   [false "merge" "-q" "--no-ff" "--no-edit" "work"]
   [false "merge" "-q" "--no-verify" "--no-ff" "--no-edit" "work"]
   [false "reset" "-q" "--hard" "work"]
   [false "rebase" "-q" "work"]
   [false "cherry-pick" "work"]
   [false "pull" "-q" "--ff-only" "." "work"]
   [false "update-ref" "refs/heads/main" "work"]
   [true "branch" "-f" "main" "work"]
   [true "fetch" "-q" "." "work:main"]
   [true "push" "-q" "." "work:main"]])

(deftest a-failing-commit-is-refused-by-every-route
  (branch! "work" "src/lint")
  (doseq [[detached? & args] routes]
    (when detached? (git "checkout" "-q" "--detach"))
    (apply refused "gate: REFUSED: main stays" args)
    (tidy!))
  (testing "committing on main, with and without --no-verify"
    (spit-in "src/lint" "")
    (git "add" "-A")
    (is (str/includes? (refused "gate: REFUSED" "commit" "-m" "red") "still staged"))
    (refused "gate: REFUSED" "commit" "--no-verify" "-m" "red")
    (is (= "A  src/lint" (git "status" "--porcelain"))))
  (testing "a push from another clone"
    (tidy!)
    (git "checkout" "-q" "--detach")
    (is (zero? (:exit (run *tmp* "git" "clone" "-q" "repo" "clone"))))
    (let [before (head) clone (fs/path *tmp* "clone")]
      (run clone "git" "checkout" "-q" "-b" "mine" "origin/work")
      (run clone "git" "commit" "-q" "--allow-empty" "-m" "mine")
      (let [{:keys [exit out]} (run clone "git" "push" "-q" "origin" "mine:main")]
        (is (not (zero? exit)))
        (is (str/includes? out "gate: REFUSED") out))
      (is (= before (head))))))

(deftest a-passing-commit-gets-in-by-every-route-and-is-checked-once
  (let [base (head)]
    (branch! "work" "green")
    (doseq [[detached? & args] routes]
      (when detached? (git "checkout" "-q" "--detach"))
      (apply git args)
      (is (= (head "work^{tree}") (head "main^{tree}")) (str args))
      (git "checkout" "-qf" "main")
      (git "reset" "-q" "--hard" base))
    (is (= 1 (runs)) "one tree, so one run; going back to the ancestor runs nothing")
    (commit! "direct")
    (is (= 2 (runs)))))

(deftest a-check-by-hand-makes-the-merge-immediate
  (branch! "work" "green")
  (is (zero? (:exit (run (repo) "hooks/reference-transaction" "check" "work"))))
  (git "merge" "-q" "--no-ff" "--no-edit" "work")
  (is (= 1 (runs))))

(deftest every-check-refuses-on-its-own
  (doseq [[file says] {"src/lint" "FAILED lint" "red-static" "FAILED static" "red-test" "FAILED test"
                       "no-tests" "no tests ran" "early-exit" "no tests ran" "red-gate" "FAILED gate"}]
    (branch! file file)
    (refused says "merge" "-q" "--ff-only" file)
    (tidy!))
  (testing "a refusal is not remembered as a pass"
    (let [n (runs)]
      (refused "FAILED test" "update-ref" "refs/heads/main" "red-test")
      (is (= (inc n) (runs)))))
  (testing "a tree without the checks"
    (git "checkout" "-q" "-b" "bare" "main")
    (git "rm" "-q" "script/check.sh")
    (git "commit" "-q" "-m" "no checks")
    (git "checkout" "-q" "main")
    (refused "has no script/check.sh" "merge" "-q" "--ff-only" "bare")))

(deftest a-failing-suite-does-not-keep-the-others-from-running
  (doseq [[file failed] {"red-clojure-core" "JVM core" "red-bb-core" "Babashka core" "red-bb-anthropic" "Babashka anthropic"}]
    (spit-in file "")
    (let [{:keys [exit out]} (run (repo) "bash" "script/check.sh" "test")]
      (is (= 1 exit))
      (is (= [(str "FAILED " failed " (exit 1)")] (re-seq #"(?m)^FAILED .*\)" out)))
      (is (= 3 (count (re-seq #"(?m)^Ran 3 tests" out))) out))
    (fs/delete (fs/path (repo) file))))

(deftest a-missing-tool-refuses
  (branch! "work" "green")
  (fs/delete (fs/path (stubs) "clj-kondo"))
  (refused "clj-kondo is not on PATH" "merge" "-q" "--ff-only" "work"))

(deftest a-run-that-hangs-is-ended-with-all-it-started
  (branch! "work" "src/hang")
  (binding [*env* {"GATE_LIMIT" "15"}] ; enough to reach the hang, in the first check, on a loaded machine
    (refused "did not end within 15 s" "update-ref" "refs/heads/main" "work"))
  (let [pid (str/trim (slurp (str (fs/path *tmp* "sleeper"))))]
    (is (not (zero? (:exit (run *tmp* "ps" "-p" pid)))) "the test's own child is gone too")))

(deftest moves-that-need-no-check
  (branch! "work" "red-test")
  (is (zero? (runs)) "commits on other branches")
  (git "checkout" "-q" "--detach")
  (git "commit" "-q" "--allow-empty" "-m" "detached")
  (git "checkout" "-q" "main")
  (let [before (head)]
    (git "pack-refs" "--all")
    (git "gc" "-q")
    (is (= before (head))))
  (is (zero? (runs)) "packing refs is no deletion of main")
  (let [base (head)
        loose (fs/path (repo) ".git/refs/heads/main")]
    (commit! "green")
    (testing "the ways to pack refs, each with a loose main to delete"
      (doseq [[to & args] [[base "gc" "-q"]
                           ["main@{1}" "-C" "." "-c" "a.b=c" "--no-pager" "pack-refs" "--all"]
                           [base "--git-dir" ".git" "pack-refs" "--all"]
                           ["main@{1}" "maintenance" "run" "--quiet" "--task=pack-refs"]]]
        (git "update-ref" "refs/heads/main" to)
        (let [before (head)]
          (is (fs/exists? loose))
          (apply git args)
          (is (not (fs/exists? loose)) (str args))
          (is (= before (head)))))))
  (is (= 1 (runs))))

(deftest the-runner-lets-nothing-leave-the-machine ; R114
  (let [dir    (fs/path *tmp* "suite")
        runner "test/tools/agents/test_runner.clj"
        suite  (fn [live & forms]
                 (spit (str (fs/path dir "test/tools/agents/x_test.clj"))
                       (str "(ns tools.agents.x-test (:require [clojure.test :refer [deftest is]]))\n"
                            (str/join "\n" (map pr-str forms))))
                 (binding [*env* {"ANTHROPIC_LIVE" live}]
                   (run dir real-bb "-cp" "test" "-m" "tools.agents.test-runner" "core")))
        port   '(defn port [] [(System/getProperty "http.proxyPort") (System/getProperty "https.proxyPort")])
        fetch  '(defn fetch [url]
                  (try (.statusCode (.send (-> (java.net.http.HttpClient/newBuilder)
                                               (.connectTimeout (java.time.Duration/ofSeconds 20))
                                               .build)
                                           (.build (java.net.http.HttpRequest/newBuilder (java.net.URI/create url)))
                                           (java.net.http.HttpResponse$BodyHandlers/ofString)))
                       (catch Exception e (set (map #(.getSimpleName (class %)) (take-while some? (iterate ex-cause e)))))))
        ;; [answer of fetch, request line], with a server on a loopback port for the time of the call
        served '(defn served [f]
                  (with-open [server (java.net.ServerSocket. 0 5 (java.net.InetAddress/getByName "127.0.0.1"))]
                    (let [line (future (with-open [s (.accept server)]
                                         (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s)))
                                               first-line (.readLine in)]
                                           (while (seq (.readLine in)))
                                           (.write (.getOutputStream s) (.getBytes "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"))
                                           first-line)))]
                      [(f (.getLocalPort server)) (deref line 20000 :nothing-came)])))]
    (fs/create-dirs (fs/path dir "test/tools/agents"))
    (fs/copy (fs/path here runner) (fs/path dir runner))
    (let [{:keys [exit out]}
          (suite "0" port fetch served
                 '(def when-loaded (port))
                 '(deftest outside-is-refused-at-the-proxy
                    (is (= ["9" "9"] when-loaded) "set before a test file is loaded")
                    (doseq [url ["https://192.0.2.1/" "http://192.0.2.1/" "https://a.invalid/" "http://a.invalid/"]
                            :let [e (fetch url)]]
                      (is (contains? e "ConnectException") (str url e))
                      (is (not-any? e ["UnresolvedAddressException" "HttpConnectTimeoutException"]) (str url e))))
                 '(deftest a-name-goes-to-the-proxy-and-is-not-looked-up
                    (is (= [204 "GET http://a.invalid/x HTTP/1.1"]
                           (served (fn [port]
                                     (System/setProperty "http.proxyPort" (str port))
                                     (try (fetch "http://a.invalid/x")
                                          (finally (System/setProperty "http.proxyPort" "9"))))))))
                 '(deftest loopback-is-reached-without-the-proxy
                    (doseq [host ["127.0.0.1" "localhost"]]
                      (is (= [204 "GET /x HTTP/1.1"] (served (fn [port] (fetch (str "http://" host ":" port "/x"))))) host))))]
      (is (zero? exit) out)
      (is (str/includes? out "Ran 3 tests") out))
    (testing "live tests are let out"
      (let [{:keys [exit out]} (suite "1" port '(deftest a (is (= [nil nil] (port)))))]
        (is (zero? exit) out)))))

(deftest main-may-go-back-to-a-failing-commit-inside-a-merged-branch ; documented (R95)
  (git "checkout" "-q" "-b" "work" "main")
  (commit! "red-test")
  (git "rm" "-q" "red-test")
  (commit! "repaired")
  (git "checkout" "-q" "main")
  (refused "FAILED test" "reset" "-q" "--hard" "work~1")
  (tidy!)
  (git "merge" "-q" "--no-ff" "--no-edit" "work")
  (let [n (runs)]
    (git "reset" "-q" "--hard" "work~1")
    (is (= (head "work~1") (head)))
    (is (= n (runs)))))

(deftest what-would-leave-main-unchecked-is-refused
  (branch! "work" "red-test")
  (git "checkout" "-q" "--detach")
  (let [work (head "work")]
    (doseq [loose? [true false]]
      (when-not loose? (git "pack-refs" "--all"))
      (refused "main is not deleted" "branch" "-D" "main")
      (refused "main is not deleted" "update-ref" "-d" "refs/heads/main" (head))
      (refused "main is not deleted" "branch" "-m" "main" "other")
      (testing "a rename onto main: git deletes the branch first, and the refusal says how to undo that"
        (let [out (refused "main is not deleted" "branch" "-M" "work" "main")]
          (when-let [[_ command] (re-find #"gate:   git (branch work \S+)" out)] (apply git (str/split command #" ")))
          (when-let [[_ file] (re-find #"rm -f '(.*)'" out)] (fs/delete file))
          (is (= work (head "work")))))
      (git* "update-ref" "-d" "refs/heads/other")))
  (let [{:keys [exit out]} (git* "symbolic-ref" "refs/heads/main" "refs/heads/work")]
    ;; git before 2.46 calls no hook for a symbolic ref
    (when-not (zero? exit) (is (str/includes? out "another name for") out))))

(deftest a-rename-onto-main-is-not-taken-for-packing-refs
  (branch! "pack-refs-fix" "red-test")
  (git "branch" "pack-refs" "pack-refs-fix")
  (git "checkout" "-q" "--detach")
  (fs/create-dirs (fs/path (repo) "pack-refs"))
  (doseq [args [["branch" "-M" "pack-refs-fix" "main"]
                ["-C" "pack-refs" "branch" "-M" "pack-refs" "main"]]]
    (fs/delete-if-exists (fs/path (repo) ".git/logs/refs/.tmp-renamed-log"))
    (apply refused "main is not deleted" args)))

(deftest main-in-another-spelling-is-refused
  (branch! "work" "red-test")
  (git "checkout" "-q" "--detach")
  (doseq [ref ["refs/HEADS/main" "refs/Heads/main" "refs/heads/MAIN" "refs/HeadS/Main"]]
    (refused "gate: REFUSED" "update-ref" ref "work")
    (refused "" "push" "-q" "." (str "work:" ref)))) ; git itself may refuse it first

(deftest replacement-objects-are-ignored
  (branch! "work" "red-test")
  (testing "a failing commit that looks like main"
    (git "replace" "work" "main")
    (refused "FAILED test" "update-ref" "refs/heads/main" "work")
    (git "replace" "-d" (head "work")))
  (testing "a main that looks as if its hook did nothing"
    (git "checkout" "-q" "-b" "hookless" "main")
    (spit-in "hooks/reference-transaction" "#!/bin/sh\nexit 0\n")
    (commit! "weak")
    (git "checkout" "-q" "--detach" "main")
    (git "replace" "main" "hookless")
    (refused "FAILED test" "update-ref" "refs/heads/main" "work")))

(deftest the-files-that-say-what-runs-are-judged-too
  (doseq [file ["deps.edn" "bb.edn"]]
    (testing (str "suites switched off in " file)
      (git "checkout" "-q" "-b" file "main")
      (spit-in file "{} ; switched-off")
      (commit! "red-test")
      (git "checkout" "-q" "main")
      (refused "did not pass main's checks" "merge" "-q" "--ff-only" file)
      (tidy!)))
  (testing "a dependency, together with checks that allow it: main's checks see the new deps.edn"
    (git "checkout" "-q" "-b" "dependency" "main")
    (spit-in "deps.edn" "{:deps {a-dependency 1}}")
    (spit-in "script/check.sh" "#!/bin/sh\necho checks passed\n")
    (commit! "weak")
    (git "checkout" "-q" "main")
    (refused "did not pass main's checks" "merge" "-q" "--ff-only" "dependency")))

(deftest files-that-clojure-would-load-by-itself-or-instead-of-another-are-refused
  (let [check #(run (repo) "bash" "script/check.sh" "static")]
    (is (zero? (:exit (check))))
    (doseq [f ["user.clj" "src/user.cljc" "test/data_readers.clj" "test/clojure/test.clj" "tools/agents/a.clj"
               "src/tools/agents/b.clj" "test/tools/agents/b.bb" ".cpcache/1.cp"]]
      (spit-in f "")
      (git "add" "-f" f)
      (let [{:keys [exit out]} (check)]
        (is (= 1 exit) f)
        (is (str/includes? out (str/replace f #"^(src|test)/(tools/.*)\.\w+$" "$2")) out))
      (git "rm" "-q" "-f" f))))

(deftest lint-reads-no-configuration-but-the-tracked-one
  (spit-in ".clj-kondo/imports/a/b/config.edn" "{}")
  (let [{:keys [exit out]} (run (repo) "bash" "script/check.sh" "lint")]
    (is (zero? exit) out)
    (is (not (str/includes? out "imported")) out)))

(deftest the-runner-counts-what-ran
  (let [dir    (fs/path *tmp* "suite")
        file   (fs/path dir "test/tools/agents/x_test.clj")
        runner "test/tools/agents/test_runner.clj"
        suite  #(run dir real-bb "-cp" "test" "-m" "tools.agents.test-runner" %)
        core   (fn [& forms]
                 (spit (str file) (str "(ns tools.agents.x-test (:require [clojure.test :as t :refer [deftest is]]))\n"
                                       (str/join "\n" forms)))
                 (suite "core"))]
    (fs/create-dirs (fs/parent file))
    (fs/copy (fs/path here runner) (fs/path dir runner))
    (is (zero? (:exit (core "(deftest a (is true))"))))
    (is (= 1 (:exit (core "(deftest a (is false))"))))
    (testing "a suite without files, and a file without tests"
      (doseq [[says {:keys [exit out]}] {"no test files in suite gemini" (suite "gemini")
                                         "no tests in tools.agents.x-test" (core "(defn a [])")}]
        (is (= 1 exit) says)
        (is (str/includes? out says) out)))
    (doseq [[says & forms] [["only 1 of 2 tests ran" "(deftest a (is true))" "(deftest b (is false))" "(defn test-ns-hook [] (a))"]
                            ["only 0 of 1 tests ran" "(t/use-fixtures :once (fn [_run]))" "(deftest a (is false))"]
                            ["changes clojure.test" "(defmethod t/report :fail [_])" "(deftest a (is false))"]
                            ["changes clojure.test" "(alter-var-root #'t/do-report (constantly (fn [_])))" "(deftest a (is false))"]]]
      (let [{:keys [exit out]} (apply core forms)]
        (is (= 1 exit) out)
        (is (str/includes? out says) out)))
    (testing "a test in a file with another name, however deftest is written"
      (spit (str (fs/path dir "test/tools/agents/other.clj")) "(ns tools.agents.other (:require clojure.test))\n(clojure.test/deftest a)")
      (is (str/includes? (:out (core "(deftest a (is true))")) "would never run")))))

(deftest a-refused-fast-forward-or-merge-is-undone-by-the-printed-command
  (branch! "work" "src/lint" "new")
  (spit-in "mine" "untracked")
  (doseq [args [["merge" "-q" "--ff-only" "work"] ["merge" "-q" "--no-ff" "--no-edit" "work"] ["reset" "-q" "--hard" "work"]]]
    (let [out (apply refused "gate: REFUSED" args)
          [_ command] (re-find #"git (read-tree .*|merge --abort)" out)]
      (apply git (str/split command #" "))
      (is (= "?? mine" (git "status" "--porcelain"))))))

(deftest the-commit-is-checked-and-not-the-checkout
  (branch! "work" "red-test")
  (git "checkout" "-q" "work")
  (fs/delete (fs/path (repo) "red-test"))
  (refused "FAILED test" "update-ref" "refs/heads/main" "work"))

(deftest a-changed-gate-is-judged-by-mains-checks-and-by-its-own
  (testing "a branch cannot get in by dropping a check"
    (git "checkout" "-q" "-b" "weak" "main")
    (spit-in "script/check.sh" "#!/bin/sh\necho checks passed\n")
    (commit! "src/lint")
    (git "checkout" "-q" "main")
    (refused "did not pass main's checks" "merge" "-q" "--ff-only" "weak")
    (tidy!))
  (testing "nor by weakening the hook"
    (git "checkout" "-q" "-b" "hookless" "main")
    (spit-in "hooks/reference-transaction" "#!/bin/sh\nexit 0\n")
    (commit! "src/lint")
    (refused "FAILED lint" "branch" "-f" "main" "hookless")
    (tidy!))
  (testing "new checks judge the branch that brings them"
    (git "checkout" "-q" "-b" "strict" "main")
    (spit-in "script/check.sh" (str (slurp (str (fs/path (repo) "script/check.sh"))) "[ ! -e stale ] || exit 1\n"))
    (commit! "stale")
    (refused "did not pass its own checks" "branch" "-f" "main" "strict")
    (git "rm" "-q" "stale")
    (git "commit" "-q" "-m" "gone")
    (git "branch" "-f" "main" "strict")
    (is (= (head "strict") (head)))))

(deftest the-gate-holds-in-every-worktree-and-inside-the-git-directory
  (git "checkout" "-q" "-b" "old" "main")
  (git "rm" "-qr" "hooks")
  (git "commit" "-q" "-m" "a branch without hooks")
  (git "branch" "work")
  (git "checkout" "-q" "work")
  (commit! "src/lint")
  (git "checkout" "-q" "old")
  (refused "gate: REFUSED" "branch" "-f" "main" "work")
  (refused "gate: REFUSED" "--git-dir=.git" "update-ref" "refs/heads/main" "work")
  (git "worktree" "add" "-q" (str (fs/path *tmp* "other")) "main")
  (let [before (head)]
    (is (not (zero? (:exit (run (fs/path *tmp* "other") "git" "merge" "-q" "--ff-only" "work")))))
    (is (not (zero? (:exit (run (fs/path (repo) ".git") "git" "update-ref" "refs/heads/main" "work")))))
    (is (= before (head)))))

(deftest install-checks-and-leaves-another-hook-alone
  (let [hook    (fs/path (repo) ".git/hooks/reference-transaction")
        install #(:exit (apply run (repo) "hooks/install" %&))]
    (is (zero? (install "--check")))
    (is (zero? (install)) "installing twice")
    (testing "core.hooksPath would hide the stub"
      (git "config" "core.hooksPath" "elsewhere")
      (is (= [1 1] [(install "--check") (install)]))
      (git "config" "--unset" "core.hooksPath"))
    (spit (str hook) "#!/bin/sh\n# mine\n")
    (is (= [1 1] [(install "--check") (install)]))
    (is (str/includes? (slurp (str hook)) "mine"))
    (fs/delete hook)
    (is (= [1 0 0] [(install "--check") (install) (install "--check")]))))

(defn- run-all!
  "Run every test of this namespace, four at a time; the output of a test is printed when it ends."
  []
  (let [queue   (atom (->> (ns-interns 'gate-test) vals (filter (comp :test meta)) (sort-by str)))
        results (atom {})
        work    (fn []
                  (when-let [v (ffirst (swap-vals! queue rest))]
                    (let [out (java.io.StringWriter.)]
                      (binding [*out* out, t/*test-out* out, t/*report-counters* (ref t/*initial-report-counters*)]
                        (t/test-vars [v])
                        (swap! results (partial merge-with +) @t/*report-counters*))
                      (locking queue (print (str out)) (flush)))
                    (recur)))]
    (run! deref (doall (repeatedly 4 #(future (work)))))
    @results))

(when (= *file* (System/getProperty "babashka.file"))
  (let [{:keys [test pass fail error]} (run-all!)]
    (println "\nRan" test "tests containing" (+ pass fail error) "assertions.")
    (println fail "failures," error "errors.")
    (System/exit (if (and (pos? test) (zero? (+ fail error))) 0 1))))
