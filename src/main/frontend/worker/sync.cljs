(ns frontend.worker.sync
  "Sync client"
  (:require
   [frontend.worker.platform :as platform]
   [frontend.worker.shared-service :as shared-service]
   [frontend.worker.state :as worker-state]
   [frontend.worker.sync.apply-txs :as sync-apply]
   [frontend.worker.sync.assets :as sync-assets]
   [frontend.worker.sync.auth :as sync-auth]
   [frontend.worker.sync.client-op :as client-op]
   [frontend.worker.sync.handle-message :as sync-handle-message]
   [frontend.worker.sync.presence :as sync-presence]
   [frontend.worker.sync.transport :as sync-transport]
   [frontend.worker.sync.upload :as sync-upload]
   [frontend.worker.sync.util :as sync-util]
   [lambdaisland.glogi :as log]
   [logseq.common.util :as common-util]
   [logseq.db :as ldb]
   [logseq.db-sync.checksum :as sync-checksum]
   [promesa.core :as p]
   [logseq.common.config :as common-config]))

(def ^:private reconnect-base-delay-ms 1000)
(def ^:private reconnect-max-delay-ms 30000)
(def ^:private reconnect-jitter-ms 250)
(def ^:private ws-stale-kill-interval-ms 60000)
(def ^:private ws-stale-timeout-ms 600000)
;; Watchdog for a wedged-but-open WS: when a tx/batch/ok or pull/ok is lost, the
;; push pipeline stalls (inflight never clears or local-tx never catches up) yet
;; nothing self-heals, because the stale detector above only fires after total
;; silence (and unrelated server messages keep the socket "fresh"). Force a
;; reconnect when there are pending local txs that make no progress for this long
;; while a reply from the server is outstanding.
(def ^:private sync-wedge-check-interval-ms 30000)
(def ^:private sync-wedge-timeout-ms 45000)
;; After this many forced reconnects without progress in between, the stall is
;; not a lost reply: surface a sync error and stop resetting the reconnect backoff.
(def ^:private sync-wedge-max-kills 3)
(def fail-fast sync-util/fail-fast)

