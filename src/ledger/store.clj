(ns ledger.store
  "All SQL lives here. Each function takes a datasource or connection (`db`)
  as its first argument: no globals, so tests can pass a test database."
  (:require [honey.sql :as sql]
            [ledger.domain :as domain]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

;; By default next.jdbc returns rows like {:accounts/id 1}. This builder
;; gives plain {:id 1} keys instead, which serialise straight to JSON.
(def ^:private opts {:builder-fn rs/as-unqualified-lower-maps})

;; Two styles of SQL appear below on purpose:
;;   plain SQL:  ["SELECT ... WHERE id = ?" id]   a vector: query + params
;;   HoneySQL:   (sql/format {:select [:id] ...}) a map turned into that vector
;; Both produce the same thing next.jdbc expects, a vector of SQL and params,
;; always sent as a PreparedStatement (no string concatenation, no injection).

(defn ping [db]
  (= 1 (:ok (jdbc/execute-one! db ["SELECT 1 AS ok"] opts))))

(defn create-account! [db {:keys [name]}]
  (jdbc/execute-one! db ["INSERT INTO accounts (name) VALUES (?)
                          RETURNING id, name, created_at" name]
                     opts))

(defn find-account [db id]
  (jdbc/execute-one! db ["SELECT id, name, created_at FROM accounts WHERE id = ?" id]
                     opts))

(defn existing-account-ids
  "Which of `ids` exist? HoneySQL example: the query is a map, so it can be
  built and changed with normal Clojure functions before formatting."
  [db ids]
  (->> (jdbc/execute! db (sql/format {:select [:id]
                                      :from   [:accounts]
                                      :where  [:in :id ids]})
                      opts)
       (mapv :id)))

(defn account-balance
  "Derived, never stored: the sum of the account's entries."
  [db account-id]
  (:balance
   (jdbc/execute-one! db ["SELECT COALESCE(SUM(CASE WHEN direction = 'credit'
                                                    THEN amount ELSE -amount END), 0)::bigint
                                  AS balance
                           FROM entries
                           WHERE account_id = ?" account-id]
                      opts)))

(defn entries-for-account [db account-id]
  (jdbc/execute! db ["SELECT id, transfer_id, account_id, direction, amount, created_at
                      FROM entries
                      WHERE account_id = ?
                      ORDER BY id" account-id]
                 opts))

(defn- entries-for-transfer [db transfer-id]
  (jdbc/execute! db ["SELECT id, account_id, direction, amount
                      FROM entries WHERE transfer_id = ? ORDER BY id" transfer-id]
                 opts))

(defn- find-transfer-by-key [db idempotency-key]
  ;; when-let: like if-let with no else branch (returns nil instead).
  (when-let [t (jdbc/execute-one! db ["SELECT id, idempotency_key, description, created_at
                                       FROM transfers WHERE idempotency_key = ?"
                                      idempotency-key]
                                  opts)]
    ;; assoc returns a NEW map with one more key. The original is untouched:
    ;; all Clojure collections are immutable.
    (assoc t :entries (entries-for-transfer db (:id t)))))

(defn- insert-transfer!
  "Returns the new row, or nil if the idempotency key already exists.
  ON CONFLICT DO NOTHING lets the unique index decide, race-free: if two
  requests with the same key arrive together, the second INSERT waits for
  the first to commit and then inserts nothing."
  [tx {:keys [description]} idempotency-key]
  (jdbc/execute-one! tx ["INSERT INTO transfers (idempotency_key, description)
                          VALUES (?, ?)
                          ON CONFLICT (idempotency_key) DO NOTHING
                          RETURNING id, idempotency_key, description, created_at"
                         idempotency-key description]
                     opts))

(defn- insert-entries! [tx transfer-id entries]
  ;; HoneySQL multi-row insert. `for` here is a list comprehension (like
  ;; entries.map(e => ...)), not a loop with side effects.
  (jdbc/execute! tx (sql/format
                     {:insert-into :entries
                      :values      (for [{:keys [account_id direction amount]} entries]
                                     {:transfer_id transfer-id
                                      :account_id  account_id
                                      :direction   direction
                                      :amount      amount})
                      :returning   [:id :account_id :direction :amount]})
                 opts))

(defn post-transfer!
  "Writes a transfer and its entries atomically. Returns a map describing the
  outcome rather than throwing, so the HTTP layer decides on status codes:
    {:outcome :created          :transfer {...}}
    {:outcome :replayed         :transfer {...}}  ; idempotency key seen before
    {:outcome :unknown-accounts :account-ids [..]}"
  [ds transfer idempotency-key]
  (jdbc/with-transaction [tx ds]
    ;; Everything below uses `tx`, so it is one database transaction: either
    ;; the transfer row and all its entries are committed, or none are.
    (let [ids     (map :account_id (:entries transfer))
          missing (domain/missing-account-ids ids (existing-account-ids tx ids))]
      (if (seq missing)                 ; (seq coll) is the idiomatic "not empty?"
        {:outcome :unknown-accounts :account-ids missing}
        (if-let [t (insert-transfer! tx transfer idempotency-key)]
          {:outcome  :created
           :transfer (assoc t :entries (insert-entries! tx (:id t) (:entries transfer)))}
          {:outcome  :replayed
           :transfer (find-transfer-by-key tx idempotency-key)})))))
