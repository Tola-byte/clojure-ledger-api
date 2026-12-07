(ns ledger.main
  "Entry point. Wires config, database and HTTP server together. This is the
  only place that knows about all the pieces."
  (:require [ledger.app :as app]
            [ledger.config :as config]
            [ledger.db :as db]
            [ring.adapter.jetty :as jetty])
  (:import (com.zaxxer.hikari HikariDataSource)
           (org.eclipse.jetty.server Server))
  ;; :gen-class lets this namespace act as a Java class with a main method.
  (:gen-class))

(defn start!
  "Starts everything and returns a 'system' map holding what must be stopped
  later. The running system is a value you can hold, inspect and pass around."
  [{:keys [port db-spec]}]
  (let [ds      (db/make-datasource db-spec)
        applied (db/migrate! ds)]
    (when (seq applied)
      (println "Applied migrations:" applied))
    {:ds     ds
     ;; :join? false returns immediately instead of blocking this thread,
     ;; which is what you want at the REPL.
     :server (jetty/run-jetty (app/make-handler ds) {:port port :join? false})}))

(defn stop! [{:keys [^Server server ^HikariDataSource ds]}]
  (when server (.stop server))
  (when ds (.close ds)))

;; -main is what `clojure -M -m ledger.main [args]` calls, like
;; `public static void main(String[] args)`. `& args` collects varargs.
(defn -main [& args]
  (if (= "migrate" (first args))
    ;; with-open closes the pool at the end, like Java try-with-resources.
    (with-open [ds (db/make-datasource (config/db-spec))]
      (println "Applied migrations:" (db/migrate! ds)))
    (let [port   (config/http-port)
          system (start! {:port port :db-spec (config/db-spec)})]
      (.addShutdownHook (Runtime/getRuntime) (Thread. #(stop! system)))
      (println (str "Ledger API listening on http://localhost:" port)))))
