(ns frontend.hypha.init-test
  (:require [cljs.test :refer [is]]
            [frontend.handler.db-based.rtc-flows :as rtc-flows]
            [frontend.handler.db-based.sync :as rtc-handler]
            [frontend.hypha.auth :as hypha-auth]
            [frontend.hypha.init :as hypha-init]
            [frontend.state :as state]
            [frontend.test.helper :as test-helper :include-macros true
             :refer [deftest-async]]
            [promesa.core :as p]))

(deftest-async login-starts-sync-once-the-remote-graphs-are-known
  ;; The login trigger fires before GET /graphs returns, so the current graph
  ;; is not in :rtc/graphs yet and the sync start is skipped. Nothing else
  ;; starts it afterwards: the graph fetch after login must trigger it.
  (let [repo "logseq_db_hypha-init-test"
        orig-repo (state/get-current-repo)
        orig-graphs (state/get-state :rtc/graphs)
        started (atom [])]
    (state/set-current-repo! repo)
    (-> (p/with-redefs [hypha-init/<push-auth-to-db-worker! (fn [] (p/resolved nil))
                        rtc-handler/<get-remote-graphs
                        (fn []
                          (state/set-state! :rtc/graphs [{:url repo}])
                          (p/resolved [{:url repo}]))
                        rtc-flows/trigger-rtc-start (fn [r] (swap! started conj r))]
          (#'hypha-init/<fetch-remote-graphs-after-login!))
        (p/then (fn [_]
                  (is (= [repo] @started))))
        (p/finally (fn []
                     (state/set-current-repo! orig-repo)
                     (state/set-state! :rtc/graphs orig-graphs))))))

(deftest-async login-does-not-start-sync-for-a-local-only-graph
  (let [repo "logseq_db_hypha-init-local"
        orig-repo (state/get-current-repo)
        orig-graphs (state/get-state :rtc/graphs)
        started (atom [])]
    (state/set-current-repo! repo)
    (-> (p/with-redefs [hypha-init/<push-auth-to-db-worker! (fn [] (p/resolved nil))
                        rtc-handler/<get-remote-graphs
                        (fn []
                          (state/set-state! :rtc/graphs [{:url "logseq_db_other"}])
                          (p/resolved [{:url "logseq_db_other"}]))
                        rtc-flows/trigger-rtc-start (fn [r] (swap! started conj r))]
          (#'hypha-init/<fetch-remote-graphs-after-login!))
        (p/then (fn [_]
                  (is (empty? @started))))
        (p/finally (fn []
                     (state/set-current-repo! orig-repo)
                     (state/set-state! :rtc/graphs orig-graphs))))))

(deftest-async login-restarts-the-token-refresh-stopped-by-logout
  ;; Logout stops the refresh loop. A login in the same page load must start
  ;; it again, or the token of that session is never re-minted in time.
  (let [orig-set-interval js/setInterval
        orig-clear-interval js/clearInterval
        orig-token (state/get-auth-id-token)
        orig-user (state/get-state :auth/current-login-user)
        intervals-set (atom 0)
        token (str "h." (js/btoa (js/JSON.stringify #js {:sub "user-1"})) ".s")]
    (set! js/setInterval (fn [_f _ms]
                           (swap! intervals-set inc)
                           :stub-handle))
    (set! js/clearInterval (fn [_h] nil))
    (hypha-auth/stop-refresh-loop!)
    (-> (p/with-redefs [hypha-init/<fetch-remote-graphs-after-login! (fn [] (p/resolved nil))]
          (hypha-init/set-hypha-id-token! token))
        (p/then (fn [_]
                  (is (= 1 @intervals-set))))
        (p/finally (fn []
                     (hypha-auth/stop-refresh-loop!)
                     (set! js/setInterval orig-set-interval)
                     (set! js/clearInterval orig-clear-interval)
                     (state/set-auth-id-token orig-token)
                     (state/set-state! :auth/current-login-user orig-user))))))
