(ns frontend.handler.db-based.sync
  "DB-sync handler based on Cloudflare Durable Objects."
  (:require [clojure.string :as string]
            [frontend.config :as config]
            [frontend.context.i18n :refer [t]]
            [frontend.db.persist :as db-persist]
            [frontend.db.subs :as db-subs]
            [frontend.handler.notification :as notification]
            [frontend.handler.repo :as repo-handler]
            [frontend.handler.user :as user-handler]
            [frontend.persist-db :as persist-db]
            [frontend.state :as state]
            [frontend.util :as util]
            [lambdaisland.glogi :as log]
            [logseq.db-sync.malli-schema :as db-sync-schema]
            [promesa.core :as p]))

(defn- ws->http-base [ws-url]
  (when (string? ws-url)
    (let [base (cond
                 (string/starts-with? ws-url "wss://")
                 (str "https://" (subs ws-url (count "wss://")))

                 (string/starts-with? ws-url "ws://")
                 (str "http://" (subs ws-url (count "ws://")))

                 :else ws-url)
          base (string/replace base #"/sync/%s$" "")]
      base)))

(defn http-base []
  (or (config/db-sync-http-base)
      (ws->http-base (config/db-sync-ws-url))))

(defn- auth-headers []
  (when-let [token (state/get-auth-id-token)]
    {"authorization" (str "Bearer " token)}))

(defn- with-auth-headers [opts]
  (if-let [auth (auth-headers)]
    (assoc opts :headers (merge (or (:headers opts) {}) auth))
    opts))

(declare fetch-json)

(declare coerce-http-response)
(declare <sync-auth-state-to-db-worker!)

(defn fetch-json
  [url opts {:keys [response-schema error-schema] :or {error-schema :error}}]
  (p/let [resp (js/fetch url (clj->js (with-auth-headers opts)))
          text (.text resp)
          data (when (seq text) (js/JSON.parse text))]
    (if (.-ok resp)
      (let [body (js->clj data :keywordize-keys true)
            body (if response-schema
                   (coerce-http-response response-schema body)
                   body)]
        (if (or (nil? response-schema) body)
          body
          (throw (ex-info "db-sync invalid response"
                          {:status (.-status resp)
                           :url url
                           :body body}))))
      (let [body (when data (js->clj data :keywordize-keys true))
            body (if error-schema
                   (coerce-http-response error-schema body)
                   body)]
        (throw (ex-info "db-sync request failed"
                        {:status (.-status resp)
                         :url url
                         :body body}))))))

(def ^:private invalid-coerce ::invalid-coerce)

(defn- coerce
  [coercer value context]
  (try
    (coercer value)
    (catch :default e
      (log/error :db-sync/malli-coerce-failed (merge context {:error e :value value}))
      invalid-coerce)))

(defn- coerce-http-request [schema-key body]
  (if-let [coercer (get db-sync-schema/http-request-coercers schema-key)]
    (let [coerced (coerce coercer body {:schema schema-key :dir :request})]
      (when-not (= coerced invalid-coerce)
        coerced))
    body))

(defn- coerce-http-response [schema-key body]
  (if-let [coercer (get db-sync-schema/http-response-coercers schema-key)]
    (let [coerced (coerce coercer body {:schema schema-key :dir :response})]
      (when-not (= coerced invalid-coerce)
        coerced))
    body))

(defn- remote-graph
  [repo]
  (some #(when (= repo (:url %)) %) (state/get-rtc-graphs)))

(defn- <get-rtc-graph-uuid
  [repo]
  (p/let [graph-uuid (state/<invoke-db-worker :thread-api/get-rtc-graph-uuid repo)]
    (some-> graph-uuid str)))

;; HYPHA-PATCH-027: a local graph and a remote graph are the same graph only
;; when the local db carries the remote graph's id. The graph list and the
;; sync start match by name (url), which also holds for a local graph that
;; was never uploaded and merely shares its name with a remote one.
(defn <unbound-remote-graph
  "Resolves to the remote graph that carries `repo`'s name while the local db
  is not bound to it: its :logseq.kv/graph-uuid is missing or another
  graph's. Resolves to nil when no remote graph has that name, or when the
  local db is that graph."
  [repo]
  (if-let [remote (remote-graph repo)]
    (p/let [local-graph-uuid (<get-rtc-graph-uuid repo)]
      (when-not (and local-graph-uuid
                     (= (string/lower-case local-graph-uuid)
                        (some-> (:GraphUUID remote) str string/lower-case)))
        remote))
    (p/resolved nil)))

(defn- <get-rtc-graph-e2ee?
  [repo]
  (state/<invoke-db-worker :thread-api/get-key-value repo :logseq.kv/graph-rtc-e2ee?))

(defn- <ensure-invite-auth!
  []
  (user-handler/<ensure-id&access-token!))

(defn- <grant-graph-access-for-invite!
  [repo graph-uuid email]
  (p/let [e2ee? (when repo (<get-rtc-graph-e2ee? repo))]
    (when (and repo e2ee?)
      (state/<invoke-db-worker :thread-api/db-sync-grant-graph-access
                              repo graph-uuid email))))

(defn- should-start-rtc?
  [repo]
  (and (not (true? (:rtc/uploading? (state/get-state))))
       (let [graph (remote-graph repo)]
         (and (some? graph)
              (not= false (:graph-ready-for-use? graph))))))

(defn- normalize-graph-e2ee?
  [graph-e2ee?]
  ;; HYPHA-PATCH-008: no explicit e2ee state means not e2ee, same as the
  ;; worker's normalize-graph-e2ee? in worker/sync/upload.cljs.
  (true? graph-e2ee?))

(defn- active-graph-operation []
  (let [{:rtc/keys [downloading-graph-uuid uploading?]} (state/get-state)]
    (cond
      downloading-graph-uuid
      {:active-operation :download
       :active-graph-uuid downloading-graph-uuid}

      (true? uploading?)
      {:active-operation :upload})))

(defn- reject-graph-operation-in-progress
  [requested-operation active-operation]
  (p/rejected
   (ex-info "graph operation already in progress"
            (assoc active-operation
                   :type :db-sync/graph-operation-in-progress
                   :requested-operation requested-operation))))

(defn- <ensure-download-runtime-bound!
  "`on-created` is called with an ownership map when this call created the
  local db for `repo`."
  [repo on-created]
  (if (util/electron?)
    (p/let [_ (persist-db/<open-and-fetch-schema repo {:sync-download-graph? true
                                                     :on-created on-created})
            _ (<sync-auth-state-to-db-worker!)]
      nil)
    ;; HYPHA-PATCH-022: bind the web runtime to the download target too.
    ;; Routing :thread-api/create-or-open-db through the worker proxy
    ;; creates the shared-service for `repo` and runs the tab master
    ;; election BEFORE the worker-side download calls the raw
    ;; create-or-open-db fn (start-db!), which silently no-ops on
    ;; non-master clients. Without this, a session that never opened a
    ;; graph (Hypha onboarding skips the demo graph per Patch #14; same
    ;; for wiped-OPFS sessions) still has *master-client? = false and the
    ;; download dies at :prepare-import with :db-sync/missing-field
    ;; :datascript-conn. :sync-download-graph? true skips initial-data
    ;; seeding + migration; prepare-import! (reset? = true) unlinks and
    ;; recreates the db anyway.
    ;; db-exists checks the same pool directory create-or-open-db opens;
    ;; list-db names are decoded from directory names and do not round-trip
    ;; for every graph name.
    (p/let [existed? (state/<invoke-db-worker :thread-api/db-exists repo)
            _ (state/<invoke-db-worker :thread-api/create-or-open-db
                                       repo {:sync-download-graph? true})]
      (when-not existed?
        (on-created {:web-download-bind? true}))
      nil)))

(defn- <ensure-user-rsa-keys-on-server!
  [{:keys [server-rsa-keys-exists?]}]
  (if (not= false server-rsa-keys-exists?)
    (p/resolved nil)
    (if @state/*db-worker
      (-> (p/let [_ (<sync-auth-state-to-db-worker!)]
            (state/<invoke-db-worker :thread-api/db-sync-ensure-user-rsa-keys
                                    {:ensure-server? true
                                     :server-rsa-keys-exists? false}))
          (p/catch (fn [error]
                     (log/error :db-sync/ensure-user-rsa-keys-failed
                                {:error error
                                 :reason :server-rsa-keys-missing})
                     nil)))
      (do
        (log/warn :db-sync/ensure-user-rsa-keys-skipped
                  {:reason :db-worker-not-ready
                   :server-rsa-keys-exists? server-rsa-keys-exists?})
        (p/resolved nil)))))

(defn- <wait-for-db-worker-ready!
  []
  (if @state/*db-worker
    (p/resolved true)
    (let [ready (p/deferred)
          watch-key (keyword "frontend.handler.db-based.sync"
                             (str "wait-db-worker-ready-" (random-uuid)))]
      (add-watch state/*db-worker watch-key
                 (fn [_ _ _ worker]
                   (when worker
                     (remove-watch state/*db-worker watch-key)
                     (p/resolve! ready true))))
      ;; If worker becomes ready between the initial check and add-watch.
      (when @state/*db-worker
        (remove-watch state/*db-worker watch-key)
        (p/resolve! ready true))
      ready)))

(defn <rtc-stop!
  []
  (if @state/*db-worker
    (do
      (log/info :db-sync/stop true)
      (state/<invoke-db-worker :thread-api/db-sync-stop))
    (do
      (log/info :db-sync/stop-skipped {:reason :db-worker-not-ready})
      (p/resolved nil))))

(defn- sync-app-state-payload
  []
  (let [payload (select-keys (state/get-state) [:git/current-repo :config
                                                 :auth/id-token :auth/access-token :auth/refresh-token
                                                 :auth/oauth-token-url :auth/oauth-domain :auth/oauth-client-id
                                                 :user/info])]
    (cond-> (if (nil? (:git/current-repo payload))
              (dissoc payload :git/current-repo)
              payload)
      (seq config/OAUTH-DOMAIN)
      (assoc :auth/oauth-domain config/OAUTH-DOMAIN)

      (seq config/COGNITO-CLIENT-ID)
      (assoc :auth/oauth-client-id config/COGNITO-CLIENT-ID))))

(defn- <sync-auth-state-to-db-worker!
  []
  (p/let [_ (user-handler/<ensure-id&access-token!)
          payload (sync-app-state-payload)]
    (state/<invoke-db-worker :thread-api/sync-app-state payload)))

(defn <rtc-start!
  [repo & {:keys [stop-before-start?]}]
  (p/let [_ (<wait-for-db-worker-ready!)
          start? (should-start-rtc? repo)
          ;; HYPHA-PATCH-027: the worker resolves a graph without an id by
          ;; name. A local graph that only shares its name with a remote
          ;; one would be bound to it and, when it was created for sync
          ;; (local-tx 0), pull and push against the foreign graph.
          unbound-remote (when start? (<unbound-remote-graph repo))]
    (cond
      (not start?)
      (do
        (log/info :db-sync/skip-start {:repo repo :reason :graph-not-in-remote-list
                                       :remote-graphs-loading? (:rtc/loading-graphs? (state/get-state))})
        (<rtc-stop!))

      unbound-remote
      (do
        (log/info :db-sync/skip-start {:repo repo :reason :local-graph-not-bound-to-remote
                                       :remote-graph-uuid (:GraphUUID unbound-remote)})
        (<rtc-stop!))

      :else
      (do
        (log/info :db-sync/start {:repo repo :stop-before-start? stop-before-start?})
        ;; A manual force-resync passes :stop-before-start? true so the worker
        ;; drops the existing client first; otherwise start! short-circuits via
        ;; active-client-for? (WS in CONNECTING/OPEN) and never reconnects.
        (p/let [_ (when stop-before-start? (<rtc-stop!))
                _ (<sync-auth-state-to-db-worker!)]
          (state/<invoke-db-worker :thread-api/db-sync-start repo))))))

(defonce ^:private debounced-update-presence
  (util/debounce
   (fn [editing-block-uuid]
     (state/<invoke-db-worker :thread-api/db-sync-update-presence editing-block-uuid))
   1000))

(defn <rtc-update-presence!
  [editing-block-uuid]
  (debounced-update-presence editing-block-uuid))

(defn <rtc-get-users-info
  ([] (<rtc-get-users-info false))
  ([force?]
   (let [repo (state/get-current-repo)]
     (p/let [graph-uuid (<get-rtc-graph-uuid repo)]
       (when graph-uuid
         (let [base (http-base)
               users-info (state/get-state :rtc/users-info)
               cached-users (get users-info repo)]
           (cond
             (and (not force?) (contains? users-info repo))
             (p/resolved cached-users)

             base
             (p/let [_ (user-handler/<ensure-id&access-token!)
                     resp (fetch-json (str base "/graphs/" graph-uuid "/members")
                                      {:method "GET"}
                                      {:response-schema :graph-members/list})
                     members (:members resp)
                     users (mapv (fn [{:keys [user-id role email username]}]
                                   (let [name (or username email user-id)
                                         user-type (some-> role keyword)]
                                     (cond-> {:user/uuid user-id
                                              :user/name name
                                              :graph<->user/user-type user-type}
                                       (string? email) (assoc :user/email email))))
                                 members)]
               (state/set-state! :rtc/users-info users :nested-path repo)
               users)

             :else
             (p/resolved nil))))))))

(defn <rtc-create-graph!
  ([repo]
   (<rtc-create-graph! repo true true))
  ([repo graph-e2ee?]
   (<rtc-create-graph! repo graph-e2ee? true))
  ([repo graph-e2ee? graph-ready-for-use?]
   (state/<invoke-db-worker :thread-api/db-sync-create-remote-graph
                           repo graph-e2ee? graph-ready-for-use?)))

(defn <rtc-delete-graph!
  [graph-uuid _schema-version]
  (let [base (http-base)]
    (if (and graph-uuid base)
      (p/let [_ (user-handler/<ensure-id&access-token!)]
        (fetch-json (str base "/graphs/" graph-uuid)
                    {:method "DELETE"}
                    {:response-schema :graphs/delete}))
      (p/rejected (ex-info "db-sync missing graph id"
                           {:type :db-sync/invalid-graph
                            :graph-uuid graph-uuid
                            :base base})))))

(defn <rtc-download-graph!
  ([graph-name graph-uuid]
   (<rtc-download-graph! graph-name graph-uuid true))
  ([graph-name graph-uuid graph-e2ee?]
   (if-let [operation (active-graph-operation)]
     (reject-graph-operation-in-progress :download operation)
     (do
       (state/set-state! :rtc/downloading-graph-uuid graph-uuid)
       (state/pub-event!
        [:rtc/log {:type :rtc.log/download
                   :sub-type :download-progress
                   :graph-uuid graph-uuid
                   :message "Preparing graph snapshot download"}])
       (let [graph-e2ee? (normalize-graph-e2ee? graph-e2ee?)
             base (http-base)
             graph (str config/db-version-prefix graph-name)
             ownership (volatile! nil)]
         (-> (if (and graph-uuid base)
               (p/let [_ (user-handler/<ensure-id&access-token!)
                       _ (<ensure-download-runtime-bound! graph #(vreset! ownership %))
                       _ (state/<invoke-db-worker :thread-api/db-sync-download-graph-by-id
                                                 graph graph-uuid graph-e2ee?)
                       _ (vreset! ownership nil)]
                 ;; Keep this in a regular do so p/let only awaits the snapshot.
                 (do
                   (when (util/electron?)
                     (-> (p/do! (state/<invoke-db-worker :thread-api/db-sync-download-missing-assets
                                                        graph graph-uuid))
                         (p/catch (fn [error]
                                    (log/warn :db-sync/background-asset-download-failed
                                              {:repo graph :error error})))))
                   true))
               (p/rejected (ex-info "db-sync missing graph info"
                                    {:type :db-sync/invalid-graph
                                     :graph-uuid graph-uuid
                                     :base base})))
             (p/catch
              (fn [error]
                (p/let [_ (when-let [created @ownership]
                            (-> (if (:web-download-bind? created)
                                  ;; HYPHA-PATCH-022: the web bind created
                                  ;; the db only for this download. Don't
                                  ;; leave an empty graph with the remote's
                                  ;; name behind.
                                  (state/<invoke-db-worker :thread-api/unsafe-unlink-db graph)
                                  (p/do!
                                   (db-persist/delete-graph! graph created)
                                   (when-let [current (state/get-current-repo)]
                                     (state/pub-event! [:graph/switch current]))))
                                (p/catch (fn [cleanup-error]
                                           (log/error :db-sync/failed-download-cleanup
                                                      {:repo graph :error cleanup-error})))))]
                  (throw error))))
             (p/finally
               (fn []
                 (state/set-state! :rtc/downloading-graph-uuid nil)))))))))

(defn- remote-graph-list
  [graphs]
  (mapv (fn [graph]
          (let [graph-e2ee? (if (contains? graph :graph-e2ee?)
                              (normalize-graph-e2ee? (:graph-e2ee? graph))
                              true)
                graph-ready-for-use? (not= false (:graph-ready-for-use? graph))]
            (merge
             {:url (str config/db-version-prefix (:graph-name graph))
              :GraphName (:graph-name graph)
              :GraphSchemaVersion (:schema-version graph)
              :GraphUUID (:graph-id graph)
              :rtc-graph? true
              :graph-e2ee? graph-e2ee?
              :graph-ready-for-use? graph-ready-for-use?
              :graph<->user-user-type (:role graph)
              :graph<->user-grant-by-user (:invited-by graph)}
             (dissoc graph :graph-id :graph-name :schema-version :role :invited-by :graph-ready-for-use?))))
        graphs))

(defn <get-remote-graphs
  []
  (let [base (http-base)
        session (state/get-state :auth/graph-session)
        current-session? #(= session (state/get-state :auth/graph-session))]
    (if (and base session)
      (do
        (state/set-state! :rtc/loading-graphs? true)
        (-> (p/let [_ (user-handler/<ensure-id&access-token!)
                    resp (when (current-session?)
                           (fetch-json (str base "/graphs")
                                       {:method "GET"}
                                       {:response-schema :graphs/list}))
                    _ (when (current-session?)
                        (<ensure-user-rsa-keys-on-server! {:server-rsa-keys-exists?
                                                           (:user-rsa-keys-exists? resp)}))]
              (if (current-session?)
                (let [graphs (remote-graph-list (:graphs resp))]
                  (state/set-state! :rtc/graphs graphs)
                  (repo-handler/refresh-repos!)
                  graphs)
                []))
            (p/finally
              (fn []
                (when (current-session?)
                  (state/set-state! :rtc/loading-graphs? false))))))
      (p/resolved []))))

(def ^:private personal-access-tokens-path "/api/v1/personal-access-tokens")

(defn <personal-access-tokens
  []
  (p/let [_ (user-handler/<ensure-id&access-token!)]
    (fetch-json (str (http-base) personal-access-tokens-path)
                {:method "GET"}
                {})))

(defn <create-personal-access-token!
  [request]
  (p/let [_ (user-handler/<ensure-id&access-token!)]
    (fetch-json (str (http-base) personal-access-tokens-path)
                {:method "POST"
                 :headers {"content-type" "application/json"}
                 :body (js/JSON.stringify (clj->js request))}
                {})))

(defn <revoke-personal-access-token!
  [token-id]
  (p/let [_ (user-handler/<ensure-id&access-token!)]
    (fetch-json (str (http-base) personal-access-tokens-path "/" token-id)
                {:method "DELETE"}
                {})))

(defn <rtc-invite-email
  [graph-uuid email]
  (let [base (http-base)
        graph-uuid (str graph-uuid)]
    (if (and base (string? graph-uuid) (string? email))
      (->
       (p/let [_ (<ensure-invite-auth!)
               body (coerce-http-request :graph-members/create
                                         {:email email
                                          :role "member"})
               _ (when (nil? body)
                   (throw (ex-info "db-sync invalid invite body"
                                   {:graph-uuid graph-uuid
                                    :email email})))
               _ (fetch-json (str base "/graphs/" graph-uuid "/members")
                             {:method "POST"
                              :headers {"content-type" "application/json"}
                              :body (js/JSON.stringify (clj->js body))}
                             {:response-schema :graph-members/create})
               repo (state/get-current-repo)
               _ (<grant-graph-access-for-invite! repo graph-uuid email)
               _ (<rtc-get-users-info true)]
         (notification/show! (t :sync/invitation-sent) :success))
       (p/catch (fn [e]
                  (if (= "user not found" (get-in (ex-data e) [:body :error]))
                    (notification/show! (t :sync/user-doesnt-exist-yet) :warning)
                    (do
                      (notification/show! (t :sync/something-wrong) :error)
                      (log/error :db-sync/invite-email-failed
                                 {:error e
                                  :graph-uuid graph-uuid
                                  :email email}))))))
      (p/rejected (ex-info "db-sync missing invite info"
                           {:type :db-sync/invalid-invite
                            :graph-uuid graph-uuid
                            :email email
                            :base base})))))

(defn <rtc-remove-member!
  [graph-uuid member-id]
  (let [base (http-base)
        graph-uuid (some-> graph-uuid str)
        member-id (some-> member-id str)]
    (if (and base (string? graph-uuid) (string? member-id))
      (p/let [_ (user-handler/<ensure-id&access-token!)]
        (fetch-json (str base "/graphs/" graph-uuid "/members/" member-id)
                    {:method "DELETE"}
                    {:response-schema :graph-members/delete}))
      (p/rejected (ex-info "db-sync missing member info"
                           {:type :db-sync/invalid-member
                            :graph-uuid graph-uuid
                            :member-id member-id
                            :base base})))))

(defn <rtc-leave-graph!
  [graph-uuid]
  (if-let [member-id (user-handler/user-uuid)]
    (<rtc-remove-member! graph-uuid member-id)
    (p/rejected (ex-info "db-sync missing user id"
                         {:type :db-sync/invalid-member
                          :graph-uuid graph-uuid}))))

(defn <rtc-upload-graph!
  [repo _graph-e2ee?]
  (if-let [operation (active-graph-operation)]
    (reject-graph-operation-in-progress :upload operation)
    (do
      (state/set-state! :rtc/uploading? true)
      (-> (p/let [_ (<sync-auth-state-to-db-worker!)
                  _ (state/<invoke-db-worker :thread-api/db-sync-upload-graph repo)
                  _ (<get-remote-graphs)
                  _ (state/set-state! :rtc/uploading? false)
                  _ (<rtc-start! repo)]
            true)
          ;; HYPHA-PATCH-007: surface upload failures as a user notification.
          ;; Without this catch, every rejected promise in the chain (worker
          ;; reports `:db-sync/missing-datascript-conn`, server returns 4xx,
          ;; HTTP-base config missing, …) propagates as an "Uncaught (in
          ;; promise)" line that only DevTools-aware users notice. The
          ;; upload spinner clears via p/finally, so the UI looks identical
          ;; to success. Phase 1.6 V10 turned this up as the cause of
          ;; "Cloud icon clicked, spinner blinked, nothing synced" reports.
          ;;
          ;; HYPHA-PATCH-013: when the failure is a name collision
          ;; (`:db-sync/graph-already-exists`), instead of a dead-end
          ;; error toast pub the [:rtc/graph-already-exists-resolve] event
          ;; which opens a dialog letting the user replace this local graph
          ;; with the remote one that owns the name.
          (p/catch (fn [e]
                     (let [data (ex-data e)]
                       (log/error :db-sync/upload-graph-failed
                                  {:repo repo :error e})
                       (if (= :db-sync/graph-already-exists (:code data))
                         (state/pub-event!
                          [:rtc/graph-already-exists-resolve
                           (assoc data :repo repo)])
                         (notification/show!
                          (t :graph/upload-failed
                             (or (some-> e ex-message)
                                 (str e)))
                          :error))
                       (p/rejected e))))
          (p/finally
            (fn []
              (state/set-state! :rtc/uploading? false)))))))

;; The worker's download error names the stage it failed in. From
;; :prepare-import on the local db is closed, unlinked and recreated empty.
(defn- local-db-replaced?
  [download-error]
  (contains? #{:prepare-import :finalize-import} (:stage (ex-data download-error))))

(defn- <remove-half-replaced-graph!
  "A take-over failed after the local db was already replaced. What is left
  is an empty or partial db under the old name, while the window still shows
  the old content. Remove the rest and close the graph in this window; the
  remote graph stays in the graph list and can be downloaded from there."
  [repo]
  (-> (p/do!
       (repo-handler/remove-repo! {:url repo} :switch-graph? false)
       (when (= repo (state/get-current-repo))
         (state/set-current-repo! nil)
         (db-subs/reset-graph! nil))
       (repo-handler/refresh-repos!))
      (p/catch (fn [error]
                 (log/error :db-sync/remove-half-replaced-graph-failed
                            {:repo repo :error error})))))

;; HYPHA-PATCH-013: resolve a name collision by taking over the remote
;; graph. Triggered from the name-collision resolve dialog. The download
;; replaces the same-named local db with the server state.
;;
;; When the download fails after it replaced the local db, the rejection
;; carries :local-graph-removed? true.
(defn <rtc-replace-local-with-remote!
  [repo graph-name remote-graph-id remote-graph-e2ee?]
  (p/let [_ (-> (<rtc-download-graph! graph-name remote-graph-id (boolean remote-graph-e2ee?))
                (p/catch (fn [error]
                           (if (local-db-replaced? error)
                             (p/let [_ (<remove-half-replaced-graph! repo)]
                               (throw (ex-info (ex-message error)
                                               (assoc (ex-data error) :local-graph-removed? true)
                                               error)))
                             (throw error)))))
          ;; The renderer still holds the replaced graph: switch first, so a
          ;; failing graph list does not leave it on stale content.
          ;; pub-event! resolves with the handler's promise as its value, so
          ;; bind it again to wait for the switch.
          switch (state/pub-event! [:graph/switch repo {:rtc-download? true}])
          _ switch
          _ (<get-remote-graphs)]
    (<rtc-start! repo)))

(defn <rtc-create-graph-and-start-sync!
  [repo graph-e2ee?]
  (p/let [graph-id (<rtc-create-graph! repo graph-e2ee? true)]
    (when (nil? graph-id)
      (throw (ex-info "graph id doesn't exist when creating remote graph" {:repo repo})))
    (p/do!
     (<get-remote-graphs)
     (<rtc-start! repo))))
