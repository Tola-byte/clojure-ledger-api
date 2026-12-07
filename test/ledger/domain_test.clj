(ns ledger.domain-test
  "Pure function tests: no database, no HTTP, just data in and data out."
  (:require [clojure.test :refer [deftest is testing]]
            [ledger.domain :as domain]))

(defn- entry [account-id direction amount]
  {:account_id account-id :direction direction :amount amount})

(deftest balance-test
  (is (= 0 (domain/balance [])))
  (is (= 150 (domain/balance [(entry 1 "credit" 200) (entry 1 "debit" 50)])))
  (is (domain/balanced? [(entry 1 "debit" 500) (entry 2 "credit" 500)]))
  (is (not (domain/balanced? [(entry 1 "debit" 500) (entry 2 "credit" 400)]))))

(deftest transfer-problem-test
  (testing "a valid two-leg transfer has no problem"
    (is (nil? (domain/transfer-problem
               {:entries [(entry 1 "debit" 500) (entry 2 "credit" 500)]}))))

  (testing "multi-leg transfers are fine if they balance"
    (is (nil? (domain/transfer-problem
               {:entries [(entry 1 "debit" 500)
                          (entry 2 "credit" 300)
                          (entry 3 "credit" 200)]}))))

  (testing "shape errors come back as humanized details"
    (let [problem (domain/transfer-problem {:entries [(entry 1 "debit" 0)]})]
      (is (= "invalid_request" (:error problem)))
      (is (contains? (:details problem) :entries))))

  (testing "unbalanced"
    (is (= "unbalanced"
           (:error (domain/transfer-problem
                    {:entries [(entry 1 "debit" 500) (entry 2 "credit" 499)]})))))

  (testing "both legs on the same account"
    (is (= "single_account"
           (:error (domain/transfer-problem
                    {:entries [(entry 1 "debit" 500) (entry 1 "credit" 500)]}))))))

(deftest missing-account-ids-test
  (is (= [] (domain/missing-account-ids [1 2] [1 2])))
  (is (= [3 9] (domain/missing-account-ids [9 1 3 3] [1 2]))))

(deftest same-request-test
  (let [stored {:description "rent"
                :entries [(assoc (entry 1 "debit" 500) :id 10)
                          (assoc (entry 2 "credit" 500) :id 11)]}]
    (testing "entry order and extra db columns do not matter"
      (is (domain/same-request? stored {:description "rent"
                                         :entries [(entry 2 "credit" 500)
                                                   (entry 1 "debit" 500)]})))
    (testing "a different amount is a different request"
      (is (not (domain/same-request? stored {:description "rent"
                                              :entries [(entry 1 "debit" 600)
                                                        (entry 2 "credit" 600)]}))))))
