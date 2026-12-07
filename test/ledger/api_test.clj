(ns ledger.api-test
  "End-to-end tests through the real Ring handler and a real PostgreSQL
  database (ledger_test, created by docker-compose). No HTTP server is
  started: the handler is just a function, so we call it with request maps."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [ledger.app :as app]
            [ledger.config :as config]
            [ledger.db :as db]
            [muuntaja.core :as muuntaja]
            [next.jdbc :as jdbc]
            [ring.mock.request :as mock]))

;; `^:dynamic` vars can be temporarily rebound; the fixture sets them for the
;; duration of the test run.
(def ^:dynamic *ds* nil)
(def ^:dynamic *handler* nil)

(defn- with-database
  "Once per test run: open a pool on the test database and migrate it."
  [run-tests]
  (with-open [ds (db/make-datasource
                  (config/db-spec {:dbname (or (System/getenv "TEST_DB_NAME")
                                               "ledger_test")}))]
    (db/migrate! ds)
    (binding [*ds* ds
              *handler* (app/make-handler ds)]
      (run-tests))))

(defn- with-clean-tables
  "Before each test: empty the tables so tests cannot affect each other."
  [run-test]
  (jdbc/execute! *ds* ["TRUNCATE entries, transfers, accounts RESTART IDENTITY CASCADE"])
  (run-test))

(use-fixtures :once with-database)
(use-fixtures :each with-clean-tables)

;; Helpers --------------------------------------------------------------------

(defn- call
  "Sends a request through the handler; returns the response with :body
  decoded from JSON back into a Clojure map."
  ([method path] (call method path nil nil))
  ([method path body] (call method path body nil))
  ([method path body headers]
   (let [request  (cond-> (mock/request method path)
                    body (mock/json-body body)
                    ;; reduce-kv folds over a map's key/value pairs.
                    headers (as-> r (reduce-kv mock/header r headers)))
         response (*handler* request)]
     (update response :body #(muuntaja/decode "application/json" %)))))

(defn- create-account! [name]
  (:body (call :post "/accounts" {:name name})))

(defn- transfer-body [from to amount]
  {:description "test transfer"
   :entries [{:account_id from :direction "debit" :amount amount}
             {:account_id to :direction "credit" :amount amount}]})

(defn- balance-of [id]
  (get-in (call :get (str "/accounts/" id "/balance")) [:body :balance]))

;; Tests ----------------------------------------------------------------------

(deftest health-check
  (let [{:keys [status body]} (call :get "/health")]
    (is (= 200 status))
    (is (= {:status "ok" :database "up"} body))))

(deftest create-account-validation
  (is (= 201 (:status (call :post "/accounts" {:name "Wallet"}))))
  (is (= 400 (:status (call :post "/accounts" {:name ""}))))
  (is (= 400 (:status (call :post "/accounts" {})))))

(deftest transfer-moves-money-and-balances-are-derived
  (let [alice (:id (create-account! "Alice"))
        bob   (:id (create-account! "Bob"))
        resp  (call :post "/transfers" (transfer-body alice bob 2500))]
    (is (= 201 (:status resp)))
    (is (= 2 (count (get-in resp [:body :entries]))))
    (is (= -2500 (balance-of alice)))
    (is (= 2500 (balance-of bob)))
    (testing "entries are listed per account"
      (let [entries (get-in (call :get (str "/accounts/" bob "/entries")) [:body :entries])]
        (is (= [{:direction "credit" :amount 2500}]
               (map #(select-keys % [:direction :amount]) entries)))))))

(deftest rejected-transfers-write-nothing
  (let [alice (:id (create-account! "Alice"))
        bob   (:id (create-account! "Bob"))]
    (testing "unbalanced"
      (let [resp (call :post "/transfers"
                       {:entries [{:account_id alice :direction "debit" :amount 100}
                                  {:account_id bob :direction "credit" :amount 90}]})]
        (is (= 422 (:status resp)))
        (is (= "unbalanced" (get-in resp [:body :error])))))
    (testing "unknown account"
      (let [resp (call :post "/transfers" (transfer-body alice 999 100))]
        (is (= 422 (:status resp)))
        (is (= [999] (get-in resp [:body :account_ids])))))
    (testing "malformed body"
      (is (= 400 (:status (call :post "/transfers" {:entries "nope"})))))
    (testing "body that is not JSON at all"
      (let [resp (*handler* (-> (mock/request :post "/transfers" "{not json")
                                (mock/content-type "application/json")))]
        (is (= 400 (:status resp)))
        (is (= {:error "malformed_json"}
               (muuntaja/decode "application/json" (:body resp))))))
    (is (= 0 (balance-of alice)))
    (is (= 0 (:count (jdbc/execute-one! *ds* ["SELECT count(*) AS count FROM entries"]))))))

(deftest unknown-account-is-404
  (is (= 404 (:status (call :get "/accounts/12345/balance"))))
  (is (= 404 (:status (call :get "/accounts/not-a-number/entries")))))

(deftest idempotency-key-prevents-double-posting
  (let [alice (:id (create-account! "Alice"))
        bob   (:id (create-account! "Bob"))
        body  (transfer-body alice bob 1000)
        first-resp  (call :post "/transfers" body {"Idempotency-Key" "abc-123"})
        second-resp (call :post "/transfers" body {"Idempotency-Key" "abc-123"})]
    (is (= 201 (:status first-resp) (:status second-resp)))
    (is (= (:body first-resp) (:body second-resp)) "the original result is returned")
    (is (= "true" (get-in second-resp [:headers "Idempotent-Replayed"])))
    (is (= 1000 (balance-of bob)) "money moved only once")

    (testing "same key with a different body is rejected"
      (let [resp (call :post "/transfers" (transfer-body alice bob 7)
                       {"Idempotency-Key" "abc-123"})]
        (is (= 422 (:status resp)))
        (is (= "idempotency_key_reused" (get-in resp [:body :error])))))))

(deftest concurrent-retries-post-once
  (let [alice (:id (create-account! "Alice"))
        bob   (:id (create-account! "Bob"))
        body  (transfer-body alice bob 300)
        ;; `future` runs the body on another thread; @ (deref) waits for it.
        ;; Ten simultaneous requests with the same key, like a client retry storm.
        results (->> (range 10)
                     (mapv (fn [_] (future (call :post "/transfers" body
                                                 {"Idempotency-Key" "retry-storm"}))))
                     (mapv deref))]
    (is (every? #(= 201 (:status %)) results))
    (is (= 1 (count (distinct (map #(get-in % [:body :id]) results)))))
    (is (= 300 (balance-of bob)))))
