;; Every file starts with `ns`: it names the namespace (like a Java package +
;; class, or a TS module) and lists what it imports.
(ns ledger.config)

;; `defn-` defines a private function (not visible outside this namespace).
;; Arguments go in a vector: [k default]. The last expression is the return
;; value; there is no `return` keyword.
(defn- env
  [k default]
  (or (System/getenv k) default))   ; Java interop: Class/staticMethod

(defn db-spec
  "Connection settings as a plain map. Defaults match docker-compose.yml.
  Optional `overrides` map wins over the defaults (used by tests)."
  ;; Multi-arity function: one name, two argument lists. Like overloading in
  ;; Java. The 0-arg version just calls the 1-arg version with an empty map.
  ([] (db-spec {}))
  ([overrides]
   ;; `merge` combines maps, later maps win: like {...defaults, ...overrides}
   ;; in TypeScript.
   (merge {:dbtype   "postgresql"
           :host     (env "DB_HOST" "localhost")
           :port     (parse-long (env "DB_PORT" "5433"))
           :dbname   (env "DB_NAME" "ledger")
           :username (env "DB_USER" "ledger")
           :password (env "DB_PASSWORD" "ledger")}
          overrides)))

(defn http-port []
  (parse-long (env "PORT" "3000")))
