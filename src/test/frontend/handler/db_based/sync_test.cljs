(ns frontend.handler.db-based.sync-test
  (:require [cljs.test :refer [deftest is async]]
            [clojure.string :as string]
            [frontend.config :as config]
            [frontend.db.persist :as db-persist]
            [frontend.db.subs :as db-subs]
            [frontend.handler.db-based.sync :as db-sync]
            [frontend.persist-db :as persist-db]
            [frontend.handler.repo :as repo-handler]
            [frontend.handler.user :as user-handler]
            [frontend.state :as state]
            [frontend.util :as util]
            [promesa.core :as p]))

(defn- finish-async-test!
  [done]
  (js/setTimeout done 0))

(deftest coerce-http-request-does-not-add-client-revision-to-member-request-test
  (is (= {:email "user@example.com"}
         (#'db-sync/coerce-http-request :graph-members/create
                                        {:email "user@example.com"}))))

(deftest remote-graph-list-is-isolated-across-account-switch-test
  (async done
    (let [previous-state (state/get-state)
          response (p/deferred)
          requested (p/deferred)
          graph {:graph-id "graph-id" :graph-name "Sample" :role "manager"}
          local-repo {:url "logseq_db_Local" :root "Local"}]
      (state/set-auth-id-token "account-a")
      (-> (p/with-redefs [db-sync/http-base (constantly "https://sync.example.com")
                          user-handler/<ensure-id&access-token! #(p/resolved nil)
                          repo-handler/get-repos #(p/resolved [local-repo])
                          db-sync/fetch-json
                          (fn [& _]
                            (p/resolve! requested nil)
                            response)]
            (let [request (db-sync/<get-remote-graphs)]
              (p/let [_ requested]
                (state/set-state! :rtc/graphs [{:url "logseq_db_Sample"}])
                (state/set-repos! [local-repo {:url "logseq_db_Sample" :remote? true}])
                (state/set-auth-id-token nil)
                (state/set-auth-id-token "account-b")
                (is (empty? (state/get-rtc-graphs)))
                (is (= [local-repo] (state/get-repos)))
                (p/resolve! response {:graphs [graph]})
                (p/let [_ request]
                  (is (empty? (state/get-rtc-graphs)))
                  (is (= [local-repo] (state/get-repos)))))))
          (p/catch (fn [error] (is false (str error))))
          (p/finally (fn []
                       (state/replace-state! previous-state)
                       (finish-async-test! done)))))))

(deftest remove-member-request-test
  (async done
         (let [called (atom nil)]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               db-sync/fetch-json (fn [url opts _]
                                                    (reset! called {:url url :opts opts})
                                                    (p/resolved {:ok true}))
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))]
                 (p/let [_ (db-sync/<rtc-remove-member! "graph-1" "user-2")
                         {:keys [url opts]} @called]
                   (is (= "http://base/graphs/graph-1/members/user-2" url))
                   (is (= "DELETE" (:method opts)))
                   (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))))))

(deftest leave-graph-uses-current-user-test
  (async done
         (let [called (atom nil)]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               db-sync/fetch-json (fn [url opts _]
                                                    (reset! called {:url url :opts opts})
                                                    (p/resolved {:ok true}))
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               user-handler/user-uuid (fn [] "user-1")]
                 (p/let [_ (db-sync/<rtc-leave-graph! "graph-1")
                         {:keys [url opts]} @called]
                   (is (= "http://base/graphs/graph-1/members/user-1" url))
                   (is (= "DELETE" (:method opts)))
                   (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))))))

(deftest leave-graph-missing-user-test
  (async done
         (-> (p/with-redefs [user-handler/user-uuid (fn [] nil)]
               (db-sync/<rtc-leave-graph! "graph-1"))
             (p/then (fn [_]
                       (is false "expected rejection")
                       (finish-async-test! done)))
             (p/catch (fn [e]
                        (is (= :db-sync/invalid-member (:type (ex-data e))))
                        (finish-async-test! done))))))

(deftest rtc-get-users-info-uses-cached-members-test
  (async done
         (let [state-prev (state/get-state)
               fetch-calls (atom 0)]
           (state/replace-state! (assoc state-prev :rtc/users-info {}))
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               db-sync/<get-rtc-graph-uuid
                               (fn [repo]
                                 (is (= "repo-1" repo))
                                 (p/resolved "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"))
                               state/get-current-repo (fn [] "repo-1")
                               db-sync/fetch-json (fn [url opts _]
                                                    (swap! fetch-calls inc)
                                                    (is (= "http://base/graphs/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa/members" url))
                                                    (is (= "GET" (:method opts)))
                                                   (p/resolved {:members [{:user-id "user-1"
                                                                           :role "member"
                                                                           :email "user@example.com"
                                                                           :username "User"}]}))
                               user-handler/<ensure-id&access-token! (fn []
                                                                       (p/resolved true))]
                 (p/let [first-result (db-sync/<rtc-get-users-info)
                         second-result (db-sync/<rtc-get-users-info)
                         refreshed-result (db-sync/<rtc-get-users-info true)]
                   (is (= 2 @fetch-calls))
                   (is (= first-result second-result))
                   (is (= first-result refreshed-result))
                   (is (= {"repo-1" first-result} (state/get-state :rtc/users-info)))))
               (p/catch (fn [e]
                          (is false (str e))))
               (p/finally (fn []
                            (state/replace-state! state-prev)
                            (finish-async-test! done)))))))

