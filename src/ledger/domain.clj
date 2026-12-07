(ns ledger.domain
  "Pure business rules. Nothing here touches the database or HTTP, so every
  function can be tested with plain data and no setup."
  (:require [malli.core :as m]
            [malli.error :as me]))

;; ---------------------------------------------------------------------------
;; Schemas. In Malli a schema is just data (vectors and keywords), similar to
;; a Zod schema in TS or a Bean Validation annotated class in Java, except you
;; can build, store and inspect it like any other value.

(def NewAccount
  [:map
   [:name [:string {:min 1 :max 200}]]])

(def Entry
  [:map
   [:account_id [:int {:min 1}]]
   [:direction  [:enum "debit" "credit"]]
   ;; Integer minor units (kobo/cents). Upper bound keeps sums far from overflow.
   [:amount     [:int {:min 1 :max 1000000000000}]]])

(def NewTransfer
  [:map
   [:description {:optional true} [:string {:max 500}]]
   [:entries [:sequential {:min 2} Entry]]])

(defn explain
  "nil when `data` matches `schema`, otherwise human-readable errors such as
  {:entries [{:amount [\"should be at least 1\"]}]}."
  [schema data]
  ;; `some->` threads like `->` but stops at the first nil, like `?.` in TS.
  (some-> (m/explain schema data) (me/humanize)))

;; ---------------------------------------------------------------------------
;; Ledger arithmetic.

(defn signed-amount
  "Credits add, debits subtract (balance seen from the account holder's side)."
  ;; Destructuring: pull keys out of the map argument by name. Equivalent to
  ;; TS `function signedAmount({ direction, amount }) { ... }`.
  [{:keys [direction amount]}]
  (if (= direction "credit") amount (- amount)))

(defn balance
  "Net effect of a collection of entries. An account's balance is the balance
  of all its entries; a transfer is valid only if its entries net to zero."
  [entries]
  (->> entries
       (map signed-amount)
       (reduce + 0)))

(defn balanced? [entries]                ; `?` suffix: returns a boolean
  (zero? (balance entries)))

(defn transfer-problem
  "Validates a transfer request body. Returns nil if it is acceptable,
  otherwise an error map. Shape errors first, then business rules."
  [body]
  ;; if-let: bind `errors`, and take the first branch only if it is truthy
  ;; (anything except nil and false).
  (if-let [errors (explain NewTransfer body)]
    {:error "invalid_request" :details errors}
    ;; `cond` is an if/else-if chain. The first true test wins.
    (cond
      (not (balanced? (:entries body)))
      {:error   "unbalanced"
       :message "total debits must equal total credits"}

      (< (count (distinct (map :account_id (:entries body)))) 2)
      {:error   "single_account"
       :message "a transfer must move money between at least two accounts"}

      :else nil)))

(defn missing-account-ids
  "Ids referenced by the request that do not exist, sorted. Pure: the caller
  fetches `existing-ids` from the database and passes them in."
  [requested-ids existing-ids]
  ;; A set is also a function: (#{1 2} 1) => 1, (#{1 2} 3) => nil.
  ;; So (remove existing requested) keeps ids that are NOT in the set.
  (->> requested-ids
       (distinct)
       (remove (set existing-ids))
       (sort)
       (vec)))

(defn- normalize-entries [entries]
  (->> entries
       (map #(select-keys % [:account_id :direction :amount]))
       (sort-by (juxt :account_id :direction :amount))))

(defn same-request?
  "Was `body` the same request that produced `stored-transfer`? Used when an
  idempotency key is replayed: same key + same body => return the original;
  same key + different body => client bug, reject."
  [stored-transfer body]
  (and (= (normalize-entries (:entries stored-transfer))
          (normalize-entries (:entries body)))
       (= (:description stored-transfer) (:description body))))
