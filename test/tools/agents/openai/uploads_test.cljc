(ns tools.agents.openai.uploads-test
  "Upload input that cannot work is invalid-request before any request, for
   every function that reads a local file."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tools.agents.openai :as oai]
            [tools.agents.openai.agents :as agents]
            [tools.agents.openai.files :as files]
            [tools.agents.openai.images :as images]
            [tools.agents.test-support :refer [recording-http start-server!]]))

(def ^:private uploads
  "[name f]: (f client file) uploads file."
  [["files/files-create" #(files/files-create %1 {"file" %2 "purpose" "batch"})]
   ["files/files-create" #(files/files-create %1 {"file" {:content %2 :filename "a.jsonl"} "purpose" "batch"})]
   ["images/images-edit" #(images/images-edit %1 {"image" %2 "prompt" "p"})]
   ["images/images-edit" #(images/images-edit %1 {"image" [{:content (.getBytes "x") :filename "a.png"} %2] "prompt" "p"})]
   ["images/images-edit" #(images/images-edit %1 {"image" {:content (.getBytes "x") :filename "a.png"} "mask" %2 "prompt" "p"})]
   ["images/images-create-variation" #(images/images-create-variation %1 {"image" %2})]
   ["agents/environments-files-create" #(agents/environments-files-create %1 "e" {"type" "inline" "path" "/workspace/x" "data" %2})]])

(defn- attempt [f file]
  (let [{:keys [http calls]} (recording-http (fn [_] {:status 200 :headers {} :body "{}"}))
        c (oai/client {:api-key "k" :base-url "https://fake.example/v1" :http http :max-retries 2})
        e (try (f c file) nil (catch Exception e e))]
    {:type (:type (ex-data e)) :message (str (ex-message e)) :requests (count @calls)}))

(defn- temp-dir ^java.io.File []
  (.toFile (java.nio.file.Files/createTempDirectory "openai-uploads" (make-array java.nio.file.attribute.FileAttribute 0))))

(deftest a-local-file-that-cannot-be-read-is-invalid-request
  (let [dir        (temp-dir)
        unreadable (java.io.File. dir "unreadable")]
    (try
      (spit unreadable "x")
      (.setReadable unreadable false false)
      (doseq [[what ^java.io.File file] (cond-> {"a missing file" (java.io.File. dir "missing")
                                                 "a directory"    dir
                                                 "a missing directory" (java.io.File. "/nonexistent/dir/a.jsonl")}
                                          ;; root reads everything
                                          (not (.canRead unreadable)) (assoc "an unreadable file" unreadable))
              [as value] {"File" file "Path" (.toPath file)}
              [fname f]  uploads]
        (testing (str fname " with " what " as a " as)
          (let [{:keys [type message requests]} (attempt f value)]
            (is (= :tools.agents.openai/invalid-request type))
            (is (zero? requests))
            (is (str/starts-with? message (str "tools.agents.openai." fname ": "))))))
      (finally (.delete unreadable) (.delete dir)))))

(deftest files-create-needs-a-purpose
  (let [file {:content (.getBytes "{}") :filename "a.jsonl"}]
    (doseq [request [{"file" file} {"file" file "purpose" nil} {"file" file "purpose" ""} {:file file :purpose "  "}]]
      (testing (pr-str (dissoc request "file" :file))
        (let [{:keys [type message requests]} (attempt (fn [c _] (files/files-create c request)) nil)]
          (is (= :tools.agents.openai/invalid-request type))
          (is (str/includes? message "purpose"))
          (is (zero? requests)))))
    (is (= [nil 1] ((juxt :type :requests) (attempt (fn [c _] (files/files-create c {:file file :purpose :batch})) nil))))))

(deftest an-empty-file-is-uploaded
  (let [dir   (temp-dir)
        empty (java.io.File. dir "empty.jsonl")
        seen  (atom [])
        {:keys [port stop!]} (start-server! 0 "/v1" (fn [req] (swap! seen conj req) {:status 200 :body "{}"}))]
    (try
      (spit empty "")
      (doseq [[_ f] uploads]
        (f (oai/client {:api-key "k" :base-url (str "http://127.0.0.1:" port "/v1") :max-retries 0}) empty))
      (is (= (count uploads) (count @seen)))
      (is (every? #(= (str (alength ^bytes (:body-bytes %))) (get (:headers %) "content-length")) @seen))
      (finally (stop!) (.delete empty) (.delete dir)))))
