(ns tools.agents.http-test
  "tools.agents.http: pure encoders plus request! against the shared mock
   server, identical on both runtimes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [tools.agents.http :as http]
            [tools.agents.test-support :refer [start-abort-server! start-raw-server! start-server! start-stall-server!]]))

(defn- url [port path] (str "http://127.0.0.1:" port path))

(defn- utf8-str [^bytes bs] (String. bs "UTF-8"))

(defn- concat-bytes ^bytes [chunks]
  (let [out (java.io.ByteArrayOutputStream.)]
    (doseq [c chunks]
      (let [^bytes b (if (instance? java.io.File c)
                       (java.nio.file.Files/readAllBytes (.toPath ^java.io.File c))
                       c)]
        (.write out b 0 (alength b))))
    (.toByteArray out)))

(defn- thrown [f] (try (f) nil (catch Throwable e e)))

(defn- all-bytes ^bytes []
  (byte-array (map unchecked-byte (range 256))))

;; ---------------------------------------------------------------------------
;; Pure: params
;; ---------------------------------------------------------------------------

(deftest flatten-params-uses-bracket-nesting
  (is (= [["metadata[k]" "v"] ["metadata[n][x]" "1"]]
         (http/flatten-params {"metadata" (array-map "k" "v" "n" {"x" 1})})))
  (is (= [["image[]" "a.png"] ["image[]" "b.png"]]
         (http/flatten-params {"image" ["a.png" "b.png"]})))
  (is (= [["order" "desc"] ["stream" "false"]]
         (http/flatten-params (array-map :order :desc "stream" false))))
  (testing "nil and empty values are dropped, as in openai-python"
    (is (= [] (http/flatten-params {"after" nil "q" ""})))))

(deftest a-query-may-be-as-deep-as-json
  (doseq [[wrap end] [[(fn [v] {"a" v}) "[a]"] [vector "[]"]]]
    (let [deep   (nth (iterate wrap 1) 999)
          result (promise)]
      ;; Its own thread: one with the default stack, whatever runs the tests.
      (.start (Thread. (fn [] (deliver result (try (http/flatten-params {"q" deep :r 2}) (catch Throwable e (class e)))))))
      (is (= [[(str "q" (apply str (repeat 999 end))) "1"] ["r" "2"]] (deref result 60000 :no-end)) end))))

(deftest encode-path-segment-matches-openai-python-quoting
  (is (= "ft:gpt-4o-mini:org:custom:ckpt-step-100" (http/encode-path-segment "ft:gpt-4o-mini:org:custom:ckpt-step-100")))
  (is (= "a%2Fb%3Fc%23d%25e%20f" (http/encode-path-segment "a/b?c#d%e f")))
  (is (= "!$&'()*+,;=:@-._~" (http/encode-path-segment "!$&'()*+,;=:@-._~")))
  (is (= "caf%C3%A9%22%5B%5D" (http/encode-path-segment "café\"[]")))
  (is (= "batch_1" (http/encode-path-segment :batch_1))))

(deftest encode-params-url-encodes-names-and-values
  (is (= "metadata%5Bk%5D=a+b&image%5B%5D=x%2Fy"
         (http/encode-params (array-map "metadata" {"k" "a b"} "image" ["x/y"]))))
  (is (nil? (http/encode-params {})))
  (is (nil? (http/encode-params {"after" nil}))))

;; ---------------------------------------------------------------------------
;; Pure: multipart
;; ---------------------------------------------------------------------------

(deftest multipart-chunks-golden-bytes
  (let [chunks (http/multipart-chunks
                [{:name "purpose" :content "fine-tune"}
                 {:name "expires_after[anchor]" :content "created_at"}
                 {:name "file" :content (.getBytes "{}\n" "UTF-8") :filename "ä \"q\".jsonl"
                  :content-type "application/jsonl"}]
                "BOUND")]
    (is (= 1 (count chunks)) "adjacent in-memory parts merge into one chunk")
    (is (= (str "--BOUND\r\n"
                "Content-Disposition: form-data; name=\"purpose\"\r\n\r\n"
                "fine-tune\r\n"
                "--BOUND\r\n"
                "Content-Disposition: form-data; name=\"expires_after[anchor]\"\r\n\r\n"
                "created_at\r\n"
                "--BOUND\r\n"
                "Content-Disposition: form-data; name=\"file\"; filename=\"ä %22q%22.jsonl\"\r\n"
                "Content-Type: application/jsonl\r\n\r\n"
                "{}\n\r\n"
                "--BOUND--\r\n")
           (utf8-str (first chunks))))))

