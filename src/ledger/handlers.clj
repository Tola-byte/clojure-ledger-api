(ns ledger.handlers
  "Ring handlers. A Ring handler is just a function: request map in,
  response map out. Compare Express `(req, res) => ...`, except nothing is
  mutated: you RETURN {:status 200 :headers {...} :body ...}.

  The request map already has:
    :ds           the datasource (added by middleware in ledger.app)
    :body-params  parsed JSON body with keyword keys (added by Muuntaja)
    :path-params  e.g. {:id \"42\"} (added by reitit)
    :headers      header names are lower-cased by Ring"
  (:require [ledger.domain :as domain]
            [ledger.store :as store]))

(defn- respond [status body]
  {:status status :body body})   ; Muuntaja turns :body maps into JSON

(defn health [{:keys [ds]}]
  (if (try (store/ping ds) (catch Exception _ false))
    (respond 200 {:status "ok" :database "up"})
    (respond 503 {:status "degraded" :database "down"})))

(defn create-account [{:keys [ds body-params]}]
  (if-let [errors (domain/explain domain/NewAccount body-params)]
    (respond 400 {:error "invalid_request" :details errors})
    (respond 201 (store/create-account! ds body-params))))

(defn- with-account
  "Looks up the account in the path, or returns 404. Takes a function `f`
  to call with the account: a small higher-order helper instead of a class."
  [{:keys [ds path-params]} f]
  ;; Nested destructuring would also work; kept simple here.
  (let [id      (parse-long (:id path-params))      ; nil for "abc"
        account (when id (store/find-account ds id))]
    (if account
      (f account)
      (respond 404 {:error "account_not_found"}))))

(defn get-balance [{:keys [ds] :as request}]   ; :as keeps the whole map too
  (with-account request
    (fn [{:keys [id name]}]
      (respond 200 {:account_id id
                    :name       name
                    :balance    (store/account-balance ds id)}))))

(defn list-entries [{:keys [ds] :as request}]
  (with-account request
    (fn [{:keys [id]}]
      (respond 200 {:account_id id
                    :entries    (store/entries-for-account ds id)}))))

(defn- idempotency-key-problem [k]
  (when (and k (not (<= 1 (count k) 255)))
    {:error "invalid_idempotency_key" :message "must be 1 to 255 characters"}))

(defn post-transfer [{:keys [ds body-params headers]}]
  (let [idem-key (get headers "idempotency-key")]
    ;; `or` returns the first truthy value: whichever problem is found first.
    (if-let [problem (or (idempotency-key-problem idem-key)
                         (domain/transfer-problem body-params))]
      (respond (if (#{"unbalanced" "single_account"} (:error problem)) 422 400)
               problem)
      ;; Destructure the outcome map returned by the store.
      (let [{:keys [outcome transfer account-ids]}
            (store/post-transfer! ds body-params idem-key)]
        ;; `case` is a switch on constant values.
        (case outcome
          :created
          (respond 201 transfer)

          :replayed
          (if (domain/same-request? transfer body-params)
            ;; Same status and body as the first time, plus a marker header.
            (-> (respond 201 transfer)
                (assoc-in [:headers "Idempotent-Replayed"] "true"))
            (respond 422 {:error   "idempotency_key_reused"
                          :message "this key was already used with a different request"}))

          :unknown-accounts
          (respond 422 {:error "unknown_accounts" :account_ids account-ids}))))))
