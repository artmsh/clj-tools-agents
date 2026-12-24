(ns tools.agents.validate
  "Checks the clients share, in one place because each of them guards a
   credential or an endpoint. INTERNAL: no promise is made to users of the
   library, and names may change.

   Every check takes one value and returns nil when it is usable, or a short
   String saying what is wrong with it, worded to follow the name of the
   thing: (str \"the API key \" problem). The text never holds the value or a
   part of it, so it may go into an exception as it is. Nothing here throws:
   each client throws its own :type.

   Pure functions, identical on JVM Clojure and Babashka."
  (:require [clojure.string :as str]))

(def ^:private control-character
  "contains a control character (a line break at its end, for example)")

(defn header-value-problem
  "Can s be sent as a header value? Visible ASCII, spaces and tabs can.
   Refuses what is not a String, the other control characters (NUL, CR, LF,
   DEL, ...), and every character above U+007E: up to U+00FF java.net.http
   sends \"?\" for it, so another value than the one given, and above that it
   throws an exception that quotes the whole value."
  [s]
  (cond
    (not (string? s))
    "is not a string"
    (some #(let [c (int %)] (or (and (< c 32) (not= c 9)) (= c 127))) s)
    control-character
    (some #(> (int %) 126) s)
    "contains a character that cannot be sent in a header"))

(defn credential-problem
  "Can s be sent as an API key or token? A header value that is not blank and
   has no tab, which got there by a mistake in copying it."
  [s]
  (or (header-value-problem s)
      (when (str/includes? s "\t") control-character)
      (when (str/blank? s) "is blank")))

(defn- authority
  "The text of url between // and the path, or nil. Read from the text, so
   that it is also there for a URL java.net.URI does not accept."
  [url]
  (when (string? url) (second (re-find #"^[^/?#]*//([^/?#]*)" url))))

(defn userinfo-problem
  "Does url carry user information (user:password@host)? It would be sent or
   printed where nobody expects a credential, and it makes one host look like
   another."
  [url]
  (when (some-> (authority url) (str/includes? "@"))
    "contains user information (the part before @), which is not supported"))

(defn- parsed-uri ^java.net.URI [url]
  (when (string? url)
    (try (java.net.URI. url) (catch java.net.URISyntaxException _ nil))))

(defn- loopback-host? [host]
  (let [host (str/lower-case (or host ""))]
    (boolean
     (or (= "localhost" host)
         (when-let [[_ & octets] (re-matches #"127\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})" host)]
           (every? #(<= (parse-long %) 255) octets))
         (re-matches #"\[(::|(0{1,4}:){7})0{0,3}1\]" host)))))

(defn loopback-problem
  "Is url an http or https URL whose host is this machine: localhost, an
   address in 127.0.0.0/8, or ::1? The PARSED host decides, never the way the
   text begins: http://localhost.example.com is not loopback."
  [url]
  (or (userinfo-problem url)
      (let [uri (parsed-uri url)]
        (when-not (and uri
                       (contains? #{"http" "https"} (some-> (.getScheme uri) str/lower-case))
                       (loopback-host? (.getHost uri)))
          "is not a loopback http(s) URL"))))

(defn secure-url-problem
  "May a secret be sent to url? Only over https, or over http to a loopback
   host, and never to a URL with user information."
  [url]
  (or (userinfo-problem url)
      (let [uri    (parsed-uri url)
            scheme (some-> uri .getScheme str/lower-case)]
        (when-not (or (and (= "https" scheme) (not (str/blank? (.getRawAuthority uri))))
                      (nil? (loopback-problem url)))
          "must use https, or http to a loopback host"))))

(defn path-problem
  "Can path be appended to a base URL? Without the \"/\", \"@host/x\" or
   \".host/x\" would turn a bare base URL into one of another host, and the
   credential would go there."
  [path]
  (when-not (and (string? path) (str/starts-with? path "/"))
    "must be a string that begins with \"/\""))

(defn path-id-problem
  "Can id be one segment of a URL path? An empty one would address the
   collection, and \".\" or \"..\" its parent once a proxy normalises the path.
   Everything else is for the caller to percent-encode."
  [id]
  (cond
    (not (string? id))    "is not a string"
    (= "" id)             "is empty"
    (#{"." ".."} id)      "is a dot segment, which would address another resource"))