(defonce *repo->latest-remote-tx sync-apply/*repo->latest-remote-tx)
(defonce *repo->latest-remote-checksum sync-apply/*repo->latest-remote-checksum)
(defonce *start-inflight-target (atom nil))

(defn- current-client
  [repo]
  (sync-presence/current-client worker-state/*db-sync-client repo))

(defn status
  [repo]
  (sync-presence/sync-counts
   {:get-datascript-conn worker-state/get-datascript-conn
    :get-client-ops-conn worker-state/get-client-ops-conn
    :get-pending-local-tx-count client-op/get-pending-local-tx-count
    :get-unpushed-asset-ops-count client-op/get-unpushed-asset-ops-count
    :get-missing-asset-upload-files sync-assets/get-missing-asset-upload-files
    :get-local-tx client-op/get-local-tx
    :get-local-checksum client-op/get-local-checksum
    :get-graph-uuid client-op/get-graph-uuid
    :latest-remote-tx @*repo->latest-remote-tx
    :latest-remote-checksum @*repo->latest-remote-checksum}
   repo))

(defn- graph-remote?
  "True when the graph syncs: upload and download set
  `:logseq.kv/graph-remote?`, and nothing unsets it."
  [db]
  (true? (some-> db (ldb/get-key-value :logseq.kv/graph-remote?))))

(defn update-local-sync-checksum!
  "Keeps the stored checksum current on a graph that syncs. A graph that does
  not sync keeps none: the checksum is only compared with the sync server's,
  and the upload recomputes it before it sends the snapshot. The transaction
  that makes a graph remote starts from a full recompute, since the stored
  value may predate edits made while the graph was local."
  [repo {:keys [db-before db-after] :as tx-report}]
  (when (and (worker-state/get-client-ops-conn repo)
             (graph-remote? db-after))
    (let [current-checksum (when (graph-remote? db-before)
                             (client-op/get-local-checksum repo))
          new-checksum (sync-checksum/update-checksum current-checksum tx-report)]
      (when (and (exists? js/process)
                 (= "1" (aget (.-env js/process) "LOGSEQ_CHECKSUM_ASSERT")))
        (let [recomputed-checksum (sync-checksum/recompute-checksum (:db-after tx-report))]
          (when-not (= new-checksum recomputed-checksum)
            (let [{:keys [tx-meta tx-data]} tx-report]
              (log/error :db-sync/checksum-incremental-drift
                         {:repo repo
                          :current-checksum current-checksum
                          :incremental-checksum new-checksum
                          :recomputed-checksum recomputed-checksum
                          :tx-meta tx-meta
                          :tx-count (count tx-data)
                          :tx-sample (take 30 tx-data)})
              (throw (ex-info "Incremental checksum drift"
                              {:repo repo
                               :current-checksum current-checksum
                               :incremental-checksum new-checksum
                               :recomputed-checksum recomputed-checksum
                               :tx-meta tx-meta
                               :tx-count (count tx-data)}))))))
      (client-op/update-local-checksum repo new-checksum (:max-tx (:db-after tx-report))))))

(defn reconcile-local-checksum!
  "Heals a checksum left stale when a commit's checksum write never landed: the
  checksum is stored post-commit in the client-ops sqlite file, separate from
  the graph store, so process death between the two writes drops it. The stored
  covered commit is compared with the reopened db's :max-tx; a mismatch means
  commits were missed and the checksum is recomputed. A graph that does not
  sync keeps no checksum, so nothing is healed on it.

  HYPHA-PATCH-028: a checksum made by another version of the formula
  (logseq.db-sync.checksum/checksum-version) is recomputed as well, once:
  the incremental update would carry the old formula's value on."
  [repo conn]
  (when (and (worker-state/get-client-ops-conn repo)
             (graph-remote? @conn))
    (let [checksum (client-op/get-local-checksum repo)
          covered-tx (client-op/get-local-checksum-covered-tx repo)
          current-tx (:max-tx @conn)
          stored-version (client-op/get-local-checksum-version repo)]
      (when (and checksum
                 (or (not= covered-tx current-tx)
                     (not= stored-version sync-checksum/checksum-version)))
        (let [recomputed (sync-checksum/recompute-checksum @conn)]
          (when-not (= checksum recomputed)
            (log/info :db-sync/checksum-healed-on-open {:repo repo
                                                      :stored-checksum checksum
                                                      :recomputed-checksum recomputed
                                                      :covered-tx covered-tx
                                                      :current-tx current-tx
                                                      :stored-version stored-version
                                                      :version sync-checksum/checksum-version}))
          (client-op/update-local-checksum repo recomputed current-tx))))))

(defn- broadcast-rtc-state!
  [client]
  (when client
    (shared-service/broadcast-to-clients!
     :rtc-sync-state
     (sync-presence/rtc-state-payload status client))))

(defn- set-ws-state!
  [client ws-state]
  (sync-presence/set-ws-state! broadcast-rtc-state! client ws-state))

(defn- update-online-users!
  [client users]
  (sync-presence/update-online-users! broadcast-rtc-state! client users))

(defn- clear-in-flight-sync-state!
  "Reset protocol state for in-flight ops that are lost when the socket goes
  away: the unacked tx batch and the pending-pull dedup marker. Resetting
  pending-pull-since matters because request-pull! dedupes on it, so without
  this a post-reconnect pull would be suppressed and the client could never
  catch up (and thus never flush its pending local txs)."
  [client]
  (when-let [*inflight (:inflight client)]
    (reset! *inflight []))
  (when-let [*pending (:pending-pull-since client)]
    (reset! *pending nil)))

(defn- ws-base-url
  []
  (sync-auth/ws-base-url @worker-state/*db-sync-config))

(def auth-token sync-util/auth-token)

(def id-token-expired? sync-auth/id-token-expired?)

(def <resolve-ws-token sync-auth/<resolve-ws-token)

(defn- ensure-client-graph-uuid!
  [repo graph-id]
  (when (seq graph-id)
    (client-op/update-graph-uuid repo graph-id)))

(defn- client-op-ready?
  [repo]
  (and (some? (worker-state/get-client-ops-conn repo))
       (integer? (client-op/get-local-tx repo))))

(defn- reconnect-delay-ms
  [attempt]
  (sync-transport/reconnect-delay-ms
   attempt
   {:base-delay-ms reconnect-base-delay-ms
    :max-delay-ms reconnect-max-delay-ms
    :jitter-ms reconnect-jitter-ms}))

(defn- clear-reconnect-timer!
  [reconnect]
  (when-let [timer (:timer @reconnect)]
    (js/clearTimeout timer)
    (swap! reconnect assoc :timer nil)))

(defn- reset-reconnect!
  [client]
  (when-let [reconnect (:reconnect client)]
    (clear-reconnect-timer! reconnect)
    (swap! reconnect assoc :attempt 0)))

(defn- clear-stale-ws-loop-timer!
  [client]
  (when-let [*timer (:stale-kill-timer client)]
    (when-let [timer @*timer]
      (js/clearInterval timer)
      (reset! *timer nil))))

(defn- clear-sync-watchdog-timer!
  [client]
  (when-let [*timer (:sync-watchdog-timer client)]
    (when-let [timer @*timer]
      (js/clearInterval timer)
      (reset! *timer nil))))

(defn- touch-last-ws-message!
  [client]
  (when-let [*ts (:last-ws-message-ts client)]
    (reset! *ts (common-util/time-ms))))

(defn- ready-state
  [ws]
  (sync-transport/ready-state ws))

(defn- ws-open?
  [ws]
  (sync-transport/ws-open? ws))

(defn- send!
  [ws message]
  (sync-transport/send! sync-transport/coerce-ws-client-message ws message))

(defn- enqueue-receive-message!
  [client task]
  (if-let [queue (:receive-queue client)]
    (swap! queue
           (fn [prev]
             (-> (or prev (p/resolved nil))
                 ;; Keep queue alive even if one message handler fails.
                 (p/catch (fn [_] nil))
                 (p/then (fn [_] (task)))
                 (p/catch (fn [error]
                            (sync-util/set-last-sync-error! client error)
                            (log/error :db-sync/ws-handle-message-failed
                                       {:repo (:repo client)
                                        :error error}))))))
    (task)))

(defn update-presence!
  [editing-block-uuid]
  (when-let [client @worker-state/*db-sync-client]
    (when-let [ws (:ws client)]
      (send! ws {:type "presence"
                 :editing-block-uuid editing-block-uuid}))))

(defn- ensure-client-state!
  [repo]
  {:repo repo
   :send-queue (atom (p/resolved nil))
   :receive-queue (atom (p/resolved nil))
   :asset-queue (atom (p/resolved nil))
   :pending-pull-since (atom nil)
   :inflight (atom [])
   :upload-request (atom nil)
   :last-sync-error (atom nil)
   :reconnect (atom {:attempt 0 :timer nil})
   :stale-kill-timer (atom nil)
   :sync-watchdog-timer (atom nil)
   :sync-progress (atom nil)
   :sync-wedge-kills (atom 0)
   :last-ws-message-ts (atom (common-util/time-ms))
   :online-users (atom [])
   :ws-state (atom :closed)})

(declare connect!)

(defn- schedule-reconnect!
  [repo client url reason]
  (when-let [reconnect (:reconnect client)]
    (let [{:keys [attempt timer]} @reconnect]
      (when (nil? timer)
        (let [delay (reconnect-delay-ms attempt)
              timeout-id (js/setTimeout
                          (fn []
                            (log/info :db-sync/ws-reconnect {:repo repo
                                                             :db-sync-client-exists? (some? @worker-state/*db-sync-client)})
                            (swap! reconnect assoc :timer nil)
                            (when-let [current @worker-state/*db-sync-client]
                              (when (and (= (:repo current) repo)
                                         (= (:graph-id current) (:graph-id client)))
                                (-> (p/let [token (<resolve-ws-token)
                                            updated (connect! repo current url token)]
                                      (reset! worker-state/*db-sync-client updated))
                                    (p/catch (fn [error]
                                               (log/error :db-sync/ws-reconnect-failed {:repo repo :error error})
                                               (schedule-reconnect! repo current url :connect-failed)))))))
                          delay)]
          (swap! reconnect assoc :timer timeout-id :attempt (inc attempt))
          (log/info :db-sync/ws-reconnect-scheduled
                    {:repo repo :delay delay :attempt attempt :reason reason}))))))

(defn- attach-ws-handlers!
  "`on-first-message` runs once, on the first message from the server. The
  socket opening is no proof that the server took the connection: the proxy
  in front of db-sync completes the browser handshake before the upstream
  accepts, and closes it again when the upstream rejects."
  [repo client ws url on-first-message]
  (let [*confirmed? (atom false)]
    (set! (.-onmessage ws)
          (fn [event]
            (when (compare-and-set! *confirmed? false true)
              (on-first-message))
            (touch-last-ws-message! client)
            (enqueue-receive-message! client
                                      (fn []
                                        (sync-handle-message/handle-message! repo client (.-data event)))))))
  (set! (.-onerror ws) (fn [error] (log/error :db-sync/ws-error error)))
  (set! (.-onclose ws)
        (fn [_]
          (log/info :db-sync/ws-closed {:repo repo})
          (clear-stale-ws-loop-timer! client)
          (clear-sync-watchdog-timer! client)
          (clear-in-flight-sync-state! client)
          (update-online-users! client [])
          (set-ws-state! client :closed)
          (schedule-reconnect! repo client url :close))))

(defn- detach-ws-handlers!
  [ws]
  (set! (.-onopen ws) nil)
  (set! (.-onmessage ws) nil)
  ;; Node's ws emits an error when close aborts an unfinished handshake.
  ;; Keep a handler during intentional shutdown so the process stays alive.
  (set! (.-onerror ws) (fn [_] nil))
  (set! (.-onclose ws) nil))

(defn- close-stale-ws-loop
  [client ws url]
  (let [repo (:repo client)
        graph-id (:graph-id client)]
    (clear-stale-ws-loop-timer! client)
    (when-let [*timer (:stale-kill-timer client)]
      (let [timer (js/setInterval
                   (fn []
                     (when-let [current @worker-state/*db-sync-client]
                       (when (and (= repo (:repo current))
                                  (= graph-id (:graph-id current))
                                  (identical? ws (:ws current)))
                         (cond
                           (ws-open? ws)
                           (let [now (common-util/time-ms)
                                 last-ts (or (some-> (:last-ws-message-ts current) deref) now)
                                 stale-ms (- now last-ts)]
                             (when (>= stale-ms ws-stale-timeout-ms)
                               (log/warn :db-sync/ws-stale-timeout {:repo repo :stale-ms stale-ms})
                               (try (.close ws) (catch :default _ nil))))

                           (contains? #{2 3} (ready-state ws))
                           (do
                             (log/warn :db-sync/ws-stale-closed {:repo repo :ready-state (ready-state ws)})
                             (clear-stale-ws-loop-timer! current)
                             (clear-sync-watchdog-timer! current)
                             (clear-in-flight-sync-state! current)
                             (update-online-users! current [])
                             (set-ws-state! current :closed)
                             (schedule-reconnect! repo current url :stale-closed))))))
                   ws-stale-kill-interval-ms)]
        (reset! *timer timer))))
  client)

(defn- sync-progressed?
  "Progress means the push pipeline did something useful since the last tick:
  local-tx advanced (a pull or tx batch was acked) or the pending count dropped."
  [snapshot local-tx pending]
  (or (nil? snapshot)
      (and (number? local-tx)
           (number? (:local-tx snapshot))
           (> local-tx (:local-tx snapshot)))
      (< pending (:pending snapshot))))

(defn- awaiting-server?
  "True while a tx batch is unacked or a pull is unanswered: the two requests
  whose lost reply wedges the pipeline. A long-running apply of a pull/ok is
  neither, so it is never mistaken for a wedge."
  [client]
  (boolean (or (seq @(:inflight client))
               (some? @(:pending-pull-since client)))))

(defn- wedge-limit-reached?
  [client]
  (>= @(:sync-wedge-kills client) sync-wedge-max-kills))

(defn- clear-wedge-error!
  [client]
  (when (= :db-sync/ws-wedged (some-> (:last-sync-error client) deref :code))
    (sync-util/clear-last-sync-error! client)))

(defn- sync-watchdog-tick!
  "One watchdog check for `client` on its open `ws` at time `now`."
  [client ws now]
  (let [repo (:repo client)
        *snap (:sync-progress client)
        *kills (:sync-wedge-kills client)
        pending (or (client-op/get-pending-local-tx-count repo) 0)
        local-tx (client-op/get-local-tx repo)
        snapshot @*snap
        fresh-snapshot {:local-tx local-tx :pending pending :at now}]
    (cond
      (nil? snapshot)
      (reset! *snap fresh-snapshot)

      ;; Moving again, or fully pushed: whatever wedged before is over.
      (or (sync-progressed? snapshot local-tx pending)
          (zero? pending))
      (do
        (clear-wedge-error! client)
        (reset! *kills 0)
        (reset! *snap fresh-snapshot))

      (or (not (worker-state/online?))
          (not (ws-open? ws))
          (sync-apply/upload-stopped? repo))
      (reset! *snap fresh-snapshot)

      (< (- now (:at snapshot)) sync-wedge-timeout-ms)
      nil

      (awaiting-server? client)
      (let [kills (swap! *kills inc)]
        (log/warn :db-sync/ws-wedge-timeout
                  {:repo repo :pending pending :local-tx local-tx
                   :wedged-ms (- now (:at snapshot))
                   :kills kills})
        (reset! *snap fresh-snapshot)
        (when (wedge-limit-reached? client)
          (sync-util/set-last-sync-error!
           client
           (ex-info "sync is stuck: the server does not answer pending changes"
                    {:code :db-sync/ws-wedged
                     :repo repo
                     :pending pending
                     :kills kills})))
        (try (.close ws) (catch :default _ nil)))

      ;; Nothing is outstanding, yet the pending txs did not move: the last
      ;; flush failed before it sent anything (e.g. a large-title upload or
      ;; the e2ee key fetch). Nothing re-triggers it before the next local
      ;; edit or remote change, so try again. During a long apply this is a
      ;; no-op, because flush-pending! waits for local-tx to catch up.
      :else
      (do
        (log/info :db-sync/sync-watchdog-reflush {:repo repo :pending pending})
        (reset! *snap fresh-snapshot)
        (sync-apply/enqueue-flush-pending! repo client)))))

(defn- start-sync-watchdog-loop
  "Force a reconnect when pending local txs make no progress for too long while
  the WS is open and a reply from the server is outstanding. Closing the socket
  routes through onclose, which resets the in-flight sync state and schedules a
  reconnect that re-flushes from a clean state. Re-flush without a reconnect
  when nothing is outstanding. No-op while offline, paused or fully synced."
  [client ws]
  (let [repo (:repo client)
        graph-id (:graph-id client)
        *snap (:sync-progress client)]
    (clear-sync-watchdog-timer! client)
    (when-let [*timer (:sync-watchdog-timer client)]
      ;; Keep what the last connection reached, so that a recovery that
      ;; completes before the first tick on this connection (the usual case
      ;; after a forced reconnect) still counts as progress.
      (swap! *snap #(some-> % (assoc :at (common-util/time-ms))))
      (let [timer (js/setInterval
                   (fn []
                     (try
                       (when-let [current @worker-state/*db-sync-client]
                         (when (and (= repo (:repo current))
                                    (= graph-id (:graph-id current))
                                    (identical? ws (:ws current)))
                           (sync-watchdog-tick! current ws (common-util/time-ms))))
                       (catch :default e
                         (log/error :db-sync/sync-watchdog-tick-failed
                                    {:repo repo :error e}))))
                   sync-wedge-check-interval-ms)]
        (reset! *timer timer))))
  client)

(defn- stop-client!
  [client]
  (clear-stale-ws-loop-timer! client)
  (clear-sync-watchdog-timer! client)
  (sync-apply/clear-upload-response-timeout! client)
  (when-let [reconnect (:reconnect client)]
    (clear-reconnect-timer! reconnect))
  (when-let [ws (:ws client)]
    (detach-ws-handlers! ws)
    (update-online-users! client [])
    (set-ws-state! client :closed)
    (try (.close ws) (catch :default _ nil))))

(defn- active-client-for?
  [client repo graph-id]
  (when (and client (= repo (:repo client)) (= graph-id (:graph-id client)))
    (let [ws (:ws client)
          ws-ready-state (when ws (ready-state ws))]
      (contains? #{0 1} ws-ready-state))))

(defn- connect!
  [repo client url token]
  (when (:ws client)
    (stop-client! client))
  (log/info :db-sync/connect! {:repo repo
                               :token-exists? (some? (or token (auth-token)))})
  (when-let [token' (or token (auth-token))]
    (let [ws (platform/websocket-connect (platform/current) (sync-transport/append-token url token'))
          updated (assoc client :ws ws)]
      (attach-ws-handlers! repo updated ws url
                           (fn []
                             ;; A socket the wedge watchdog keeps killing
                             ;; answers fine every time. Keep its backoff and
                             ;; its error until sync moves again.
                             (when-not (wedge-limit-reached? updated)
                               (reset-reconnect! updated)
                               (sync-util/clear-last-sync-error! updated))))
      ;; Asset sync starts from the server's hello reply (handle-hello!).
      (set! (.-onopen ws)
            (fn [_]
              (touch-last-ws-message! updated)
              (set-ws-state! updated :open)
              (send! ws {:type "hello" :client repo})))
      (close-stale-ws-loop updated ws url)
      (start-sync-watchdog-loop updated ws))))

(defn stop!
  []
  (when-let [client @worker-state/*db-sync-client]
    (stop-client! client)
    (reset! worker-state/*db-sync-client nil))
  (p/resolved nil))

(declare list-remote-graphs!)

(defn- <resolve-start-graph-id
  [repo]
  (if-let [graph-id (sync-util/get-graph-id repo)]
    (p/resolved graph-id)
    (let [target-graph-name (some-> repo common-config/strip-leading-db-version-prefix)]
      (if-not (seq target-graph-name)
        (p/resolved nil)
        (p/let [remote-graphs (list-remote-graphs!)
                remote-graph-id (some (fn [{:keys [graph-name graph-id]}]
                                        (when (= target-graph-name graph-name)
                                          graph-id))
                                      remote-graphs)]
          (when (seq remote-graph-id)
            (ensure-client-graph-uuid! repo remote-graph-id)
            remote-graph-id))))))

(defn start!
  [repo]
  (let [base (ws-base-url)
        graph-id (sync-util/get-graph-id repo)
        start-target [repo graph-id]
        inflight-target @*start-inflight-target
        current @worker-state/*db-sync-client]
    (if-not (and (string? base) (seq base))
      (do
        (log/info :db-sync/start-skipped {:repo repo :graph-id graph-id :base base})
        (p/resolved nil))
      (p/let [graph-id (<resolve-start-graph-id repo)
              _ (sync-assets/resume-pending-snapshot-assets! repo graph-id)]
        (cond
          (not (seq graph-id))
          (do
            (log/info :db-sync/start-skipped {:repo repo :graph-id graph-id :base base})
            (p/resolved nil))

          (not (client-op-ready? repo))
          (do
            (log/info :db-sync/start-skipped {:repo repo :graph-id graph-id :base base :reason :client-op-not-ready})
            (p/resolved nil))

          (= start-target inflight-target)
          (p/resolved nil)

          (active-client-for? current repo graph-id)
          (do
            (broadcast-rtc-state! current)
            (sync-apply/enqueue-flush-pending! repo current)
            (p/resolved nil))

          :else
          (do
            (reset! *start-inflight-target start-target)
            (->
             (p/do!
              (stop!)
              (p/let [client (ensure-client-state! repo)
                      url (sync-transport/format-ws-url base graph-id)
                      _ (ensure-client-graph-uuid! repo graph-id)
                      connected (assoc client :graph-id graph-id)
                      token (<resolve-ws-token)
                      connected (connect! repo connected url token)]
                (reset! worker-state/*db-sync-client connected)
                nil))
             (p/finally
               (fn []
                 (when (= start-target @*start-inflight-target)
                   (reset! *start-inflight-target nil)))))))))))

(defn enqueue-local-tx!
  [repo tx-report]
  (sync-apply/enqueue-local-tx! repo tx-report))

(defn handle-local-tx!
  [repo tx-report]
  (sync-apply/handle-local-tx! repo tx-report))

(defn request-asset-download!
  [repo asset-uuid]
  (sync-apply/request-asset-download! repo asset-uuid))

(defn download-missing-assets!
  [repo graph-id]
  (sync-assets/resume-pending-snapshot-assets! repo graph-id))

(defn retry-asset-upload!
  [repo]
  (when-let [client (current-client repo)]
    (sync-assets/enqueue-asset-sync!
     repo client
     {:enqueue-asset-task-f sync-assets/enqueue-asset-task!
      :current-client-f current-client
      :broadcast-rtc-state!-f broadcast-rtc-state!
      :fail-fast-f fail-fast}))
  (p/resolved nil))

(defn rehydrate-large-titles-from-db!
  [repo graph-id]
  (sync-apply/rehydrate-large-titles-from-db! repo graph-id))

(defn upload-graph!
  [repo]
  (sync-upload/upload-graph! repo))

(defn create-remote-graph!
  [repo opts]
  (sync-upload/create-remote-graph! repo opts))

(def list-remote-graphs! sync-upload/list-remote-graphs!)

(defn stop-upload!
  [repo]
  (sync-apply/set-upload-stopped! repo true))

(defn resume-upload!
  [repo]
  (sync-apply/set-upload-stopped! repo false))

(defn upload-stopped?
  [repo]
  (sync-apply/upload-stopped? repo))
