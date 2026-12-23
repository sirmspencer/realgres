(ns realgres.server-regression-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import (io.github.sirmspencer.realgres Server)
           (java.nio.file Files Path LinkOption)
           (java.nio.file.attribute FileAttribute FileTime PosixFilePermissions)))

(defn- call-static [method-name types & args]
  (let [method (doto (.getDeclaredMethod Server method-name (into-array Class types)) (.setAccessible true))]
    (.invoke method nil (object-array args))))

(defn- temp-dir [prefix]
  (Files/createTempDirectory prefix (make-array FileAttribute 0)))

(defn- perms [^Path path]
  (PosixFilePermissions/toString (Files/getPosixFilePermissions path (make-array LinkOption 0))))

(def ^:private windows? (.startsWith (System/getProperty "os.name") "Windows"))

;; windows has no posix permissions, and postgres does not check them there
(deftest copy-fallback-keeps-directory-permissions
  (when-not windows?
   (let [from (temp-dir "pgt-copy-from")
         sub (.resolve from "base")
         to (.resolve (temp-dir "pgt-copy-to") "data")
         owner-only (PosixFilePermissions/fromString "rwx------")]
     (Files/createDirectories sub (make-array FileAttribute 0))
     (spit (str (.resolve sub "file")) "contents")
     (Files/setPosixFilePermissions from owner-only)
     (Files/setPosixFilePermissions sub owner-only)
     (call-static "copyFiles" [Path Path] from to)
     (is (= "rwx------" (perms to)))
     (is (= "rwx------" (perms (.resolve to "base"))))
     (is (= "contents" (slurp (str (.resolve to "base/file"))))))))

(deftest clean-stale-spares-young-ownerless-runs
  (let [runs (.resolve ^Path (call-static "cacheRoot" []) "run")
        run (.resolve runs (str "review-ownerless-" (System/nanoTime)))]
    (Files/createDirectories run (make-array FileAttribute 0))
    (testing "a run directory still waiting for its owner file is left alone"
      (Server/cleanStale)
      (is (Files/isDirectory run (make-array LinkOption 0))))
    (testing "an ownerless run directory past the grace period is removed"
      (Files/setLastModifiedTime run (FileTime/fromMillis (- (System/currentTimeMillis) (* 10 60 1000))))
      (Server/cleanStale)
      (is (not (Files/exists run (make-array LinkOption 0)))))))

(deftest crlf-init-file-loads-copy-data
  (let [dir (.toFile (temp-dir "pgt-crlf"))
        schema (io/file dir "schema.sql")]
    (spit schema (str "CREATE TABLE person (id int PRIMARY KEY, name text);\r\n"
                      "COPY person (id, name) FROM stdin;\r\n"
                      "1\tJane Doe\r\n"
                      "2\tJohn Doe\r\n"
                      "\\.\r\n"
                      "INSERT INTO person VALUES (3, 'Richard Roe');\r\n"))
    (with-open [database (Server/database [(str schema)])]
      (is (= [{:id 1 :name "Jane Doe"} {:id 2 :name "John Doe"} {:id 3 :name "Richard Roe"}]
             (jdbc/execute! (.dataSource database) ["select id, name from person order by id"]
                            {:builder-fn rs/as-unqualified-maps}))))))