(deftest multipart-chunks-keep-files-as-file-objects
  (let [f      (doto (java.io.File/createTempFile "tools-agents-http" ".bin") (.deleteOnExit))
        chunks (http/multipart-chunks [{:name "file" :content f}] "B")]
    (is (= 3 (count chunks)))
    (is (identical? f (second chunks)) "the file is streamed, not read into memory")
    (is (str/includes? (utf8-str (first chunks))
                       (str "filename=\"" (.getName f) "\"\r\nContent-Type: application/octet-stream")))
    (is (= "\r\n--B--\r\n" (utf8-str (nth chunks 2))))))

(deftest multipart-and-body-are-exclusive
  (let [e (try (http/request! {:method :post :url "http://127.0.0.1:1/" :body "x"
                               :multipart [{:name "a" :content "b"}]})
               nil
               (catch Exception e e))]
    (is (= :tools.agents.http/invalid-request (:type (ex-data e))))))

(deftest normalize-headers-lower-cases-and-vectors-repeats
  (is (= {"retry-after" "3" "x-dup" ["a" "b" "c"]}
         (http/normalize-headers {"Retry-After" ["3"] "X-Dup" ["a" "b"] "x-dup" ["c"]}))))

;; ---------------------------------------------------------------------------
;; request! against the mock server
;; ---------------------------------------------------------------------------

(deftest request-sends-every-method-with-body-query-and-headers
  (let [seen (atom [])
        {:keys [port stop!]} (start-server! 0 "/echo"
                               (fn [req] (swap! seen conj req) {:status 200 :body (:method req)}))]
    (try
      (doseq [m [:get :post :put :patch :delete]]
        (let [body (when (not= :get m) (str "{\"m\":\"" (name m) "\"}"))
              resp (http/request! {:method m :url (url port "/echo") :query {"limit" 2}
                                   :headers {"x-test" "yes" :x-kw "k"} :body body})
              req  (peek @seen)]
          (is (= 200 (:status resp)))
          (is (= (str/upper-case (name m)) (:body resp) (:method req)))
          (is (= "/echo" (:path req)))
          (is (= "limit=2" (:query req)))
          (is (= "yes" (get-in req [:headers "x-test"])))
          (is (= "k" (get-in req [:headers "x-kw"])))
          (is (= (or body "") (:body req)))))
      (finally (stop!)))))

