(ns tools.agents.temp-files-test
  "What the shutdown hook of tools.agents.temp-files relies on."
  (:require [clojure.test :refer [deftest is]]
            [tools.agents.temp-files :refer [delete-tree! temp-dir temp-file]])
  (:import [java.io File]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute PosixFilePermissions]))

(defn- link! [^File from ^File to]
  (Files/createSymbolicLink (.toPath from) (.toPath to) (make-array FileAttribute 0)))

(deftest a-tree-is-deleted-with-its-links-but-not-what-they-lead-to
  (let [outside (temp-dir "outside")
        kept    (File. outside "kept.txt")
        tree    (temp-dir "tree")
        closed  (File. tree "a/closed")]
    (spit kept "kept")
    (.mkdirs closed)
    (spit (File. closed "f") "x")
    (link! (File. closed "to-dir") outside)
    (link! (File. tree "to-file") kept)
    (link! (File. tree "dangling") (File. outside "missing"))
    (link! (File. tree "loop") tree)
    (Files/setPosixFilePermissions (.toPath closed) (PosixFilePermissions/fromString "---------"))
    (delete-tree! tree)
    (is (not (.exists tree)))
    (is (= "kept" (slurp kept)))))

(deftest deleting-a-link-leaves-its-target
  (let [dir  (temp-dir)
        kept (File. dir "kept.txt")
        link (File. (temp-dir) "link")]
    (spit kept "kept")
    (link! link dir)
    (delete-tree! link)
    (is (not (.exists link)))
    (is (.exists kept))))

(deftest all-of-them-lie-in-one-directory
  (is (= 1 (count (set (map #(.getParentFile ^File %) [(temp-dir) (temp-dir "x") (temp-file "abc" ".bin")])))))
  (is (= 2 (count (set [(temp-dir "x") (temp-dir "x")])))))
