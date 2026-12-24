(ns tools.agents.simulation.http-test
  "Laws of tools.agents.http and tools.agents.validate. What they encode is
   read back by decoders written here from the URL standard and RFC 7578, what
   they accept is given to the JDK, and what request! accepts has to arrive on
   a socket as it was."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [tools.agents.anthropic :as a]
            [tools.agents.http :as http]
            [tools.agents.simulation :as sim :refer [pick weighted many one-in? cover!]]
            [tools.agents.test-support :refer [start-raw-server!]]
            [tools.agents.validate :as validate]))

(defn- thrown [f] (try (f) nil (catch Exception e e)))
(defn- latin1 [^bytes bs] (String. bs "ISO-8859-1"))
(defn- latin1->utf8 [^String s] (String. (.getBytes s "ISO-8859-1") "UTF-8"))

;; ---------------------------------------------------------------------------
;; Query strings
;; ---------------------------------------------------------------------------

(defn- form-decode "The [name value] pairs of an application/x-www-form-urlencoded text." [s]
  (let [decode #(latin1->utf8 (str/replace (str/replace % "+" " ") #"%([0-9A-F]{2})"
                                           (fn [[_ hex]] (str (char (Integer/parseInt hex 16))))))]
    (mapv (fn [pair] (mapv decode (str/split pair #"=" 2))) (str/split s #"&"))))

(defn- label [x] (if (keyword? x) (name x) (str x)))

(defn- pairs "The bracket scheme: one pair for each leaf that has a text." [path v]
  (cond (map? v)          (mapcat (fn [[k x]] (pairs (if path (str path "[" (label k) "]") (label k)) x)) v)
        (vector? v)       (mapcat #(pairs (str path "[]") %) v)
        (contains? #{nil ""} v) []
        :else             [[path (label v)]]))

(defn- query-case [r]
  (into {} (many r 0 4 #(vector (weighted r [[3 (sim/text r 2)] [1 :limit] [1 :a/b]]) (if (one-in? r 5) (pick r [:desc true 10]) (sim/json r 2))))))

(defn- check-query [params]
  (let [query (http/encode-params params) want (pairs nil params)]
    (cover! [:pairs (min 4 (count want))])
    (cond (empty? want)                                         (when query {:class :not-nil :detail query})
          (not (re-matches #"[A-Za-z0-9*._+%=&-]+" (str query))) {:class :alphabet :detail query}
          (not= want (form-decode query))                       {:class :pairs :detail [want (form-decode query)]})))

(deftest a-query-decodes-to-the-pairs-of-the-bracket-scheme
  (sim/check! "http, query" {:gen query-case :check check-query :smaller sim/smaller :n 800}))

;; ---------------------------------------------------------------------------
;; Path segments
;; ---------------------------------------------------------------------------

(defn- check-segment [id]
  (let [usable? (not (contains? #{"" "." ".."} id))
        ;; URLDecoder reads forms, where a plus sign is a space.
        decode  #(java.net.URLDecoder/decode (str/replace % "+" "%2B") "UTF-8")
        plain   (http/encode-path-segment id)
        checked (try (a/path-segment "caller" "thing" id) (catch Exception e (:type (ex-data e))))]
    (cover! usable?)
    (cond (not (re-matches #"(?:[A-Za-z0-9\-._~!$&'()*+,;=:@]|%[0-9A-F]{2})*" plain)) {:class :alphabet :detail plain}
          (not= id (decode plain))                                              {:class :value :detail plain}
          (nil? (validate/path-id-problem id))
          (cond (not usable?)                                                   {:class :accepted :detail checked}
                (not (string? checked))                                         {:class :refused :detail checked}
                (re-find #"[/?#]" checked)                                      {:class :segments :detail checked}
                (not= id (decode checked))                                      {:class :anthropic :detail checked})
          (not= :tools.agents.anthropic.error/invalid-argument checked)         {:class :type :detail checked}
          usable?                                                               {:class :needless :detail id})))

(deftest an-id-is-one-path-segment-that-decodes-to-it
  (sim/check! "http, path segments" {:gen (fn [r] (if (one-in? r 8) (pick r ["" "." ".."]) (sim/text r 4))) :check check-segment :smaller sim/smaller :n 500}))

;; ---------------------------------------------------------------------------
;; Multipart
;; ---------------------------------------------------------------------------

(def ^:private boundary "B7")

(defn- part-case [r]
  (let [content (apply str (many r 0 4 #(if (one-in? r 2) (pick r ["\r\n--B" "--B" "\r\n" "--" "\r\n\r\n"]) (sim/text r 2))))]
    {:name     (sim/text r 3)
     :kind     (pick r [:string :string :bytes :file])
     :content  (if (one-in? r 4) (str content (char 0xff)) content)
     :filename (weighted r [[2 nil] [2 (sim/text r 3)]])
     :type     (weighted r [[4 nil] [4 "text/plain; charset=utf-8"] [1 "a/b\r\nx-evil: 1"] [1 (str "a/b" (char 127))]])}))

(defn- given-part "The part, and what a File stands for in the body." [{:keys [kind content filename type] :as part}]
  (cond-> {:name (:name part) :content (case kind :string content :bytes (.getBytes ^String content "UTF-8") :file (java.io.File. "dir" "f \"x\".bin"))}
    filename (assoc :filename filename)
    type     (assoc :content-type type)))

(defn- read-part "One part between two delimiters: [disposition-fields type content]." [s]
  (let [[_ head content] (re-matches #"(?s)\r\n(.*?)\r\n\r\n(.*)" s)
        [disposition & more] (map latin1->utf8 (str/split (str head) #"\r\n"))
        [_ part-name _ filename] (re-matches #"(?s)Content-Disposition: form-data; name=\"([^\"]*)\"(; filename=\"([^\"]*)\")?" (str disposition))]
    [part-name filename (mapv #(str/replace % #"^Content-Type: " "") more) content]))

(defn- wanted-part [{:keys [kind content filename type] :as part}]
  (let [quoted   #(apply str (map (fn [c] (get {\" "%22" \return "%0D" \newline "%0A"} c c)) %))
        filename (or filename (when (= :file kind) "f \"x\".bin"))]
    [(quoted (:name part)) (some-> filename quoted) (if-let [t (or type (when filename "application/octet-stream"))] [t] [])
     (if (= :file kind) "FILE" (latin1 (.getBytes ^String content "UTF-8")))]))

(defn- check-parts [parts]
  (let [refused? (some #(re-find #"[\r\x7f]" (str (:type %))) parts)
        chunks   (try (http/multipart-chunks (map given-part parts) boundary) (catch Exception e (:type (ex-data e))))]
    (cover! (if refused? :refused [:parts (count parts)]))
    (if (or refused? (keyword? chunks))
      (when-not (and refused? (= ::http/invalid-request chunks)) {:class :refusal :detail chunks})
      (let [body   (apply str (map #(if (bytes? %) (latin1 %) "FILE") chunks))
            pieces (str/split (str "\r\n" body) #"\r\n--B7" -1)
            read   (mapv read-part (butlast (rest pieces)))]
        (cond (not= ["" "--\r\n"] [(first pieces) (last pieces)]) {:class :frame :detail body}
              (not= (mapv wanted-part parts) read)                {:class :parts :detail [(mapv wanted-part parts) read]})))))

(deftest a-multipart-body-is-read-back-as-its-parts
  (sim/check! "http, multipart" {:gen (fn [r] (many r 0 4 #(part-case r))) :check check-parts :n 500
                                 :smaller (fn [parts] (concat (sim/drop-each parts)
                                                              (for [i (range (count parts)) k [:name :content :filename] s (sim/smaller (get-in parts [i k]))]
                                                                (assoc-in parts [i k] s))))}))

;; ---------------------------------------------------------------------------
;; Headers
;; ---------------------------------------------------------------------------

(defn- jdk-takes? [value]
  (nil? (thrown #(.header (java.net.http.HttpRequest/newBuilder (java.net.URI/create "http://x")) "x-a" value))))

(defn- header-text
  "Text for a header, without what R106 is about: a tab, and U+0080 to U+00FF."
  [r]
  (str/replace (apply str (many r 0 4 #(weighted r [[6 (pick r ["k" "sk-" "~" " " "9"])] [2 (str (char (.nextInt ^java.util.Random r 400)))] [1 (sim/text r 1)]])))
               #"[\x09\x80-\xff]" ""))

(defn- check-header-value [s]
  (let [s (str "MARK" s) problem (validate/header-value-problem s) control? (re-find #"[\x00-\x08\x0a-\x1f\x7f]" s)]
    (cover! (if problem :refused :taken))
    (cond (and (nil? problem) (not (jdk-takes? s)))            {:class :jdk-refuses :detail s}
          (and problem (re-matches #"[\x20-\x7e\t]*" s))        {:class :needless :detail [s problem]}
          (and (nil? problem) (re-find #"[^\x00-\x7e]" s))     {:class :changed :detail s}
          (and (nil? problem) control?)                        {:class :control :detail s}
          (and problem (str/includes? problem "MARK"))         {:class :shown :detail problem}
          (and (not (str/includes? s "\t"))
               (not= problem (validate/credential-problem s))) {:class :credential :detail [problem (validate/credential-problem s)]})))

(deftest a-value-called-usable-is-one-the-jdk-takes
  (sim/check! "validate, header values" {:gen header-text :check check-header-value :smaller sim/smaller :n 800}))

(defn- check-normalized [headers]
  (let [normal (http/normalize-headers headers)
        want   (reduce (fn [acc [k vs]] (update acc (str/lower-case k) (fnil into []) vs)) {} headers)]
    (when (not= want (update-vals normal #(if (vector? %) % [%]))) {:class :values :detail [want normal]})))

(deftest every-value-of-a-header-is-kept-in-order
  (sim/check! "http, response headers"
              {:gen (fn [r] (into {} (many r 0 6 #(vector (pick r ["A" "a" "Set-Cookie" "set-cookie" "SET-COOKIE" "b"]) (many r 1 3 (fn [] (sim/text r 2)))))))
               :check check-normalized :smaller sim/smaller :n 500}))

;; request! on a socket ------------------------------------------------------

(defn- request-case [text]
  (fn [r]
    {:method  (pick r [:get :post "Put" 'delete])
     :suffix  (str (pick r ["" "" "?a=1" "?"]) (pick r ["" "" "#" "#f" "#f?x"]))
     :query   (into {} (many r 0 2 #(vector (pick r ["q" "x y"]) (sim/text r 2))))
     :headers (into {} (many r 0 3 #(vector (pick r ["x-a" "X-B" :x-c]) (if (one-in? r 3) (many r 1 3 (fn [] (text r))) (text r)))))}))

(defn- ascii-or-refused [r]
  (weighted r [[12 (apply str (many r 0 4 #(pick r ["k" "a b" "~" ":" "\"" "," "%0A" "==" "a\tb"])))]
               [1 (str "MARK" (pick r ["\n" "\r\nx: y" (char 0) (char 0x80) (char 0xe9) (char 0xff) (char 0x100) (char 0x4e2d)]))]]))

(defn- check-request [port heads]
  (fn [{:keys [method suffix query headers]}]
    (let [values   (fn [v] (if (vector? v) v [v]))
          refused? (some #(re-find #"[^\x20-\x7e\t]" %) (mapcat values (vals headers)))
          before   (count @heads)
          error    (thrown #(http/request! {:method method :url (str "http://127.0.0.1:" port "/p" suffix) :query query :headers headers}))
          head     (get @heads before)
          lines    (map #(str/split % #":" 2) (rest head))
          qs       (http/encode-params query)
          before-# (first (str/split (str "/p" suffix) #"#"))
          ;; Without a query the JDK drops a "?" at the end.
          target   (if qs (str before-# (if (str/includes? before-# "?") "&" "?") qs) (str/replace before-# #"\?$" ""))]
      (cover! (if refused? :refused :sent))
      (cond
        refused? (let [{:keys [type problem header]} (ex-data error)]
                   (cond (not= [::http/invalid-request :header] [type problem]) {:class :refusal :detail (str error)}
                         (not (contains? (set (map label (keys headers))) header)) {:class :name :detail header}
                         (str/includes? (pr-str (Throwable->map error)) "MARK") {:class :shown :detail (str error)}
                         head {:class :sent :detail head}))
        error {:class :threw :detail (str error)}
        (not= (str (str/upper-case (name method)) " " target " HTTP/1.1") (first head)) {:class :request-line :detail (first head)}
        :else
        (some (fn [[k v]]
                (let [want (map str/trim (values v))
                      got  (keep (fn [[n x]] (when (= (str/lower-case n) (str/lower-case (label k))) (str/trim (str x)))) lines)]
                  (when (not= want got) {:class :header :detail [k want got]})))
              headers)))))

(deftest a-request-arrives-as-it-was-given
  (let [{:keys [port heads stop!]} (start-raw-server! "HTTP/1.1 200 OK\r\nconnection: close\r\ncontent-length: 2\r\n\r\n{}")]
    (try
      (sim/check! "http, requests" {:gen (request-case ascii-or-refused) :check (check-request port heads) :smaller sim/smaller-parts :n 50})
      (finally (stop!)))))

;; ---------------------------------------------------------------------------
;; Loopback and user information
;; ---------------------------------------------------------------------------

(def ^:private hosts
  ["localhost" "LocalHost" "127.0.0.1" "127.1" "127.0.0.01" "127.0.0.256" "128.0.0.1" "2130706433" "0x7f.0.0.1" "0.0.0.0" "[::1]" "[::]" "[0:0:0:0:0:0:0:1]"
   "[::0001]" "[::ffff:127.0.0.1]" "[::1%25lo0]" "evil.example" "%6cocalhost" "localhost.evil.example" "127.0.0.1.evil.example"])

(defn- url-case [r]
  (if (one-in? r 4)
    {:sure? true :url (str (pick r ["http" "HTTPS"]) "://127." (str/join "." (many r 3 3 #(.nextInt ^java.util.Random r 256))) (pick r ["" ":8080"]) (pick r ["" "/v1" "?a=@b" "/@x"]))}
    {:sure? false
     :url (apply str (concat [(pick r ["http://" "https://" "http://" "HTTP://" "ftp://" "//" "http:/" "" " http://"])]
                             (many r 1 3 #(weighted r [[6 (pick r hosts)] [2 (pick r ["@" "." ":80" ":" "\\" "#" "?" "/" "%00" "\t" ":u:p@"])]]))
                             [(pick r ["" "" ":1" "/v1" "/@"])]))}))

(defn- address-text?
  "Is host the text of an address? InetAddress would ask a name server for
   anything else, 3. and 127.0.0.256 too."
  [host]
  (or (re-matches #"\[[0-9a-fA-F:.]+\]" host)
      (when-let [[_ & octets] (re-matches #"(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})" host)]
        (every? #(<= (parse-long %) 255) octets))))

(defn- loopback-address? [host]
  (let [address (.getHostAddress ^java.net.InetAddress (java.net.InetAddress/getByName host))]
    (or (str/starts-with? address "127.") (= "0:0:0:0:0:0:0:1" (first (str/split address #"%"))))))

(defn- check-url [{:keys [sure? url]}]
  (let [uri     (try (java.net.URI. url) (catch java.net.URISyntaxException _ nil))
        host    (some-> uri .getHost)
        ;; Only the text of an address is given to InetAddress, so nothing asks a name server.
        local?  (and host (or (= "localhost" (str/lower-case host))
                              (and (address-text? host) (loopback-address? host))))
        problem (validate/loopback-problem url)
        user    (validate/userinfo-problem url)]
    (cover! (if problem :refused :loopback))
    (cond (and (nil? problem) (not local?))                {:class :not-loopback :detail host}
          (and sure? problem)                              {:class :needless :detail problem}
          (and (nil? problem) (validate/secure-url-problem url)) {:class :insecure :detail url}
          (and (nil? user) (some-> uri .getRawUserInfo))   {:class :user-missed :detail url}
          (and user (not (str/includes? url "@")))         {:class :user-invented :detail url}
          (and user (nil? problem))                        {:class :user-accepted :detail url})))

(deftest loopback-means-that-the-jdk-connects-to-this-machine
  (sim/check! "validate, loopback" {:gen url-case :check check-url :smaller sim/smaller-parts :n 600}))