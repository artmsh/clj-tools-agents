(ns tools.agents.fusion-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.fusion :as fusion]
            [tools.agents.json]))

(defn- index-of [xs target]
  (loop [i 0 xs xs]
    (if (seq xs)
      (if (= (first xs) target)
        i
        (recur (inc i) (rest xs)))
      -1)))

(deftest provider-call-normalizes-success
  (let [result (fusion/provider-call {:provider :openai
                                      :id :a
                                      :call (fn [_spec prompt]
                                              {:text (str "ok " prompt)
                                               :response {"id" "r1"}})}
                                     "hello")]
    (is (= :ok (:status result)))
    (is (= :a (:id result)))
    (is (= :openai (:provider result)))
    (is (= "ok hello" (:text result)))
    (is (= {"id" "r1"} (:response result)))))

(deftest provider-call-captures-errors
  (let [result (fusion/provider-call {:provider :anthropic
                                      :id :b
                                      :call (fn [_spec _prompt] (throw (ex-info "boom" {})))}
                                     "hello")]
    (is (= :error (:status result)))
    (is (= :b (:id result)))
    (is (= :anthropic (:provider result)))
    (is (some? (:error result)))))

(deftest provider-call-rejects-unsupported-provider
  (let [result (fusion/provider-call {:provider :not-a-real-provider :id :c} "hello")]
    (is (= :error (:status result)))
    (is (= :tools.agents.fusion/unsupported-provider (:type (ex-data (:error result)))))))