(deftest request-query-appends-to-an-existing-query-string
  (let [seen (atom nil)
        {:keys [port stop!]} (start-server! 0 "/q"
                               (fn [req] (reset! seen req) {:status 200 :body ""}))]
    (try
      (http/request! {:method :get :url (url port "/q?a=1") :query {"b" ["x"]}})
      (is (= #{"a=1" "b[]=x"}
             (set (map #(java.net.URLDecoder/decode ^String % "UTF-8") (str/split (:query @seen) #"&")))))
      (finally (stop!)))))

(deftest a-query-goes-before-the-fragment-which-is-not-sent
  (let [seen (atom nil)
        {:keys [port stop!]} (start-server! 0 "/q" (fn [req] (reset! seen req) {:status 200 :body ""}))]
    (try
      (doseq [[path query sent] [["/q#f" {"b" "1"} "b=1"] ["/q?a=1#f" {"b" "1"} "a=1&b=1"] ["/q#f?x" {"b" "1"} "b=1"]
                                 ["/q#" {"b" "1"} "b=1"] ["/q?a=1#f" nil "a=1"] ["/q#f" {"b" nil} nil]]]
        (http/request! {:method :get :url (url port path) :query query})
        (is (= ["/q" sent] ((juxt :path :query) @seen)) (pr-str path query)))
      (finally (stop!)))))

(deftest response-headers-are-lower-cased-and-repeats-are-vectors
  (let [{:keys [port stop!]} (start-server! 0 "/h"
                               (fn [_] {:status 429 :headers {"Retry-After" "30" "X-Dup" ["30" "60"]} :body "no"}))]
    (try
      (let [resp (http/request! {:method :post :url (url port "/h") :body "{}"})]
        (is (= 429 (:status resp)) "a non-2xx status is returned, not thrown")
        (is (= "no" (:body resp)))
        (is (= "30" (get-in resp [:headers "retry-after"])))
        (is (= ["30" "60"] (get-in resp [:headers "x-dup"])))
        (is (every? #(= % (str/lower-case %)) (keys (:headers resp)))))
      (finally (stop!)))))

(deftest bytes-round-trip-untouched
  (let [seen (atom nil)
        {:keys [port stop!]} (start-server! 0 "/bin"
                               (fn [req] (reset! seen req) {:status 200 :body (all-bytes)}))]
    (try
      (let [resp (http/request! {:method :post :url (url port "/bin") :body (all-bytes) :as :bytes})]
        (is (bytes? (:body resp)))
        (is (= (seq (all-bytes)) (seq (:body resp))))
        (is (= (seq (all-bytes)) (seq (:body-bytes @seen)))))
      (finally (stop!)))))

(deftest multipart-request-sends-the-encoder-bytes-with-content-length
  (let [seen (atom nil)
        f    (doto (java.io.File/createTempFile "tools-agents-http" ".bin") (.deleteOnExit))
        _    (java.nio.file.Files/write (.toPath f) (all-bytes)
                                        ^"[Ljava.nio.file.OpenOption;" (into-array java.nio.file.OpenOption []))
        parts [{:name "purpose" :content "batch"}
               {:name "image[]" :content "one"}
               {:name "image[]" :content "two"}
               {:name "file" :content f :filename "données.bin"}]
        {:keys [port stop!]} (start-server! 0 "/upload"
                               (fn [req] (reset! seen req) {:status 200 :body "ok"}))]
    (try
      (binding [http/*boundary-fn* (constantly "fixed-boundary")]
        (let [resp (http/request! {:method :post :url (url port "/upload") :multipart parts})]
          (is (= "ok" (:body resp)))
          (is (= "multipart/form-data; boundary=fixed-boundary" (get-in @seen [:headers "content-type"])))
          (is (= (str (alength (concat-bytes (http/multipart-chunks parts "fixed-boundary"))))
                 (get-in @seen [:headers "content-length"]))
              "a File part keeps a known Content-Length (BodyPublishers/concat, not chunked)")
          (is (= (seq (concat-bytes (http/multipart-chunks parts "fixed-boundary")))
                 (seq (:body-bytes @seen))))
          (is (str/includes? (:body @seen) "filename=\"données.bin\""))))
      (testing "a caller-supplied content-type wins"
        (http/request! {:method :post :url (url port "/upload") :multipart parts
                        :headers {"Content-Type" "multipart/mixed; boundary=mine"}})
        (is (= "multipart/mixed; boundary=mine" (get-in @seen [:headers "content-type"]))))
      (finally (stop!)))))

(deftest stream-delivers-chunks-before-the-response-ends
  (let [release (promise)
        {:keys [port stop!]} (start-server! 0 "/sse"
                               (fn [_] {:status 200 :headers {"content-type" "text/event-stream"}
                                        :body (fn [send!]
                                                (send! "data: 1\n\n")
                                                (deref release 5000 nil)
                                                (send! "data: 2\n\n"))}))]
    (try
      (let [resp (http/request! {:method :get :url (url port "/sse") :as :stream})]
        (is (= 200 (:status resp)))
        (is (= "text/event-stream" (get-in resp [:headers "content-type"])))
        (with-open [rdr (java.io.BufferedReader.
                         (java.io.InputStreamReader. ^java.io.InputStream (:body resp) "UTF-8"))]
          (is (= "data: 1" (.readLine rdr))
              "first event is readable while the server is still blocked before the second")
          (is (= "" (.readLine rdr)))
          (deliver release true)
          (is (= "data: 2" (.readLine rdr)))
          (is (= "" (.readLine rdr)))
          (is (nil? (.readLine rdr)))))
      (finally (deliver release true) (stop!)))))

(deftest timeout-ms-throws-http-timeout-exception
  (let [{:keys [port stop!]} (start-server! 0 "/slow"
                               (fn [_] (Thread/sleep 1500) {:status 200 :body "late"}))]
    (try
      (let [e (try (http/request! {:method :get :url (url port "/slow") :timeout-ms 200}) nil
                   (catch Exception e e))]
        (is (instance? java.net.http.HttpTimeoutException e)))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; SDK default timeouts. Stall servers bind OS-assigned ports.
;; ---------------------------------------------------------------------------

(defn- elapsed-ms [f]
  (let [t0 (System/nanoTime)
        r  (try (f) (catch Exception e e))]
    [r (quot (- (System/nanoTime) t0) 1000000)]))

(deftest timeout-defaults-are-the-sdk-values
  (is (= 600000 http/default-timeout-ms))
  (is (= 5000 http/default-connect-timeout-ms))
  (is (= {:timeout-ms 600000 :connect-timeout-ms 5000} (http/timeout-opts {})))
  (testing "an explicit nil disables, it does not fall back to the default"
    (is (= {:timeout-ms nil :connect-timeout-ms nil}
           (http/timeout-opts {:timeout-ms nil :connect-timeout-ms nil}))))
  (testing "with-timeouts: per-request override > client > default"
    (is (= [600000 5000] ((juxt :timeout-ms :connect-timeout-ms) (http/with-timeouts {} nil))))
    (is (= [10 20] ((juxt :timeout-ms :connect-timeout-ms)
                    (http/with-timeouts {} {:timeout-ms 10 :connect-timeout-ms 20}))))
    (is (= [nil 20] ((juxt :timeout-ms :connect-timeout-ms)
                     (http/with-timeouts {} {:timeout-ms 10 :connect-timeout-ms 20} {:timeout-ms nil})))))
  (testing "the built client carries a 5 s connect timeout unless disabled"
    (is (= (java.time.Duration/ofSeconds 5) (.get (.connectTimeout (http/client)))))
    (is (not (.isPresent (.connectTimeout (http/client {:connect-timeout-ms nil})))))))

(deftest invalid-timeout-values-are-rejected-before-io
  (doseq [[k v] [[:timeout-ms 0] [:timeout-ms -1] [:timeout-ms "600"] [:connect-timeout-ms 0]
                 [:timeout-ms ##Inf] [:timeout-ms ##NaN] [:connect-timeout-ms ##Inf] [:connect-timeout-ms ##NaN]
                 [:timeout-ms ##-Inf] [:timeout-ms Float/POSITIVE_INFINITY] [:connect-timeout-ms Long/MIN_VALUE] [:timeout-ms -1e300]]]
    (let [e (try (http/request! {:method :get :url "http://127.0.0.1:1/" k v}) nil (catch Exception e e))]
      (is (= :tools.agents.http/invalid-request (:type (ex-data e))) (pr-str [k v]))
      (is (= k (:option (ex-data e)))))))

(deftest a-server-that-never-answers-times-out-and-the-connection-is-closed
  (let [{:keys [port stop! closed]} (start-stall-server! {:mode :no-headers})]
    (try
      (doseq [as [:string :bytes :stream]]
        (let [[e ms] (elapsed-ms #(http/request! {:method :get :url (url port "/") :as as :timeout-ms 200}))]
          (is (instance? java.net.http.HttpTimeoutException e) (pr-str as))
          (is (http/timeout-exception? e))
          (is (< ms 3000) (str as " took " ms " ms"))))
      (Thread/sleep 300)
      (is (= 3 @closed) "a timed-out exchange is aborted, not left holding the socket")
      (finally (stop!)))))

(deftest a-stalled-body-times-out-a-non-streaming-request
  (let [{:keys [port stop!]} (start-stall-server! {:mode :body})]
    (try
      (doseq [as [:string :bytes]]
        (let [[e ms] (elapsed-ms #(http/request! {:method :get :url (url port "/") :as as :timeout-ms 300}))]
          (is (instance? java.net.http.HttpTimeoutException e) (pr-str as))
          (is (< ms 3000))))
      (finally (stop!)))))

(deftest a-stream-body-outlives-the-request-timeout
  ;; The regression guard for timeouts on SSE: on JDK 26 HttpRequest.timeout
  ;; would close this body mid-read at 200 ms.
  (let [{:keys [port stop!]} (start-stall-server! {:mode :trickle :chunks (repeat 8 "ab") :delay-ms 100})]
    (try
      (let [resp (http/request! {:method :get :url (url port "/") :as :stream :timeout-ms 200})
            [body ms] (elapsed-ms #(with-open [^java.io.InputStream in (:body resp)]
                                     (String. (.readAllBytes in) "UTF-8")))]
        (is (= 200 (:status resp)))
        (is (= (apply str (repeat 8 "ab")) body))
        (is (> ms 400) "the body really did take longer than the timeout"))
      (finally (stop!)))))

(deftest a-disabled-timeout-waits
  (let [{:keys [port stop!]} (start-stall-server! {:mode :trickle :chunks (repeat 4 "ab") :delay-ms 100})]
    (try
      (is (= "abababab" (:body (http/request! {:method :get :url (url port "/") :timeout-ms nil}))))
      (finally (stop!)))))

(deftest timeout-exception?-walks-the-cause-chain
  (is (http/timeout-exception? (java.net.SocketTimeoutException. "s")))
  (is (http/timeout-exception? (ex-info "wrapped" {} (java.net.http.HttpTimeoutException. "t"))))
  (is (not (http/timeout-exception? (java.net.ConnectException. "refused")))))

(deftest interruption-walks-the-cause-chain
  (let [e (InterruptedException. "stop")]
    (is (identical? e (http/interruption e)))
    (is (identical? e (http/interruption (ex-info "typed" {} (java.io.IOException. e))))))
  (is (nil? (http/interruption (java.net.SocketTimeoutException. "a timeout is an InterruptedIOException"))))
  (is (nil? (http/interruption nil))))

(deftest transport-failure-throws-unwrapped
  (let [e (try (http/request! {:method :post :url "http://127.0.0.1:1/" :body "{}"}) nil
               (catch Exception e e))]
    (is (instance? java.io.IOException e))
    (is (nil? (ex-data e)))))

(deftest explicit-client-is-used
  (let [{:keys [port stop!]} (start-server! 0 "/c" (fn [_] {:status 200 :body "ok"}))]
    (try
      (is (= "ok" (:body (http/request! {:method :get :url (url port "/c")
                                         :client (http/client {:connect-timeout-ms 1000})}))))
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; Injection helpers (#10)
;; ---------------------------------------------------------------------------

(deftest stream-body-coerces-injected-bodies
  (is (= "abc" (slurp (http/stream-body "abc"))))
  (is (= "abc" (slurp (http/stream-body (.getBytes "abc" "UTF-8")))))
  (is (= "" (slurp (http/stream-body nil))))
  (let [in (java.io.ByteArrayInputStream. (byte-array 0))]
    (is (identical? in (http/stream-body in))))
  (is (= :tools.agents.http/invalid-response
         (:type (ex-data (try (http/stream-body 42) nil (catch Exception e e)))))))

(deftest error-body-reads-within-what-is-left-of-the-timeout
  (testing "an answer that comes in time, or from an injected request fn"
    (let [{:keys [port stop!]} (start-server! 0 "/e" (fn [_] {:status 500 :body "ö boom"}))]
      (try
        (doseq [timeout [{} {:timeout-ms nil} {:timeout-ms 60000}]]
          (is (= "ö boom" (http/error-body (http/request! (merge {:method :get :url (url port "/e") :as :stream} timeout))))))
        (finally (stop!))))
    (is (= ["abc" "abc" "" "abc"]
           (map #(http/error-body {:status 500 :body %} 60000) ["abc" (.getBytes "abc" "UTF-8") nil (http/stream-body "abc")])))
    (is (= "abc" (http/error-body {:body "abc"} nil))))
  (testing "a body that stalls: the time of the request counts, not that of the call"
    (let [{:keys [port stop!]} (start-stall-server! {:mode :body :status 500})]
      (try
        (let [resp   (http/request! {:method :get :url (url port "/") :as :stream :timeout-ms 500})
              result (future (try (http/error-body resp nil) (catch Throwable e e)))]
          (is (instance? java.net.http.HttpTimeoutException (deref result 10000 :still-waiting))))
        (testing "an injected fn"
          (let [resp   (with-meta (http/request! {:method :get :url (url port "/") :as :stream}) nil)
                result (future (try (http/error-body resp 100) (catch Throwable e e)))]
            (is (instance? java.net.http.HttpTimeoutException (deref result 10000 :still-waiting)))))
        (testing "an interruption"
          (let [resp   (http/request! {:method :get :url (url port "/") :as :stream})
                result (promise)
                t      (Thread. (fn [] (deliver result (try (http/error-body resp) (catch Throwable e e)))))]
            (.start t)
            (Thread/sleep 100)
            (.interrupt t)
            (is (instance? InterruptedException (deref result 10000 :still-waiting)))))
        (finally (stop!)))))
  (testing "a body that is cut off is an IOException"
    (let [{:keys [port stop!]} (start-abort-server! 0 {:status 500 :chunks ["part"]})]
      (try
        (is (instance? java.io.IOException
                       (thrown #(http/error-body (http/request! {:method :get :url (url port "/") :as :stream})))))
        (finally (stop!))))))

(deftest one-shot-body?-finds-an-input-stream
  (let [in (http/stream-body "x") path (java.nio.file.Path/of "deps.edn" (into-array String []))]
    (is (http/one-shot-body? {:body in}))
    (is (http/one-shot-body? {:multipart [{:name "a" :content "x"} {:name "b" :content in}]}))
    (doseq [content [nil "x" (byte-array 1) (java.io.File. "deps.edn") path]]
      (is (not (http/one-shot-body? {:body content})))
      (is (not (http/one-shot-body? {:multipart [{:name "a" :content content}]}))))
    (is (not (http/one-shot-body? {})))))

(deftest request-fn?-accepts-fns-and-vars-only
  (is (http/request-fn? http/request!))
  (is (http/request-fn? #'http/request!))
  (is (http/request-fn? (fn [_])))
  (doseq [x [nil "s" :k 'sym {} [] #{}]]
    (is (not (http/request-fn? x)) (pr-str x))))

(deftest a-request-that-cannot-be-built-is-typed-and-shows-no-value
  (doseq [[req problem header]
          [[{:headers {"Authorization" "Bearer SECRET\n"}} :header "Authorization"]
           [{:headers {:x-api-key "SECRET\r\nx: y"}} :header "x-api-key"]
           [{:headers {"X-Name" ["fine" (str "SECRET" (char 0x4e2d))]}} :header "X-Name"]
           [{:headers {"X-Name" (str "SECRET" (char 0xe9))}} :header "X-Name"]
           [{:headers {"X-Name" (str "SECRET" (char 0x80))}} :header "X-Name"]
           [{:headers {"bad name" "SECRET"}} :header "bad name"]
           [{:headers {"" "SECRET"}} :header ""]
           [{:headers {"Host" "SECRET"}} :header "Host"]
           [{:headers {"content-length" "SECRET"}} :header "content-length"]
           [{:url "http://SECRET host/"} :url nil]
           [{:url "ftp://SECRET/"} :url nil]
           [{:url "/SECRET"} :url nil]
           [{:url "https:///SECRET"} :url nil]
           [{:url ""} :url nil]
           [{:url nil} :url nil]
           [{:url nil :query {"a" "SECRET"}} :url nil]
           [{:method "SEC RET"} :method nil]
           [{:method ""} :method nil]
           [{:method nil} :method nil]
           [{:method 42} :method nil]]]
    (testing (pr-str req)
      (let [e (thrown #(http/request! (merge {:method :get :url "http://127.0.0.1:1/"} req)))]
        (is (= (cond-> {:type :tools.agents.http/invalid-request :problem problem} header (assoc :header header))
               (ex-data e)))
        (is (nil? (some-> e ex-cause)) "the JDK's exception quotes the value")
        (is (not (re-find #"SECRET|SEC RET" (str (some-> e ex-message)))))))))

(deftest a-part-header-takes-no-second-line
  (doseq [bad ["text/plain\r\nX-Injected: SECRET" "text/plain\n" "text/plain\r" (str "text/plain" (char 0)) (str "a" (char 127))]
          part [{:name "f" :content "x" :content-type bad}
                {:name "f" :content (byte-array 1) :filename "f.txt" :content-type bad}]]
    (let [e (thrown #(http/multipart-chunks [part] "B"))]
      (is (= :tools.agents.http/invalid-request (:type (ex-data e))) (pr-str bad))
      (is (not (str/includes? (str (some-> e ex-message)) "SECRET")))))
  (testing "a line break in the name or the filename is encoded, as before"
    (is (= (str "--B\r\nContent-Disposition: form-data; name=\"a%0D%0Ab\"; filename=\"c%0Ad\"\r\n"
                "Content-Type: text/plain; charset=utf-8\r\n\r\nx\r\n--B--\r\n")
           (utf8-str (concat-bytes (http/multipart-chunks [{:name "a\r\nb" :filename "c\nd" :content "x"
                                                            :content-type "text/plain; charset=utf-8"}] "B")))))))

(deftest the-largest-timeouts-work
  (let [{:keys [port stop!]} (start-server! 0 "/t" (fn [_] {:status 200 :body "ok"}))]
    (try
      ;; A finite one above the limit is cut to it (R123).
      (doseq [ms [1e15 1000000000000000 60000.5 1e16 1e308 Long/MAX_VALUE 1000000000000000000000N 1E+400M]
              k  [:timeout-ms :connect-timeout-ms]]
        (testing (pr-str k ms)
          (is (http/timeout-option? ms))
          (is (= "ok" (:body (http/request! {:method :get :url (url port "/t") k ms}))))
          (let [resp (http/request! {:method :get :url (url port "/t") :as :stream k ms})]
            (is (= "ok" (http/error-body resp)) "its deadline is a point in time still"))
          (is (= "ok" (http/error-body {:body "ok"} ms)))
          (is (= {:timeout-ms (if (< 1000000000000000 ms) 1000000000000000 ms) :connect-timeout-ms 7}
                 (http/timeout-opts {:timeout-ms ms :connect-timeout-ms 7})
                 (http/with-timeouts {} {:timeout-ms ms :connect-timeout-ms 7})))))
      (is (= "ok" (:body (http/request! {:method :get :url (url port "/t") :client (http/client {:connect-timeout-ms Long/MAX_VALUE})}))))
      (finally (stop!)))))

(deftest string-body-coerces-injected-bodies
  (is (= [nil "" "ö" "ö"] (map http/string-body [nil "" "ö" (.getBytes "ö" "UTF-8")])))
  (doseq [body [42 {} (http/stream-body "x")]]
    (is (= :tools.agents.http/invalid-response (:type (ex-data (thrown #(http/string-body body))))))))

;; ---------------------------------------------------------------------------
;; The rest of the HTTP table in docs/qa/core.md
;; ---------------------------------------------------------------------------

(deftest a-cleartext-request-offers-no-http-2
  (let [{:keys [port stop! heads]} (start-raw-server! "HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")]
    (try
      (http/request! {:method :post :url (url port "/x") :body "{}" :timeout-ms 10000})
      (is (= "POST /x HTTP/1.1" (ffirst @heads)))
      (is (not-any? #(re-find #"(?i)upgrade|http2-settings" %) (first @heads)) (pr-str @heads))
      (finally (stop!)))))

(deftest every-status-is-returned-after-one-request
  (doseq [[status body] [[200 ""] [204 nil] [304 nil] [404 "no"] [404 ""] [500 "boom"] [500 ""]
                         [301 "moved"] [302 ""] [307 ""] [308 ""]]
          method [:get :post]]
    (let [target (start-raw-server! "HTTP/1.1 200 OK\r\ncontent-length: 0\r\n\r\n")
          {:keys [port stop! heads]}
          (start-raw-server! (str "HTTP/1.1 " status " X\r\nlocation: " (url (:port target) "/t") "\r\n"
                                  (when body (str "content-length: " (count body) "\r\n")) "\r\n" body))]
      (try
        (let [resp (http/request! {:method method :url (url port "/a") :headers {"x-api-key" "k"} :timeout-ms 10000})]
          (is (= [status (or body "")] ((juxt :status :body) resp)))
          (is (= [1 0] [(count @heads) (count @(:heads target))]) (str status ": a redirect is not followed")))
        (finally (stop!) ((:stop! target)))))))

(deftest a-cut-answer-is-a-transport-failure-without-a-body
  (doseq [[what answer] {"before the headers"        ""
                         "in the headers"            "HTTP/1.1 200 OK\r\ncontent-le"
                         "in a sized body"           "HTTP/1.1 200 OK\r\ncontent-length: 10\r\n\r\nabc"
                         "in a chunked body"         "HTTP/1.1 200 OK\r\ntransfer-encoding: chunked\r\n\r\n5\r\nab"
                         "an answer that is not HTTP" "hello\r\n\r\n"}
          as [:string :bytes]]
    (let [{:keys [port stop!]} (start-raw-server! answer)]
      (try
        (let [e (thrown #(http/request! {:method :get :url (url port "/") :as as :timeout-ms 10000}))]
          (is (instance? java.io.IOException e) what)
          (is (not (http/timeout-exception? e)) what))
        (finally (stop!))))))

(deftest a-timed-out-body-closes-its-connection
  (let [{:keys [port stop! closed]} (start-stall-server! {:mode :body})]
    (try
      (doseq [as [:string :bytes]]
        (is (http/timeout-exception? (thrown #(http/request! {:method :get :url (url port "/") :as as :timeout-ms 300})))))
      (loop [n 0] (when (and (< @closed 2) (< n 500)) (Thread/sleep 10) (recur (inc n))))
      (is (= 2 @closed))
      (finally (stop!)))))

(deftest a-connect-without-an-answer-ends-at-its-own-timeout
  ;; A listener that accepts nothing and whose queue is full leaves a connect unanswered.
  (let [lo   (java.net.InetAddress/getByName "127.0.0.1")
        ss   (java.net.ServerSocket. 0 1 lo)
        port (.getLocalPort ss)
        fill (doall (repeatedly 6 #(let [s (java.net.Socket.)]
                                     (try (.connect s (java.net.InetSocketAddress. lo (int port)) 100)
                                          (catch java.io.IOException _ nil))
                                     s)))]
    (try
      (let [[e ms] (elapsed-ms #(http/request! {:method :get :url (url port "/") :connect-timeout-ms 200 :timeout-ms 20000}))]
        (is (http/timeout-exception? e))
        (is (< ms 10000) "not the timeout of the response"))
      (finally (run! #(.close ^java.net.Socket %) fill) (.close ss)))))

(defn- parse-multipart
  "The parts of a multipart body as [header lines, content], split at the
   delimiter lines as RFC 2046 has it. ISO-8859-1 keeps every byte."
  [^bytes bs boundary]
  (let [parts (str/split (str "\r\n" (String. bs "ISO-8859-1"))
                         (re-pattern (java.util.regex.Pattern/quote (str "\r\n--" boundary))) -1)]
    (is (= ["" "--\r\n"] [(first parts) (last parts)]))
    (for [part (butlast (rest parts))]
      (let [i (str/index-of part "\r\n\r\n")]
        [(str/split (subs part 2 i) #"\r\n") (subs part (+ i 4))]))))

(deftest no-name-or-content-can-add-a-part-or-a-header
  (let [content "v\r\n--B-7\r\nx: y\r\n\r\nz"
        names   ["a\"b" "a\r\nX-Evil: 1" "a\"; filename=\"z" "back\\slash" (str "n" (char 0xe9)) "--B-7f" "x\r\n--B-7f\r\n" "tab\there"]
        parts   (mapcat (fn [n] [{:name n :content content} {:name "f" :filename n :content "c"}]) names)
        parsed  (parse-multipart (concat-bytes (http/multipart-chunks parts "B-7f")) "B-7f")]
    (is (= (take (count parts) (cycle [content "c"])) (map second parsed)))
    (doseq [[headers _] parsed]
      (is (= ["content-disposition"] (remove #{"content-type"} (map #(str/lower-case (first (str/split % #":"))) headers)))
          (pr-str headers)))
    (is (= (count parts) (count (distinct (map ffirst parsed)))) "names that differ stay different"))
  (is (= 100 (count (set (repeatedly 100 #(http/*boundary-fn*))))) "each request has its own boundary"))

(deftest a-body-that-cannot-be-sent-is-refused
  (let [requests (atom 0)
        {:keys [port stop!]} (start-server! 0 "/" (fn [_] (swap! requests inc) {:status 200 :body ""}))
        dir     (.toFile (java.nio.file.Files/createTempDirectory "http-test" (make-array java.nio.file.attribute.FileAttribute 0)))
        f       (java.io.File. dir "f.bin")
        send!   (fn [req] (http/request! (merge {:method :post :url (url port "/") :timeout-ms 10000} req)))
        either  (fn [x] [{:body x} {:multipart [{:name "a" :content x}]}])]
    (try
      (doseq [req (mapcat either [42 {} 'a [1]])]
        (is (= :tools.agents.http/invalid-request (:type (ex-data (thrown #(send! req))))) (pr-str req)))
      (doseq [req (mapcat either [(java.io.File. dir "missing") dir])]
        (is (instance? Exception (thrown #(send! req))) (pr-str req)))
      (is (zero? @requests))
      (testing "a file that is deleted before it is sent again"
        (doseq [req (either f)]
          (reset! requests 0)
          (spit f "0123456789")
          (is (= 200 (:status (send! req))))
          (.delete f)
          (is (instance? Exception (thrown #(send! req))))
          (is (= 1 @requests) "never a request with an empty file")))
      (finally (stop!) (.delete f) (.delete dir)))))

(defn- blocking-stream
  "One byte, then neither read nor close ends before release is delivered:
   both have to ask for the next part."
  ^java.io.InputStream [release]
  (java.io.SequenceInputStream.
   (java.util.Collections/enumeration
    (cons (java.io.ByteArrayInputStream. (.getBytes "x" "UTF-8")) (lazy-seq (deref release 30000 nil) nil)))))

(deftest error-body-does-not-wait-for-a-close-that-blocks
  (testing "when the time is up"
    (let [release (promise)
          [e ms]  (elapsed-ms #(http/error-body {:status 500 :body (blocking-stream release)} 200))]
      (deliver release true)
      (is (instance? java.net.http.HttpTimeoutException e))
      (is (< ms 10000))))
  (testing "after an interruption"
    (let [release (promise) result (promise)
          t (Thread. (fn [] (deliver result (try (http/error-body {:status 500 :body (blocking-stream release)}) (catch Throwable e e)))))]
      (.start t)
      (Thread/sleep 100)
      (.interrupt t)
      (is (instance? InterruptedException (deref result 10000 :still-waiting)))
      (deliver release true)))
  ;; Babashka's proxy cannot override InputStream's close.
  #?(:bb nil
     :clj (testing "when the body has arrived"
            (let [release (promise)
                  body    (proxy [java.io.FilterInputStream] [(http/stream-body "boom")] (close [] (deref release 30000 nil)))
                  [r ms]  (elapsed-ms #(http/error-body {:status 500 :body body} 500))]
              (deliver release true)
              (is (= "boom" r))
              (is (< ms 10000))))))
