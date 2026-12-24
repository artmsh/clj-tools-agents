(ns tools.agents.anthropic.support
  "What the Anthropic tests share: exceptions looked at as a whole, fake
   transports, and profile directories in temporary folders."
  (:require [clojure.string :as str]
            [tools.agents.anthropic :as a]
            [tools.agents.anthropic.credentials :as creds]
            [tools.agents.token :as token])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(defn ch "The one-character String of code point n." [n] (str (char n)))

(defn thrown "The exception f throws, or nil." [f] (try (f) nil (catch Exception e e)))

(defn err-type [e] (:type (ex-data e)))

(defn everything
  "All the text an exception and its causes would show."
  [e]
  (str/join "\n" (for [e (take-while some? (iterate ex-cause e))]
                   (str e " " (pr-str (ex-data e))))))

(defn leaks? [e secret] (str/includes? (everything e) secret))

(defn recorder
  "[http-fn requests]: http-fn records every request, answers with
   (respond req), and like the JDK's client throws an exception quoting a
   header value it cannot build."
  [respond]
  (let [requests (atom [])]
    [(fn [req]
       (doseq [v (vals (:headers req)) :when (some #(< (int %) 32) (str v))]
         (throw (IllegalArgumentException. (str "invalid header value: \"" v "\""))))
       (swap! requests conj req)
       (respond req))
     requests]))

(defn json-reply
  ([m] (json-reply 200 m))
  ([status m] {:status status :headers {} :body (if (string? m) m (a/write-json m))}))

(defn source
  "A TokenSource handing out tokens in order, the last one for ever."
  [& tokens]
  (let [left (atom tokens)]
    (reify token/TokenSource
      (-token [_] (let [t (first @left)] (when (next @left) (swap! left next)) t))
      (-invalidate [_ _] false))))

(defn temp-dir ^File []
  (.toFile (Files/createTempDirectory "anthropic-test" (make-array FileAttribute 0))))

(defn profile-file
  "The default profile's file below dir, sub \"configs\" or \"credentials\"."
  ^File [dir sub]
  (File. (File. (str dir) ^String sub) "default.json"))

(defn write-profile!
  "Write one file of the default profile, 0600; m is a map or the raw text."
  [dir sub m]
  (let [f (profile-file dir sub)]
    (.mkdirs (.getParentFile f))
    (spit f (if (string? m) m (a/write-json m)))
    (Files/setPosixFilePermissions (.toPath f) (PosixFilePermissions/fromString "rw-------"))
    f))

(defn profile-dir
  "A config directory whose default profile has these two files."
  [config credentials]
  (let [dir (temp-dir)]
    (write-profile! dir "configs" config)
    (when credentials (write-profile! dir "credentials" credentials))
    dir))

(def oauth-config {"version" "1.0" "authentication" {"type" "user_oauth" "client_id" "c"}})

(defn oidc-config
  "An oidc_federation profile reading its identity token from a new file."
  []
  (let [f (File. (temp-dir) "jwt")]
    (spit f "ASSERTIONSECRET")
    {"version" "1.0" "organization_id" "org"
     "authentication" {"type" "oidc_federation" "federation_rule_id" "fdrl_1"
                       "identity_token" {"source" "file" "path" (str f)}}}))

(def expired-creds
  {"type" "oauth_token" "access_token" "OLDACCESSSECRET" "refresh_token" "REFRESHSECRET" "expires_at" 1})

(defn default-source
  "The TokenSource of the default profile below dir; opts as profile-source's."
  ([dir http] (default-source dir http {}))
  ([dir http opts]
   (:credential-source (creds/profile-source (merge {:config-dir dir :home (str dir) :getenv {} :http-fn http} opts)))))