(deftest parallel-preserves-provider-order
  (let [seen (atom [])
        providers [{:provider :openai
                    :id :slow
                    :call (fn [_spec _prompt]
                            (swap! seen conj :slow-start)
                            (Thread/sleep 80)
                            (swap! seen conj :slow-end)
                            {:text "slow" :response {"id" "slow"}})}
                   {:provider :anthropic
                    :id :fast
                    :call (fn [_spec _prompt]
                            (swap! seen conj :fast-start)
                            {:text "fast" :response {"id" "fast"}})}]
        results (fusion/parallel providers "prompt")]
    (is (= [:slow :fast] (mapv :id results)))
    (is (= ["slow" "fast"] (mapv :text results)))
    (is (= #{:slow-start :fast-start :slow-end} (set (deref seen))))
    (is (= true
           (< (index-of (deref seen) :fast-start)
              (index-of (deref seen) :slow-end))))))

(deftest fuse-joins-successful-texts
  (let [providers [{:provider :openai
                    :id :a
                    :call (fn [_spec _prompt] {:text "first" :response {"id" "a"}})}
                   {:provider :anthropic
                    :id :b
                    :call (fn [_spec _prompt] (throw (ex-info "bad provider" {})))}
                   {:provider :openai
                    :id :c
                    :call (fn [_spec _prompt] {:text "third" :response {"id" "c"}})}]
        result (fusion/fuse providers "prompt")]
    (is (= :ok (:status result)))
    (is (= "first\nthird" (:answer result)))
    (is (= ["first" "third"] (:texts result)))
    (is (= [:a :b :c] (mapv :id (:results result))))))

(deftest provider-options-forwards-credential-source
  (let [src (Object.)]
    (is (identical? src (:credential-source (#'fusion/provider-options {:provider :openai :credential-source src}))))
    (is (not (contains? (#'fusion/provider-options {:provider :openai :api-key "k"}) :credential-source)))))

(deftest provider-http-is-forwarded-to-the-client
  (let [calls (atom [])
        http  (fn [req]
                (swap! calls conj (:url req))
                {:status 200 :headers {}
                 :body (if (clojure.string/includes? (:url req) "anthropic")
                         "{\"content\":[{\"type\":\"text\",\"text\":\"from-a\"}]}"
                         "{\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"from-o\"}]}]}")})
        result (fusion/fuse [{:provider :openai :id :o :model "m" :api-key "k"
                              :base-url "https://openai.fake/v1" :http http}
                             {:provider :anthropic :id :a :model "m" :api-key "k"
                              :base-url "https://anthropic.fake" :http http}]
                            "prompt")]
    (is (= :ok (:status result)))
    (is (= #{"from-o" "from-a"} (set (:texts result))))
    (is (= #{"https://openai.fake/v1/responses" "https://anthropic.fake/v1/messages"} (set @calls)))))

(deftest provider-json-is-forwarded-to-the-client
  (let [writes (atom 0)
        codec  {:read  tools.agents.json/read-json
                :write (fn [v] (swap! writes inc) (tools.agents.json/write-json v))}
        http   (fn [_] {:status 200 :headers {}
                        :body "{\"content\":[{\"type\":\"text\",\"text\":\"a\"}]}"})
        result (fusion/provider-call {:provider :anthropic :model "m" :api-key "k" :http http :json codec} "p")]
    (is (= "a" (:text result)))
    (is (= 1 @writes))))

(deftest provider-timeouts-are-forwarded-to-the-client
  (let [seen (atom [])
        http (fn [req] (swap! seen conj ((juxt :timeout-ms :connect-timeout-ms) req))
               {:status 200 :headers {} :body "{\"content\":[{\"type\":\"text\",\"text\":\"a\"}]}"})]
    (fusion/provider-call {:provider :anthropic :model "m" :api-key "k" :http http} "p")
    (fusion/provider-call {:provider :anthropic :model "m" :api-key "k" :http http
                           :timeout-ms 1234 :connect-timeout-ms nil} "p")
    (is (= [[600000 5000] [1234 nil]] @seen))))

(defn- says [id text] {:provider :openai :id id :call (fn [_ _] {:text text :response {"id" id}})})

(deftest a-provider-without-text-adds-nothing
  (let [r (fusion/fuse [(says :a nil) (says :b "b") (says :c "") (says :d " \n") (says :e "e")] "p")]
    (is (= [:ok "b\ne" ["b" "e"]] ((juxt :status :answer :texts) r)))
    (is (= [:ok :ok :ok :ok :ok] (map :status (:results r))) "its own result stays as it is")
    (is (= [nil "b" "" " \n" "e"] (map :text (:results r)))))
  (doseq [specs [[] [(says :a nil)] [(says :a "") (says :b " ")]
                 [{:provider :openai :call (fn [_ _] (throw (ex-info "boom" {})))}]]]
    (is (= [:error nil []] ((juxt :status :answer :texts) (fusion/fuse specs "p"))))))

(deftest an-error-costs-only-its-provider
  (letfn [(overflow [x] (inc (overflow x)))]
    (let [failing (fn [f] {:provider :openai :id :bad :call (fn [_ _] (f))})
          r       (fusion/fuse [(says :a "a") (failing #(throw (AssertionError. "boom"))) (failing #(overflow 1)) (says :b "b")] "p")]
      (is (= [:ok "a\nb"] ((juxt :status :answer) r)))
      (is (= [:ok :error :error :ok] (map :status (:results r))))
      (is (= ["java.lang.AssertionError" "java.lang.StackOverflowError"]
             (keep (comp #(when % (.getName (class %))) :error) (:results r)))))))

(deftest an-interruption-is-no-provider-result
  (is (thrown? InterruptedException
               (fusion/provider-call {:provider :openai :call (fn [_ _] (throw (InterruptedException.)))} "p")))
  (testing "the caller of fuse stops waiting, and so do the providers"
    (let [started (promise) stopped (promise) result (promise)
          waits   {:provider :openai :call (fn [_ _]
                                             (deliver started true)
                                             (try (Thread/sleep 60000)
                                                  (catch InterruptedException e (deliver stopped true) (throw e))))}
          caller  (Thread. (fn [] (deliver result (try (fusion/fuse [waits (says :b "b")] "p") (catch Throwable e e)))))]
      (.start caller)
      (is (true? (deref started 10000 :timeout)))
      (.interrupt caller)
      (is (instance? InterruptedException (deref result 10000 :timeout)))
      (is (true? (deref stopped 10000 :timeout))))))

(deftest a-built-in-provider-sends-the-documented-request
  (let [sent (fn [spec]
               (let [calls (atom [])]
                 [(fusion/provider-call (assoc spec :model "m" :base-url "http://x" :http (fn [req] (swap! calls conj req) {:status 200 :headers {} :body "{\"output\":[]}"})) "p")
                  (update (first @calls) :body #(tools.agents.json/read-json %))]))]
    (testing "OpenAI"
      (let [[result req] (sent {:provider :openai :api-key "k" :system "s"})]
        (is (= [:openai :ok] ((juxt :id :status) result)) "the id falls back to the provider")
        (is (= {"model" "m" "input" "s\n\np"} (:body req)))
        (is (= "Bearer k" (get-in req [:headers "authorization"])))))
    (testing "Anthropic"
      (let [[result req] (sent {:provider :anthropic :api-key "k" :system "s"})]
        (is (= :anthropic (:id result)))
        (is (= {"model" "m" "max_tokens" 1024 "system" "s" "messages" [{"role" "user" "content" "p"}]} (:body req)))
        (is (= "k" (get-in req [:headers "x-api-key"]))))
      (let [[_ req] (sent {:provider :anthropic :auth-token "t" :max-tokens 7})]
        (is (= {"model" "m" "max_tokens" 7 "messages" [{"role" "user" "content" "p"}]} (:body req)))
        (is (= "Bearer t" (get-in req [:headers "authorization"]))))))
  (testing "any other provider works through its :call"
    (is (= [:mine :ok "m: p"]
           ((juxt :id :status :text)
            (fusion/provider-call {:provider :mine :model "m" :call (fn [spec prompt] {:text (str (:model spec) ": " prompt)})} "p"))))))

(deftest an-interruption-of-its-own-costs-only-its-provider
  (let [stops {:provider :openai :id :stops :call (fn [_ _] (throw (InterruptedException. "mine")))}
        r     (fusion/fuse [(says :a "a") stops (says :b "b")] "p")]
    (is (= [:ok "a\nb"] ((juxt :status :answer) r)))
    (is (= [:ok :error :ok] (map :status (:results r))))
    (is (= [:stops InterruptedException] ((juxt :id (comp class :error)) (second (:results r)))))
    (is (= [:error nil] ((juxt :status :answer) (fusion/fuse [stops] "p"))))))
