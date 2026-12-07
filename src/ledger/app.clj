(ns ledger.app
  "Builds the Ring handler: routes + middleware. No server here, so tests can
  call the handler directly as a function."
  (:require [ledger.handlers :as h]
            [muuntaja.core :as muuntaja]
            [reitit.ring :as ring]
            [reitit.ring.middleware.exception :as exception]
            [reitit.ring.middleware.muuntaja :as rmm]
            [reitit.ring.middleware.parameters :as parameters]))

(defn wrap-datasource
  "Middleware is a function that takes a handler and returns a new handler.
  This one adds the datasource to every request (dependency injection without
  a container)."
  [handler ds]
  (fn [request]
    (handler (assoc request :ds ds))))

(def exception-middleware
  ;; Keep reitit's handlers for known errors (e.g. malformed JSON -> 400),
  ;; but never leak stack traces or class names on unexpected errors.
  (exception/create-exception-middleware
   (merge exception/default-handlers
          {;; Muuntaja throws ex-info with {:type :muuntaja/decode} on bad JSON.
           :muuntaja/decode
           (fn [_e _request]
             {:status 400 :body {:error "malformed_json"}})

           ::exception/default
           (fn [^Exception e _request]
             (.printStackTrace e)
             {:status 500 :body {:error "internal_error"}})})))

(defn make-handler [ds]
  (ring/ring-handler
   ;; Routes are data: a vector of [path route-data] pairs.
   (ring/router
    [["/health"               {:get  h/health}]
     ["/accounts"             {:post h/create-account}]
     ["/accounts/:id/balance" {:get  h/get-balance}]
     ["/accounts/:id/entries" {:get  h/list-entries}]
     ["/transfers"            {:post h/post-transfer}]]
    ;; :data applies to every route. Middleware runs top to bottom on the way
    ;; in and bottom to top on the way out (an onion, like Express/Koa).
    {:data {:muuntaja   muuntaja/instance
            :middleware [parameters/parameters-middleware
                         rmm/format-negotiate-middleware  ; pick JSON/EDN/...
                         rmm/format-response-middleware   ; encode :body maps
                         exception-middleware             ; errors -> responses
                         rmm/format-request-middleware    ; JSON -> :body-params
                         [wrap-datasource ds]]}})         ; [fn & args] form
   ;; Fallback for unmatched paths/methods. These bypass the route middleware,
   ;; so the body is already a JSON string.
   (ring/create-default-handler
    {:not-found          (constantly {:status 404
                                      :headers {"Content-Type" "application/json"}
                                      :body "{\"error\":\"not_found\"}"})
     :method-not-allowed (constantly {:status 405
                                      :headers {"Content-Type" "application/json"}
                                      :body "{\"error\":\"method_not_allowed\"}"})})))
