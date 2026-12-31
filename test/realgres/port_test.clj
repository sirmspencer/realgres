(ns realgres.port-test
  (:require [clojure.test :refer [deftest is testing]]
            [next.jdbc :as jdbc])
  (:import (io.github.sirmspencer.realgres Server)
           (java.net InetAddress ServerSocket)))

(defn- free-port []
  (with-open [socket (ServerSocket. 0)] (.getLocalPort socket)))

(deftest database-on-a-requested-port
  (let [port (free-port)]
    (with-open [db (Server/database [] (int port))]
      (testing "the server reports the requested port"
        (is (= port (.port db))))
      (testing "the server takes connections on it"
        (let [ds (jdbc/get-datasource {:jdbcUrl (str "jdbc:postgresql://localhost:" port "/test?user=postgres")})]
          (is (= 1 (:one (jdbc/execute-one! ds ["select 1 as one"]))))))))
  (testing "0 still picks a free port"
    (with-open [db (Server/database [] (int 0))]
      (is (pos? (.port db))))))

(deftest port-in-use-fails-at-once
  (with-open [holder (ServerSocket. 0 1 (InetAddress/getLoopbackAddress))]
    (let [port (.getLocalPort holder)
          start (System/nanoTime)
          error (try (Server/launch [] (int port)) nil (catch IllegalStateException e e))]
      (is (some? error))
      (is (= (str "port " port " is in use") (some-> error .getMessage)))
      (testing "without waiting for postgres to give up"
        (is (< (/ (- (System/nanoTime) start) 1e9) 10))))))

(deftest port-out-of-range
  (is (thrown? IllegalArgumentException (Server/launch [] (int -1))))
  (is (thrown? IllegalArgumentException (Server/launch [] (int 65536)))))
