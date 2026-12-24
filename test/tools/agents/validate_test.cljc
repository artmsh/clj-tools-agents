(ns tools.agents.validate-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.validate :as v]))

(defn- ch [n] (str (char n)))

(deftest header-values
  (doseq [good ["sk-ant-api03_abc.DEF" "Bearer x" "" " " "a\tb" "!~"]]
    (is (nil? (v/header-value-problem good)) (pr-str good)))
  (doseq [bad [nil 5 :k ["a"] (StringBuilder. "a") "a\n" "\na" "a\r\nb: c"
               (ch 0) (ch 1) (ch 31) (ch 127) (ch 128) (ch 160) (str "a" (ch 233)) (ch 255) (ch 256) (ch 20013)]]
    (is (string? (v/header-value-problem bad)) (pr-str bad))))

(deftest credentials-are-header-values-that-are-not-blank
  (is (nil? (v/credential-problem "sk-1")))
  (doseq [bad [nil "" " " "sk\n" 5 "s\tk" (str "sk" (ch 233))]]
    (is (string? (v/credential-problem bad)) (pr-str bad))))

(def ^:private loopback
  ["http://localhost" "http://localhost:8080/v1" "HTTP://LOCALHOST:1" "https://localhost"
   "http://127.0.0.1" "http://127.0.0.1:9/base?x=@" "http://127.1.2.3" "http://127.255.255.255"
   "http://[::1]" "http://[::1]:1/v1" "http://[0:0:0:0:0:0:0:1]"])

(def ^:private not-loopback
  ["http://localhost.evil.example" "http://localhostevil.example" "http://127.0.0.1.evil.example"
   "http://127.0.0.10x.example" "http://[::1].evil.example" "http://127.0.0.256" "http://128.0.0.1"
   "http://0.0.0.0" "http://[::]" "http://[::2]" "http://10.0.0.1" "http://gateway" "http://"
   "ftp://localhost" "//localhost" "localhost" "localhost:80" "" " http://localhost" "http://localhost "
   "http://evil.example/http://localhost" "http://evil.example#localhost" nil 5])

(def ^:private with-userinfo
  ["http://localhost@evil.example" "http://localhost:80@evil.example" "https://USR:PWSECRET@x.example/v1"
   "http://USR:PWSECRET@localhost" "https://@x.example" "https://USR:PW SECRET@x.example"])

(deftest loopback-is-decided-by-the-parsed-host
  (doseq [url loopback] (is (nil? (v/loopback-problem url)) url))
  (doseq [url (concat not-loopback with-userinfo ["https://api.example.com"])]
    (is (string? (v/loopback-problem url)) (pr-str url))))

(deftest secrets-go-to-https-or-loopback-only
  (doseq [url (concat loopback ["https://api.example.com" "HTTPS://X.example/v1" "https://my_gateway:1/v1"])]
    (is (nil? (v/secure-url-problem url)) url))
  (doseq [url (concat not-loopback with-userinfo ["https://" "https:///v1" "https:x"])]
    (is (string? (v/secure-url-problem url)) (pr-str url))))

(deftest user-information
  (doseq [url with-userinfo] (is (string? (v/userinfo-problem url)) url))
  (doseq [url (concat ["https://x.example/@me" "https://x.example?u=a@b" "https://x.example#a@b" nil 5 ""] loopback)]
    (is (nil? (v/userinfo-problem url)) (pr-str url))))

(deftest path-ids
  (doseq [good ["a" "a/b" "..." ".a" "%2e%2e" " " "../x" (ch 233)]]
    (is (nil? (v/path-id-problem good)) (pr-str good)))
  (doseq [bad ["" "." ".." nil 5 :k]]
    (is (string? (v/path-id-problem bad)) (pr-str bad))))

(deftest a-problem-never-quotes-the-value
  (testing "whole values and the parts that matter"
    (doseq [[check value] [[v/header-value-problem "TOPSECRET\n"] [v/header-value-problem (str "TOPSECRET" (ch 256))]
                           [v/credential-problem "TOPSECRET\r"] [v/credential-problem [:TOPSECRET]]
                           [v/userinfo-problem "https://u:TOPSECRET@x"] [v/loopback-problem "http://TOPSECRET"]
                           [v/secure-url-problem "http://u:TOPSECRET@localhost"] [v/secure-url-problem "http://TOPSECRET"]
                           [v/path-id-problem [:TOPSECRET]]]]
      (let [problem (check value)]
        (is (string? problem))
        (is (not (str/includes? problem "TOPSECRET")) problem)))))
