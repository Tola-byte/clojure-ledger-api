(ns ledger.db
  "Connection pool and a tiny SQL-file migration runner."
  ;; :require is like `import * as jdbc from 'next.jdbc'`; :as gives an alias.
  ;; :import pulls in Java classes.
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.connection :as connection])
  (:import (com.zaxxer.hikari HikariDataSource)
           (java.io File)))

(defn make-datasource
  "A HikariCP connection pool. It implements javax.sql.DataSource, which is
  all next.jdbc needs. Close it with .close when done."
  ^HikariDataSource [db-spec]          ; ^Type is a type hint (avoids reflection)
  (connection/->pool HikariDataSource db-spec))

(defn- migration-files
  "SQL files in resources/migrations, sorted by name (001_, 002_, ...).
  Note: listing a classpath directory like this works when running from
  source, not from inside a packaged jar. Fine for this project."
  []
  ;; `->>` is the thread-last macro. It passes each result as the LAST
  ;; argument of the next form. This reads top to bottom like a pipeline:
  ;;   sortBy(filter(listFiles(file(resource("migrations")))))
  ;; becomes the steps below. (`->`, thread-first, inserts as the FIRST arg.)
  (->> (io/resource "migrations")
       (io/file)
       (.listFiles)                     ; Java method call: (.method obj)
       (filter #(str/ends-with? (.getName ^File %) ".sql"))  ; #(...) = x => ...
       (sort-by #(.getName ^File %))))

(defn migrate!
  "Applies every migration not yet recorded in schema_migrations, each in its
  own transaction. Returns the names applied. The `!` suffix is a naming
  convention for functions with side effects."
  [ds]
  (jdbc/execute! ds ["CREATE TABLE IF NOT EXISTS schema_migrations (
                        version    TEXT PRIMARY KEY,
                        applied_at TIMESTAMPTZ NOT NULL DEFAULT now())"])
  ;; `let` binds local names, like `const` in TS. Bindings are immutable.
  (let [applied (->> (jdbc/execute! ds ["SELECT version FROM schema_migrations"])
                     ;; Rows come back as maps with namespaced keys,
                     ;; e.g. {:schema_migrations/version "001_..."}.
                     (map :schema_migrations/version)
                     (set))
        pending (remove #(contains? applied (.getName ^File %)) (migration-files))]
    ;; `doseq` is a for-each loop, run only for side effects.
    (doseq [^File f pending]
      ;; with-transaction: BEGIN, run the body, COMMIT; ROLLBACK if anything
      ;; throws. `tx` is the connection to use inside. Like a
      ;; try { begin; ...; commit } catch { rollback } block in Java.
      (jdbc/with-transaction [tx ds]
        (jdbc/execute! tx [(slurp f)])          ; slurp = read whole file
        (jdbc/execute! tx ["INSERT INTO schema_migrations (version) VALUES (?)"
                           (.getName f)])))
    ;; `mapv` is map that returns a vector (eager), handy as a return value.
    (mapv #(.getName ^File %) pending)))