(deftest rtc-create-graph-persists-disabled-e2ee-flag-test
  (async done
         (let [worker-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved {:graph-id "graph-1"
                                                                      :graph-e2ee? false}))]
                 (db-sync/<rtc-create-graph! "logseq_db_demo" false))
               (p/then (fn [result]
                         (is (= {:graph-id "graph-1"
                                 :graph-e2ee? false}
                                result))
                         (is (= [[:thread-api/db-sync-create-remote-graph
                                  "logseq_db_demo"
                                  false
                                  true]]
                                @worker-calls))
                         (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))))))

(deftest rtc-create-graph-defaults-e2ee-enabled-test
  (async done
         (let [worker-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved {:graph-id "graph-2"
                                                                      :graph-e2ee? true}))]
                 (db-sync/<rtc-create-graph! "logseq_db_demo"))
               (p/then (fn [result]
                         (is (= {:graph-id "graph-2"
                                 :graph-e2ee? true}
                                result))
                         (is (= [[:thread-api/db-sync-create-remote-graph
                                  "logseq_db_demo"
                                  true
                                  true]]
                                @worker-calls))
                         (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))))))

(deftest rtc-worker-error-values-reject-test
  (async done
         (let [state-prev (state/get-state)
               worker-prev @state/*db-worker
               error (ex-info "invalid-e2ee-password"
                              {:code :db-sync/invalid-e2ee-password})
               continued-calls (atom [])
               capture (fn [promise]
                         (-> promise
                             (p/then (fn [result] [:resolved result]))
                             (p/catch (fn [reason] [:rejected reason]))))]
           (state/set-state! :rtc/uploading? false)
           (reset! state/*db-worker
                   (fn [op & _args]
                     (if (contains? #{:thread-api/db-sync-create-remote-graph
                                      :thread-api/db-sync-upload-graph}
                                    op)
                       (p/resolved error)
                       (p/resolved :ok))))
           (-> (p/with-redefs [user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               db-sync/<get-remote-graphs (fn []
                                                            (swap! continued-calls conj :refresh)
                                                            (p/resolved []))
                               db-sync/<rtc-start! (fn [& _]
                                                     (swap! continued-calls conj :start)
                                                     (p/resolved :ok))]
                 (p/all [(capture (db-sync/<rtc-create-graph! "logseq_db_demo" true))
                         (capture (db-sync/<rtc-upload-graph! "logseq_db_demo" true))]))
               (p/then (fn [results]
                         (is (= [:rejected :rejected] (mapv first results)))
                         (is (every? #(= :db-sync/invalid-e2ee-password
                                         (:code (ex-data (second %))))
                                     results))
                         (is (empty? @continued-calls))
                         (finish-async-test! done)))
               (p/catch (fn [failure]
                          (is false (str failure))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest rtc-upload-graph-creates-remote-graph-as-not-ready-test
  (async done
         (let [upload-calls (atom [])
               refresh-calls (atom 0)
               start-calls (atom [])
               state-prev (state/get-state)]
           (state/set-auth-id-token "id-token-1")
           (state/set-auth-access-token "access-token-1")
           (state/set-auth-refresh-token "refresh-token-1")
           (state/set-state! :auth/oauth-token-url "http://oauth/token")
           (state/set-state! :auth/oauth-client-id "client-1")
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! upload-calls conj args)
                                                         (p/resolved :ok))
                               db-sync/<get-remote-graphs (fn []
                                                            (swap! refresh-calls inc)
                                                            (p/resolved []))
                               db-sync/<rtc-start! (fn [repo & _]
                                                     (swap! start-calls conj repo)
                                                     (p/resolved :ok))]
                 (db-sync/<rtc-upload-graph! "logseq_db_demo" false))
               (p/then (fn [_]
                         (is (= [:thread-api/sync-app-state
                                  :thread-api/db-sync-upload-graph]
                                (mapv first @upload-calls)))
                         (is (= "refresh-token-1"
                                (:auth/refresh-token (second (first @upload-calls)))))
                         (is (= [:thread-api/db-sync-upload-graph "logseq_db_demo"]
                                (second @upload-calls)))
                         (is (= 1 @refresh-calls))
                         (is (= ["logseq_db_demo"] @start-calls))
                         (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (state/replace-state! state-prev)))))))

(deftest rtc-upload-graph-syncs-cleared-refresh-token-test
  (async done
         (let [worker-calls (atom [])
               state-prev (state/get-state)]
           (state/set-auth-refresh-token nil)
           (-> (p/with-redefs [user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved :ok))
                               db-sync/<get-remote-graphs (fn [] (p/resolved []))
                               db-sync/<rtc-start! (fn [& _] (p/resolved :ok))]
                 (db-sync/<rtc-upload-graph! "logseq_db_demo" false))
               (p/then (fn [_]
                         (let [payload (second (first @worker-calls))]
                           (is (contains? payload :auth/refresh-token))
                           (is (nil? (:auth/refresh-token payload))))
                         (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (state/replace-state! state-prev)))))))

(deftest rtc-download-graph-rejects-while-another-download-is-active-test
  (async done
         (let [state-prev (state/get-state)
               worker-calls (atom [])]
           (state/swap-state! assoc
                  :rtc/downloading-graph-uuid "graph-1"
                  :rtc/uploading? false)
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               util/electron? (fn [] false)
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved :ok))
                               state/pub-event! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "demo-graph" "graph-2" false))
               (p/then (fn [_]
                         (is false "expected rejection")
                         (state/replace-state! state-prev)
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is (= :db-sync/graph-operation-in-progress
                                 (:type (ex-data error))))
                          (is (empty? @worker-calls))
                          (state/replace-state! state-prev)
                          (finish-async-test! done)))))))

(deftest rtc-download-graph-rejects-while-upload-is-active-test
  (async done
         (let [state-prev (state/get-state)
               worker-calls (atom [])]
           (state/swap-state! assoc
                  :rtc/downloading-graph-uuid nil
                  :rtc/uploading? true)
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved :ok))
                               state/pub-event! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "demo-graph" "graph-1" false))
               (p/then (fn [_]
                         (is false "expected rejection")
                         (state/replace-state! state-prev)
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is (= :db-sync/graph-operation-in-progress
                                 (:type (ex-data error))))
                          (is (empty? @worker-calls))
                          (state/replace-state! state-prev)
                          (finish-async-test! done)))))))

(deftest rtc-upload-graph-rejects-while-download-is-active-test
  (async done
         (let [state-prev (state/get-state)
               upload-calls (atom [])
               refresh-calls (atom 0)
               start-calls (atom [])]
           (state/swap-state! assoc
                  :rtc/downloading-graph-uuid "graph-1"
                  :rtc/uploading? false)
           (-> (p/with-redefs [state/<invoke-db-worker (fn [& args]
                                                         (swap! upload-calls conj args)
                                                         (p/resolved :ok))
                               db-sync/<get-remote-graphs (fn []
                                                            (swap! refresh-calls inc)
                                                            (p/resolved []))
                               db-sync/<rtc-start! (fn [repo & _]
                                                     (swap! start-calls conj repo)
                                                     (p/resolved :ok))]
                 (db-sync/<rtc-upload-graph! "logseq_db_demo" false))
               (p/then (fn [_]
                         (is false "expected rejection")
                         (state/replace-state! state-prev)
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is (= :db-sync/graph-operation-in-progress
                                 (:type (ex-data error))))
                          (is (empty? @upload-calls))
                          (is (zero? @refresh-calls))
                          (is (empty? @start-calls))
                          (state/replace-state! state-prev)
                          (finish-async-test! done)))))))

(deftest rtc-create-graph-and-start-sync-does-not-upload-snapshot-test
  (async done
         (let [create-calls (atom [])
               refresh-calls (atom 0)
               start-calls (atom [])
               upload-calls (atom [])]
           (-> (p/with-redefs [db-sync/<rtc-create-graph! (fn [repo graph-e2ee? & [graph-ready-for-use?]]
                                                            (swap! create-calls conj [repo graph-e2ee? graph-ready-for-use?])
                                                            (p/resolved "graph-4"))
                               db-sync/<get-remote-graphs (fn []
                                                            (swap! refresh-calls inc)
                                                            (p/resolved []))
                               db-sync/<rtc-start! (fn [repo & _]
                                                     (swap! start-calls conj repo)
                                                     (p/resolved :ok))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! upload-calls conj args)
                                                         (p/resolved :ok))]
                 (db-sync/<rtc-create-graph-and-start-sync! "logseq_db_demo" true))
               (p/then (fn [_]
                         (is (= [["logseq_db_demo" true true]] @create-calls))
                         (is (= 1 @refresh-calls))
                         (is (= ["logseq_db_demo"] @start-calls))
                         (is (empty? @upload-calls))
                         (finish-async-test! done)))
               (p/catch (fn [e]
                          (is false (str e))
                          (finish-async-test! done)))))))

(deftest rtc-start-skips-while-graph-upload-is-active-test
  (async done
         (let [worker-prev @state/*db-worker
               state-prev (state/get-state)
               calls (atom [])]
           (reset! state/*db-worker :worker)
           (state/swap-state! assoc
                  :rtc/uploading? true
                  :rtc/loading-graphs? false)
           (-> (p/with-redefs [state/get-rtc-graphs (fn [] [{:url "demo-graph"}])
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! calls conj args)
                                                         (p/resolved :ok))]
                 (db-sync/<rtc-start! "demo-graph"))
               (p/then (fn [_]
                         (is (not-any? #(= :thread-api/db-sync-start (first %)) @calls))
                         (is (some #(= :thread-api/db-sync-stop (first %)) @calls))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest rtc-start-skips-when-remote-graph-is-not-ready-for-use-test
  (async done
         (let [worker-prev @state/*db-worker
               state-prev (state/get-state)
               calls (atom [])]
           (reset! state/*db-worker :worker)
           (state/swap-state! assoc
                  :rtc/uploading? false
                  :rtc/loading-graphs? false)
           (-> (p/with-redefs [state/get-rtc-graphs (fn [] [{:url "demo-graph"
                                                             :graph-ready-for-use? false}])
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! calls conj args)
                                                         (p/resolved :ok))]
                 (db-sync/<rtc-start! "demo-graph"))
               (p/then (fn [_]
                         (is (not-any? #(= :thread-api/db-sync-start (first %)) @calls))
                         (is (some #(= :thread-api/db-sync-stop (first %)) @calls))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest rtc-start-syncs-auth-state-before-db-sync-start-test
  (async done
         (let [worker-prev @state/*db-worker
               state-prev (state/get-state)
               calls (atom [])]
           (reset! state/*db-worker :worker)
           (state/replace-state! (assoc state-prev
                                      :git/current-repo "demo-graph"
                                      :auth/id-token "id-token"
                                      :auth/access-token "access-token"
                                      :auth/refresh-token "refresh-token"
                                      :user/info {:sub "user-1"}
                                      :config {:a 1}
                                      :rtc/uploading? false
                                      :rtc/loading-graphs? false))
           (-> (p/with-redefs [user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/get-rtc-graphs (fn [] [{:url "demo-graph"
                                                             :GraphUUID "11111111-1111-1111-1111-111111111111"
                                                             :graph-ready-for-use? true}])
                               state/<invoke-db-worker (fn [& args]
                                                         (if (= :thread-api/get-rtc-graph-uuid (first args))
                                                           (p/resolved #uuid "11111111-1111-1111-1111-111111111111")
                                                           (do
                                                             (swap! calls conj args)
                                                             (p/resolved :ok))))]
                 (db-sync/<rtc-start! "demo-graph"))
               (p/then (fn [_]
                         (is (= :thread-api/sync-app-state (ffirst @calls)))
                         (is (= (cond-> {:git/current-repo "demo-graph"
                                          :config {:a 1}
                                          :auth/id-token "id-token"
                                          :auth/access-token "access-token"
                                          :auth/refresh-token "refresh-token"
                                          :auth/oauth-token-url nil
                                          :user/info {:sub "user-1"}}
                                   (seq config/OAUTH-DOMAIN)
                                   (assoc :auth/oauth-domain config/OAUTH-DOMAIN)

                                   (seq config/COGNITO-CLIENT-ID)
                                   (assoc :auth/oauth-client-id config/COGNITO-CLIENT-ID))
                                (second (first @calls))))
                         (is (= [:thread-api/db-sync-start "demo-graph"]
                                (second @calls)))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))


;; HYPHA-PATCH-027: the remote list matches a graph by name. Only the graph
;; id in the local db says whether it is the same graph.
(defn- <rtc-start-calls
  "Calls `<rtc-start!` for a local graph whose db holds `local-graph-uuid`,
  with one remote graph of the same name. Resolves to the worker calls."
  [local-graph-uuid]
  (let [worker-prev @state/*db-worker
        state-prev (state/get-state)
        calls (atom [])]
    (reset! state/*db-worker :worker)
    (state/swap-state! assoc
                       :rtc/uploading? false
                       :rtc/loading-graphs? false)
    (-> (p/with-redefs [user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                        state/get-rtc-graphs (fn [] [{:url "logseq_db_notes"
                                                      :GraphUUID "11111111-1111-1111-1111-111111111111"}])
                        state/<invoke-db-worker (fn [& args]
                                                  (if (= :thread-api/get-rtc-graph-uuid (first args))
                                                    (p/resolved local-graph-uuid)
                                                    (do
                                                      (swap! calls conj args)
                                                      (p/resolved :ok))))]
          (db-sync/<rtc-start! "logseq_db_notes"))
        (p/then (fn [_] @calls))
        (p/finally (fn []
                     (reset! state/*db-worker worker-prev)
                     (state/replace-state! state-prev))))))

(deftest rtc-start-skips-a-local-graph-that-only-shares-the-remote-name-test
  (async done
         (-> (p/let [never-uploaded (<rtc-start-calls nil)
                     other-graph (<rtc-start-calls #uuid "22222222-2222-2222-2222-222222222222")]
               (doseq [[label calls] {"no graph id in the local db" never-uploaded
                                      "the local db belongs to another remote graph" other-graph}]
                 (is (not-any? #(= :thread-api/db-sync-start (first %)) calls) label)
                 (is (some #(= :thread-api/db-sync-stop (first %)) calls) label))
               (finish-async-test! done))
             (p/catch (fn [error]
                        (is false (str error))
                        (finish-async-test! done))))))

(deftest rtc-start-starts-a-graph-bound-to-the-remote-of-its-name-test
  (async done
         (-> (p/let [calls (<rtc-start-calls #uuid "11111111-1111-1111-1111-111111111111")]
               (is (= [:thread-api/db-sync-start "logseq_db_notes"] (last calls)))
               (finish-async-test! done))
             (p/catch (fn [error]
                        (is false (str error))
                        (finish-async-test! done))))))

(deftest unbound-remote-graph-test
  (async done
         (let [remote {:url "logseq_db_notes"
                       :GraphUUID "11111111-1111-1111-1111-111111111111"}
               worker-calls (atom 0)
               <unbound (fn [repo local-graph-uuid]
                          (p/with-redefs [state/get-rtc-graphs (fn [] [remote])
                                          state/<invoke-db-worker (fn [& _]
                                                                    (swap! worker-calls inc)
                                                                    (p/resolved local-graph-uuid))]
                            (db-sync/<unbound-remote-graph repo)))]
           (-> (p/let [no-remote (<unbound "logseq_db_other" nil)
                       _ (is (zero? @worker-calls) "no remote graph of that name: the db is not asked")
                       never-uploaded (<unbound "logseq_db_notes" nil)
                       other-graph (<unbound "logseq_db_notes" #uuid "22222222-2222-2222-2222-222222222222")
                       same-graph (<unbound "logseq_db_notes" #uuid "11111111-1111-1111-1111-111111111111")
                       upper-case-id (p/with-redefs [state/get-rtc-graphs
                                                     (fn [] [(update remote :GraphUUID string/upper-case)])
                                                     state/<invoke-db-worker
                                                     (fn [& _] (p/resolved #uuid "11111111-1111-1111-1111-111111111111"))]
                                       (db-sync/<unbound-remote-graph "logseq_db_notes"))]
                 (is (nil? no-remote))
                 (is (= remote never-uploaded))
                 (is (= remote other-graph))
                 (is (nil? same-graph))
                 (is (nil? upper-case-id) "ids are compared without regard to case")
                 (finish-async-test! done))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))))))

(deftest rtc-download-graph-emits-feedback-before-snapshot-fetch-test
  (let [trace (atom [])
        log-events (atom [])]
    (with-redefs [db-sync/http-base (fn [] "http://base")
                  state/set-state! (fn [k v]
                                     (swap! trace conj [:set k v]))
                  state/pub-event! (fn [[event payload :as e]]
                                     (when (and (= :rtc/log event)
                                                (= "graph-1" (:graph-uuid payload)))
                                       (swap! trace conj :log)
                                       (swap! log-events conj e)))
                  ;; Keep auth pending so we only validate immediate click-time feedback.
                  user-handler/<ensure-id&access-token! (fn [] (p/deferred))
                  db-sync/fetch-json (fn [url _opts _schema]
                                       (swap! trace conj [:fetch url])
                                       (p/resolved {:t 1}))]
      (db-sync/<rtc-download-graph! "demo-graph" "graph-1")
      (is (= [[:set :rtc/downloading-graph-uuid "graph-1"] :log]
             (take 2 @trace)))
      (let [[event {:keys [type sub-type graph-uuid message]}] (first @log-events)]
        (is (= :rtc/log event))
        (is (= :rtc.log/download type))
        (is (= :download-progress sub-type))
        (is (= "graph-1" graph-uuid))
        (is (and (string? message)
                 (string/includes? message "Preparing")))))))

(deftest get-remote-graphs-includes-ready-for-use-flag-test
  (async done
         (let [graphs-state (atom nil)
               worker-prev @state/*db-worker
               state-prev (state/get-state)
               ensure-calls (atom [])]
           (state/set-auth-id-token "id-token-1")
           (reset! state/*db-worker :worker)
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               db-sync/fetch-json (fn [_url _opts _schema]
                                                    (p/resolved {:graphs [{:graph-id "graph-1"
                                                                           :graph-name "demo"
                                                                           :schema-version "65"
                                                                           :graph-e2ee? true
                                                                           :graph-ready-for-use? false
                                                                           :created-at 1
                                                                           :updated-at 2}]
                                                                 :user-rsa-keys-exists? true}))
                               state/<invoke-db-worker (fn [& args]
                                                         (when (= :thread-api/db-sync-ensure-user-rsa-keys
                                                                  (first args))
                                                           (swap! ensure-calls conj args))
                                                         (p/resolved :ok))
                               state/set-state! (fn [k v]
                                                  (when (= k :rtc/graphs)
                                                    (reset! graphs-state v))
                                                  nil)
                               repo-handler/refresh-repos! (fn [] nil)]
                 (db-sync/<get-remote-graphs))
               (p/then (fn [graphs]
                         (is (= false (:graph-ready-for-use? (first graphs))))
                         (is (= false (:graph-ready-for-use? (first @graphs-state))))
                         (is (empty? @ensure-calls))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest get-remote-graphs-ensures-user-rsa-keys-when-server-missing-test
  (async done
         (let [worker-prev @state/*db-worker
               state-prev (state/get-state)
               ensure-calls (atom [])]
           (state/set-auth-id-token "id-token-1")
           (reset! state/*db-worker :worker)
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               db-sync/fetch-json (fn [_url _opts _schema]
                                                    (p/resolved {:graphs []
                                                                 :user-rsa-keys-exists? false}))
                               state/<invoke-db-worker (fn [& args]
                                                         (when (= :thread-api/db-sync-ensure-user-rsa-keys
                                                                  (first args))
                                                           (swap! ensure-calls conj args))
                                                         (p/resolved {:public-key "pk"}))
                               state/set-state! (fn [& _] nil)
                               repo-handler/refresh-repos! (fn [] nil)]
                 (db-sync/<get-remote-graphs))
               (p/then (fn [_]
                         (is (= [[:thread-api/db-sync-ensure-user-rsa-keys
                                  {:ensure-server? true
                                   :server-rsa-keys-exists? false}]]
                                @ensure-calls))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest get-remote-graphs-syncs-auth-before-ensuring-user-rsa-keys-test
  (async done
         (let [worker-prev @state/*db-worker
               state-prev (state/get-state)
               worker-calls (atom [])]
           (state/set-auth-id-token "id-token-1")
           (reset! state/*db-worker :worker)
           (state/swap-state! assoc
                  :auth/access-token "access-token-1"
                  :auth/refresh-token "refresh-token-1"
                  :auth/oauth-token-url "http://oauth/token"
                  :auth/oauth-client-id "client-1")
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn []
                                                                       (p/resolved true))
                               db-sync/fetch-json (fn [_url _opts _schema]
                                                    (p/resolved {:graphs []
                                                                 :user-rsa-keys-exists? false}))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved {:public-key "pk"}))
                               state/set-state! (fn [& _] nil)
                               repo-handler/refresh-repos! (fn [] nil)]
                 (db-sync/<get-remote-graphs))
               (p/then (fn [_]
                         (is (= [:thread-api/sync-app-state
                                  :thread-api/db-sync-ensure-user-rsa-keys]
                                (mapv first @worker-calls)))
                         (is (= "refresh-token-1"
                                (:auth/refresh-token (second (first @worker-calls)))))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)
                            (state/replace-state! state-prev)))))))

(deftest rtc-download-graph-delegates-to-worker-download-api-test
  (async done
         (let [worker-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               util/electron? (fn [] false)
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved (if (= :thread-api/db-exists (first args))
                                                                       false
                                                                       :ok)))
                               state/set-state! (fn [& _] nil)
                               state/pub-event! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "demo-graph" "graph-1" false))
               (p/then (fn [_]
                         ;; HYPHA-PATCH-022: web lists dbs and binds the runtime first, then downloads.
                         (is (= 3 (count @worker-calls)))
                         (let [[op graph graph-uuid graph-e2ee?] (nth @worker-calls 2)]
                           (is (= :thread-api/db-sync-download-graph-by-id op))
                           (is (string/ends-with? graph "demo-graph"))
                           (is (= "graph-1" graph-uuid))
                           (is (= false graph-e2ee?)))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))))))

(deftest rtc-download-graph-sets-and-clears-downloading-state-test
  (async done
         (let [state-calls (atom [])
               worker-prev @state/*db-worker]
           (reset! state/*db-worker nil)
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               state/<invoke-db-worker (fn [op & _]
                                                         (p/resolved (if (= :thread-api/db-exists op)
                                                                       false
                                                                       :ok)))
                               state/pub-event! (fn [& _] nil)
                               state/set-state! (fn [k v]
                                                  (swap! state-calls conj [k v])
                                                  nil)]
                 (db-sync/<rtc-download-graph! "demo-graph" "graph-1" false))
               (p/then (fn [_]
                         (is (= [[:rtc/downloading-graph-uuid "graph-1"]
                                 [:rtc/downloading-graph-uuid nil]]
                                @state-calls))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (reset! state/*db-worker worker-prev)
                          (is false (str error))
                          (finish-async-test! done)))
               (p/finally (fn []
                            (reset! state/*db-worker worker-prev)))))))

(deftest rtc-download-graph-rebinds-desktop-runtime-before-download-test
  (async done
         (let [runtime-bound-repo (atom "logseq_db_d")
               invoke-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               util/electron? (fn [] true)
                               persist-db/<open-and-fetch-schema (fn [repo _opts]
                                                             (reset! runtime-bound-repo repo)
                                                             (p/resolved {:schema {}}))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! invoke-calls conj args)
                                                         (let [[op repo] args]
                                                           (case op
                                                             :thread-api/sync-app-state
                                                             (p/resolved :ok)

                                                             :thread-api/db-sync-download-graph-by-id
                                                             (if (= repo @runtime-bound-repo)
                                                               (p/resolved :ok)
                                                               (p/rejected
                                                                (ex-info "repo does not match bound repo"
                                                                         {:status 409
                                                                          :code :repo-mismatch
                                                                          :error {:code "repo-mismatch"
                                                                                  :message "repo does not match bound repo"
                                                                                  :repo repo
                                                                                  :bound-repo @runtime-bound-repo}})))

                                                             (p/resolved :ok))))
                               state/pub-event! (fn [& _] nil)
                               state/set-state! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "db1" "graph-1" false))
               (p/then (fn [_]
                         (is (= "logseq_db_db1" @runtime-bound-repo))
                         (is (= :thread-api/sync-app-state
                                (ffirst @invoke-calls)))
                         (is (= :thread-api/db-sync-download-graph-by-id
                                (first (second @invoke-calls))))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))))))

(deftest rtc-download-graph-downloads-missing-assets-in-background-on-electron-test
  (async done
         (let [worker-calls (atom [])
               asset-download (p/deferred)]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn []
                                                                       (p/resolved true))
                               util/electron? (fn [] true)
                               persist-db/<open-and-fetch-schema (fn [_repo _opts]
                                                             (p/resolved {:schema {}}))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (if (= :thread-api/db-sync-download-missing-assets (first args))
                                                           asset-download
                                                           (p/resolved :ok)))
                               state/pub-event! (fn [& _] nil)
                               state/set-state! (fn [& _] nil)]
                 (p/timeout (db-sync/<rtc-download-graph! "db1" "graph-1" false) 1000))
               (p/then (fn [downloaded?]
                         (is (true? downloaded?))
                         (is (= [:thread-api/sync-app-state
                                 :thread-api/db-sync-download-graph-by-id
                                 :thread-api/db-sync-download-missing-assets]
                                (mapv first @worker-calls)))
                         (is (= ["logseq_db_db1" "graph-1"]
                                (rest (nth @worker-calls 2))))))
               (p/catch (fn [error]
                          (is false (str error))))
               (p/finally (fn []
                            (p/resolve! asset-download nil)
                            (finish-async-test! done)))))))

(deftest failed-desktop-download-removes-only-the-created-graph-and-reopens-current-graph
  (async done
    (let [calls (atom [])
          download-error (ex-info "invalid-e2ee-password" {})]
      (-> (p/with-redefs [db-sync/http-base (constantly "http://base")
                          user-handler/<ensure-id&access-token! #(p/resolved true)
                          util/electron? (constantly true)
                          persist-db/<open-and-fetch-schema (fn [_repo {:keys [on-created]}]
                                                             (on-created {:generation "download-generation"})
                                                             (p/resolved {:schema {}}))
                          db-persist/delete-graph! (fn [repo ownership]
                                                     (swap! calls conj [:delete repo ownership])
                                                     (p/resolved nil))
                          state/<invoke-db-worker (fn [op & _]
                                                    (if (= op :thread-api/db-sync-download-graph-by-id)
                                                      (p/rejected download-error)
                                                      (p/resolved nil)))
                          state/get-current-repo (constantly "logseq_db_existing")
                          state/pub-event! (fn [event] (swap! calls conj event))
                          state/set-state! (fn [& _] nil)]
            (-> (db-sync/<rtc-download-graph! "download" "graph-1" true)
                (p/then (fn [_] (is false "Expected download failure")))
                (p/catch (fn [error]
                           (is (identical? download-error error))
                           (is (= [[:delete "logseq_db_download" {:generation "download-generation"}]
                                   [:graph/switch "logseq_db_existing"]]
                                  (rest @calls)))))))
          (p/finally (fn [] (finish-async-test! done)))))))

;; HYPHA-PATCH-022: on web, the download must bind the worker's
;; shared-service to the target graph (via :thread-api/create-or-open-db
;; through the proxy) BEFORE invoking the download. Without it, a session
;; that never opened a graph has no service/master election and the
;; download fails at :prepare-import with missing-field :datascript-conn.
(deftest rtc-download-graph-binds-web-runtime-before-download-test
  (async done
         (let [runtime-rebind-calls (atom [])
               worker-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               util/electron? (fn [] false)
                               persist-db/<open-and-fetch-schema (fn [& args]
                                                             (swap! runtime-rebind-calls conj args)
                                                             (p/resolved {:schema {}}))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved (if (= :thread-api/db-exists (first args))
                                                                       false
                                                                       :ok)))
                               state/pub-event! (fn [& _] nil)
                               state/set-state! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "db1" "graph-1" true))
               (p/then (fn [_]
                         ;; Electron-only fetch-init-data path stays skipped on web.
                         (is (empty? @runtime-rebind-calls))
                         (is (= [[:thread-api/db-exists "logseq_db_db1"]
                                 [:thread-api/create-or-open-db
                                  "logseq_db_db1"
                                  {:sync-download-graph? true}]]
                                (take 2 @worker-calls)))
                         (is (= :thread-api/db-sync-download-graph-by-id
                                (first (nth @worker-calls 2))))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))))))

(defn- <failed-web-download-worker-ops
  "Run a web download that fails in the worker and resolve the worker ops
  that were invoked. `existed?` is what :thread-api/db-exists reports."
  [existed?]
  (let [worker-ops (atom [])]
    (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                        user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                        util/electron? (fn [] false)
                        state/<invoke-db-worker (fn [op & _args]
                                                  (swap! worker-ops conj op)
                                                  (case op
                                                    :thread-api/db-exists
                                                    (p/resolved existed?)

                                                    :thread-api/db-sync-download-graph-by-id
                                                    (p/rejected (ex-info "download cancelled" {}))

                                                    (p/resolved :ok)))
                        state/pub-event! (fn [& _] nil)
                        state/set-state! (fn [& _] nil)]
          (db-sync/<rtc-download-graph! "db1" "graph-1" true))
        (p/then (fn [_] (throw (ex-info "expected download to reject" {}))))
        (p/catch (fn [error]
                   (if (= "download cancelled" (ex-message error))
                     @worker-ops
                     (throw error)))))))

;; HYPHA-PATCH-022: the db created just to bind the runtime must not
;; survive a failed download as an empty graph with the remote's name.
(deftest rtc-download-graph-unlinks-db-it-created-when-download-fails-test
  (async done
         (-> (p/let [created-ops (<failed-web-download-worker-ops false)
                     existing-ops (<failed-web-download-worker-ops true)]
               (is (= :thread-api/unsafe-unlink-db (last created-ops)))
               (is (not-any? #{:thread-api/unsafe-unlink-db} existing-ops)
                   "a db that existed before the download is kept"))
             (p/catch (fn [error]
                        (is false (str error))))
             (p/finally done))))

;; HYPHA-PATCH-013: "connect" takes over the remote graph through the
;; regular download path and starts sync for the replaced local graph.
(deftest rtc-replace-local-with-remote-downloads-then-starts-sync-test
  (async done
         (let [calls (atom [])]
           (-> (p/with-redefs [db-sync/<rtc-download-graph! (fn [& args]
                                                              (swap! calls conj (into [:download] args))
                                                              (p/resolved true))
                               db-sync/<get-remote-graphs (fn []
                                                            (swap! calls conj [:get-remote-graphs])
                                                            (p/resolved []))
                               db-sync/<rtc-start! (fn [repo]
                                                     (swap! calls conj [:start repo])
                                                     (p/resolved nil))
                               ;; like the event loop: resolves at once with the
                               ;; handler's (still pending) promise as value
                               state/pub-event! (fn [event]
                                                  (swap! calls conj [:event event])
                                                  (let [d (p/deferred)]
                                                    (p/resolve! d (p/let [_ (p/delay 10)]
                                                                    (swap! calls conj [:switched])))
                                                    d))]
                 (db-sync/<rtc-replace-local-with-remote! "logseq_db_db1" "db1" "graph-1" nil))
               (p/then (fn [_]
                         (is (= [[:download "db1" "graph-1" false]
                                 [:event [:graph/switch "logseq_db_db1" {:rtc-download? true}]]
                                 [:switched]
                                 [:get-remote-graphs]
                                 [:start "logseq_db_db1"]]
                                @calls)
                             "the graph switch finishes before anything else runs")))
               (p/catch (fn [error]
                          (is false (str error))))
               (p/finally done)))))

;; HYPHA-PATCH-013: a take-over that fails after the worker replaced the
;; local db must not leave the window on the old content of a db that is gone.
(defn- <failed-take-over
  "Runs the take-over of the open graph with a download that fails in
  `stage`. Resolves to the calls made and the ex-data of the rejection."
  [stage]
  (let [calls (atom [])]
    (-> (p/with-redefs [db-sync/<rtc-download-graph! (fn [& _]
                                                       (p/rejected (ex-info "db-sync download failed"
                                                                            {:stage stage})))
                        db-sync/<get-remote-graphs (fn []
                                                     (swap! calls conj [:get-remote-graphs])
                                                     (p/resolved []))
                        db-sync/<rtc-start! (fn [repo]
                                              (swap! calls conj [:start repo])
                                              (p/resolved nil))
                        repo-handler/remove-repo! (fn [repo & opts]
                                                    (swap! calls conj (into [:remove-repo repo] opts))
                                                    (p/resolved nil))
                        repo-handler/refresh-repos! (fn []
                                                      (swap! calls conj [:refresh-repos])
                                                      (p/resolved []))
                        state/get-current-repo (fn [] "logseq_db_db1")
                        state/set-current-repo! (fn [repo]
                                                  (swap! calls conj [:set-current-repo repo]))
                        db-subs/reset-graph! (fn [graph]
                                               (swap! calls conj [:reset-graph graph]))
                        state/pub-event! (fn [event]
                                           (swap! calls conj [:event event])
                                           (p/resolved nil))]
          (db-sync/<rtc-replace-local-with-remote! "logseq_db_db1" "db1" "graph-1" nil))
        (p/then (fn [_] {:calls @calls :rejected? false}))
        (p/catch (fn [error] {:calls @calls :rejected? true :data (ex-data error)})))))

(deftest rtc-replace-local-with-remote-removes-a-half-replaced-graph-test
  (async done
         (-> (p/let [replaced (<failed-take-over :prepare-import)
                     finalizing (<failed-take-over :finalize-import)]
               (doseq [{:keys [calls rejected? data]} [replaced finalizing]]
                 (is (= [[:remove-repo {:url "logseq_db_db1"} :switch-graph? false]
                         [:set-current-repo nil]
                         [:reset-graph nil]
                         [:refresh-repos]]
                        calls)
                     "the rest of the local db is removed and the graph closed; no switch, no sync start")
                 (is rejected? "the take-over still fails")
                 (is (true? (:local-graph-removed? data))))
               (is (= :prepare-import (:stage (:data replaced))) "the worker's error data is kept"))
             (p/catch (fn [error]
                        (is false (str error))))
             (p/finally done))))

(deftest rtc-replace-local-with-remote-keeps-the-local-graph-when-the-download-fails-early-test
  (async done
         ;; One after the other: each run redefines the same vars.
         (-> (p/let [results (p/loop [stages [:fetch-snapshot-download :prepare-e2ee
                                              :fetch-snapshot-stream :stream-snapshot nil]
                                      results []]
                               (if (seq stages)
                                 (p/let [result (<failed-take-over (first stages))]
                                   (p/recur (rest stages) (conj results result)))
                                 results))]
               (doseq [{:keys [calls rejected? data]} results]
                 (is (empty? calls) (str "local db untouched at stage " (:stage data)))
                 (is rejected?)
                 (is (not (contains? data :local-graph-removed?)))))
             (p/catch (fn [error]
                        (is false (str error))))
             (p/finally done))))

(deftest rtc-download-graph-syncs-auth-state-after-runtime-rebind-test
  (async done
         (let [worker-calls (atom [])]
           (-> (p/with-redefs [db-sync/http-base (fn [] "http://base")
                               user-handler/<ensure-id&access-token! (fn [] (p/resolved true))
                               util/electron? (fn [] true)
                               persist-db/<open-and-fetch-schema (fn [_repo _opts]
                                                             (p/resolved {:schema {}}))
                               state/<invoke-db-worker (fn [& args]
                                                         (swap! worker-calls conj args)
                                                         (p/resolved :ok))
                               state/pub-event! (fn [& _] nil)
                               state/set-state! (fn [& _] nil)]
                 (db-sync/<rtc-download-graph! "db1" "graph-1" true))
               (p/then (fn [_]
                         (is (= :thread-api/sync-app-state
                                (ffirst @worker-calls)))
                         (is (= :thread-api/db-sync-download-graph-by-id
                                (first (second @worker-calls))))
                         (finish-async-test! done)))
               (p/catch (fn [error]
                          (is false (str error))
                          (finish-async-test! done)))))))
