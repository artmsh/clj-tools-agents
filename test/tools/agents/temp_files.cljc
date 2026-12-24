(ns tools.agents.temp-files
  "Temporary files and directories for the tests of every suite. They lie below
   one directory per process, which a shutdown hook deletes, so a test need not
   clean up and an aborted run leaves nothing either. Only a process that is
   killed (SIGKILL) leaves its directory."
  (:import [java.io File]
           [java.nio.file Files LinkOption]
           [java.nio.file.attribute FileAttribute]))

(defn delete-tree!
  "Delete f and everything below it. A symbolic link is deleted, never followed,
   and a directory that a test has closed is opened first."
  [f]
  (let [f (File. (str f))]
    (when (Files/isDirectory (.toPath f) (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
      (.setReadable f true)
      (.setWritable f true)
      (.setExecutable f true)
      (run! delete-tree! (.listFiles f)))
    (.delete f)))

(def ^:private root
  (delay
    (let [dir (.toFile (Files/createTempDirectory "clj-tools-agents-test" (make-array FileAttribute 0)))]
      (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable (fn [] (delete-tree! dir))))
      dir)))

(defn temp-dir
  "A new empty directory."
  (^File [] (temp-dir "dir"))
  (^File [prefix]
   (.toFile (Files/createTempDirectory (.toPath ^File @root) prefix (make-array FileAttribute 0)))))

(defn temp-file
  "A new empty file whose name ends in suffix."
  ^File [prefix suffix]
  (File/createTempFile prefix suffix @root))
