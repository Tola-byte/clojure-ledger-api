(ns user
  "Loaded automatically when you start a REPL with `clojure -M:dev`.

  The REPL workflow: instead of edit -> restart -> curl, you keep one JVM
  running and evaluate code into it. Typical loop:
    (start)                 ; server on :3000 against the docker database
    ;; edit a file, then reload it and restart the server:
    (restart)
    ;; or poke at pieces directly:
    (ledger.store/account-balance (:ds @system) 1)
    (ledger.domain/balanced? [{:direction \"debit\" :amount 5}
                              {:direction \"credit\" :amount 5}])"
  (:require [ledger.config :as config]
            [ledger.main :as main]))

;; An atom is a thread-safe mutable reference to an immutable value: the one
;; controlled place where state changes. `defonce` keeps it across reloads.
(defonce system (atom nil))

(defn start []
  (reset! system (main/start! {:port (config/http-port) :db-spec (config/db-spec)}))
  :started)

(defn stop []
  (some-> @system main/stop!)            ; @system reads the atom's value
  (reset! system nil)
  :stopped)

(defn restart []
  (stop)
  ;; Re-read the source files so edits take effect, then start again.
  (require 'ledger.domain 'ledger.store 'ledger.handlers 'ledger.app :reload)
  (start))
