(ns realgres.server-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc])
  (:import (io.github.sirmspencer.realgres Server)))

(defn- ds [^io.github.sirmspencer.realgres.Server$Instance in]
  (jdbc/get-datasource {:jdbcUrl (str "jdbc:postgresql://localhost:" (.port in) "/postgres?user=postgres")}))

(deftest server-lifecycle
  (testing "binaries unpack once into the cache"
    (is (some #(.exists (io/file (str (Server/binaries)) %)) ["bin/postgres" "bin/postgres.exe"])))
  (testing "a launched server takes connections and goes away on stop"
    (let [in (Server/launch)
          run (.getParent (.data in))]
      (is (re-find #"PostgreSQL 17" (:version (jdbc/execute-one! (ds in) ["select version()"]))))
      (is (= {:n 2} (jdbc/execute-one! (ds in) ["select 1 + 1 as n"])))
      (.stop in)
      (is (not (.isAlive (.process in))))
      (is (not (.exists (.toFile run))))))
  (testing "a server whose JVM is gone is stopped and removed by the next launch"
    (let [in (Server/launch)
          run (.getParent (.data in))
          gone (doto (.start (ProcessBuilder. ["true"])) (.waitFor))]
      (spit (str (.resolve run "owner")) (str (.pid gone)))
      (Server/cleanStale)
      (is (not (.isAlive (.process in))))
      (is (not (.exists (.toFile run))))
      (.stop in))))

(defn- sql-file [dir name text]
  (let [f (io/file dir name)]
    (spit f text)
    (.toPath f)))

(defn- db-ds [^io.github.sirmspencer.realgres.Server$Instance in db]
  (jdbc/get-datasource {:jdbcUrl (str "jdbc:postgresql://localhost:" (.port in) "/" db "?user=postgres")}))

(defn- cluster-dir [files]
  (io/file (System/getProperty "user.home") ".cache/realgres/clusters" (Server/clusterKey files)))

(deftest server-clusters
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "pgt-init" (make-array java.nio.file.attribute.FileAttribute 0)))
        roles (sql-file dir "roles.sql" "CREATE ROLE pgt_test_reader NOLOGIN;\n")
        schema (sql-file dir "schema.sql"
                         (str "\\connect test\n"
                              "SET search_path = '';\n"
                              "CREATE TABLE public.person (id int PRIMARY KEY, name text);\n"
                              "CREATE FUNCTION public.shout(t text) RETURNS text LANGUAGE sql AS $$ SELECT upper(t); $$;\n"
                              "COPY public.person (id, name) FROM stdin;\n"
                              "1\tJane Doe\n"
                              "2\tJohn Doe\n"
                              "\\.\n"
                              "GRANT SELECT ON public.person TO pgt_test_reader;\n"))
        files (java.util.List/of roles schema)]
    (testing "init files load into the template, and each name is a copy of it"
      (let [in (Server/launch files)]
        (try
          (Server/createDatabase in "app")
          (Server/createDatabase in "app")
          (Server/createDatabase in "other")
          (is (= [{:name "JANE DOE"} {:name "JOHN DOE"}]
                 (jdbc/execute! (db-ds in "app") ["select public.shout(name) as name from public.person order by id"]
                                {:builder-fn next.jdbc.result-set/as-unqualified-maps})))
          (is (= {:n 1} (jdbc/execute-one! (db-ds in "app") ["select count(*)::int as n from pg_roles where rolname = 'pgt_test_reader'"])))
          (jdbc/execute! (db-ds in "app") ["insert into public.person values (3, 'Richard Roe')"])
          (is (= {:n 2} (jdbc/execute-one! (db-ds in "other") ["select count(*)::int as n from public.person"])))
          (finally (.stop in)))))
    (testing "the same files reuse the cluster"
      (let [built (.lastModified (io/file (cluster-dir files) "PG_VERSION"))
            in (Server/launch files)]
        (.stop in)
        (is (= built (.lastModified (io/file (cluster-dir files) "PG_VERSION"))))))
    (testing "changed contents make another cluster"
      (let [before (Server/clusterKey files)]
        (spit (.toFile roles) "CREATE ROLE pgt_test_writer NOLOGIN;\n")
        (is (not= before (Server/clusterKey files)))))
    (testing "a failing statement is named with its file and line"
      (let [bad (sql-file dir "bad.sql" "CREATE TABLE ok (id int);\n\nSELECT * FROM missing;\n")]
        (is (thrown-with-msg? IllegalStateException #"at bad.sql:3"
                              (Server/launch (java.util.List/of bad))))
        (testing "and leaves no build or run directory behind"
          (let [cache (io/file (System/getProperty "user.home") ".cache/realgres")
                pid (str (.pid (java.lang.ProcessHandle/current)) "-")]
            (is (empty? (filter #(.startsWith (.getName %) "build-") (.listFiles (io/file cache "clusters")))))
            (is (empty? (filter #(.startsWith (.getName %) pid) (.listFiles (io/file cache "run")))))))))))

(deftest server-database-handle
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "pgt-handle" (make-array java.nio.file.attribute.FileAttribute 0)))
        schema (io/file dir "schema.sql")]
    (spit schema "CREATE TABLE person (id int PRIMARY KEY, name text);\nINSERT INTO person VALUES (1, 'Jane Doe');\n")
    (let [database (Server/database [(str schema)])
          run (.getParent (.data (.instance database)))]
      (with-open [_ database]
        (testing "the datasource and the url reach the loaded database"
          (is (= {:name "Jane Doe"} (jdbc/execute-one! (.dataSource database) ["select name from person"]
                                                       {:builder-fn next.jdbc.result-set/as-unqualified-maps})))
          (is (= {:n 1} (jdbc/execute-one! (jdbc/get-datasource {:jdbcUrl (.jdbcUrl database)})
                                           ["select count(*)::int as n from person"])))
          (is (= "test" (.databaseName database)))
          (is (pos? (.port database)))))
      (testing "close stops the server and removes its files"
        (is (not (.isAlive (.process (.instance database)))))
        (is (not (.exists (.toFile run))))))))
