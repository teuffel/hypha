(ns frontend.components.graph-rebind
  "HYPHA-PATCH-013: name-collision resolve dialog.

  Opens when a user tries to upload a local-only graph whose name is
  already taken by a remote graph (typically because they signed into a
  fresh browser, created/imported a local copy, and tried to push it
  back to a cloud server that already has it). Offers a single action —
  take over the existing remote graph — plus cancel. The remote graph is
  downloaded and replaces the same-named local db; local data that was
  never synced is lost, which the dialog says explicitly.

  HYPHA-PATCH-014: `connect-remote-graph-button` opens the same dialog
  from the header, for the open graph, as soon as the collision exists.

  Lives in its own namespace to keep `components/repo.cljs` from
  growing further and to make the patch surface clear."
  (:require [clojure.string :as string]
            [frontend.config :as config]
            [frontend.context.i18n :refer [t]]
            [frontend.handler.db-based.sync :as rtc-handler]
            [frontend.handler.notification :as notification]
            [frontend.handler.route :as route-handler]
            [frontend.rfx :as rfx]
            [frontend.state :as state]
            [frontend.ui :as ui]
            [lambdaisland.glogi :as log]
            [logseq.shui.hooks :as hooks]
            [logseq.shui.ui :as shui]
            [promesa.core :as p]
            [io.factorhouse.hsx.core :as hsx]))

(defn- format-remote-updated-at
  [updated-at]
  (when (number? updated-at)
    (try
      (.toLocaleString (js/Date. updated-at))
      (catch :default _ nil))))

(defn- short-graph-id
  [graph-id]
  (when (string? graph-id)
    (subs graph-id 0 (min 8 (count graph-id)))))

(def dialog-id :hypha-graph-rebind)

(hsx/defc graph-already-exists-dialog
  [{:keys [repo graph-name remote-graph-id remote-graph-e2ee? remote-updated-at]}]
  (let [updated-at-str (format-remote-updated-at remote-updated-at)
        short-id (short-graph-id remote-graph-id)
        ;; The dialog stays open, and its overlay blocks the editor, until
        ;; the take-over is done: the local graph is being replaced, and an
        ;; edit made meanwhile would land in the new db.
        [replacing? set-replacing!] (hooks/use-state false)]
    [:div.p-2.flex.flex-col.gap-4
     [:div.text-xl.font-medium (t :graph.rebind/title)]
     [:div.text-sm.opacity-80 (t :graph.rebind/desc graph-name)]
     [:div.text-xs.opacity-70.flex.flex-col.gap-1.bg-gray-02.rounded.p-2
      [:div (str (t :graph.rebind/remote-id-label) " " (or short-id "—") "…")]
      (when updated-at-str
        [:div (str (t :graph.rebind/remote-updated-at-label) " " updated-at-str)])
      [:div (str (t :graph.rebind/remote-e2ee-label) " "
                 (if remote-graph-e2ee?
                   (t :graph.rebind/remote-e2ee-on)
                   (t :graph.rebind/remote-e2ee-off)))]]
     [:div.flex.flex-row.gap-2.justify-end
      (shui/button
       {:variant :outline
        :disabled replacing?
        :on-click #(shui/dialog-close! dialog-id)}
       (t :ui/cancel))
      (shui/button
       {:variant :default
        :disabled replacing?
        :on-click
        (fn []
          (set-replacing! true)
          (-> (rtc-handler/<rtc-replace-local-with-remote!
               repo graph-name remote-graph-id remote-graph-e2ee?)
              (p/then (fn [_]
                        (notification/show!
                         (t :graph.rebind/success graph-name)
                         :success)))
              (p/catch (fn [e]
                         (log/error :graph.rebind/failed
                                    {:repo repo
                                     :remote-graph-id remote-graph-id
                                     :error e})
                         (let [reason (or (some-> e ex-message)
                                          (str e))]
                           (if (:local-graph-removed? (ex-data e))
                             ;; The local db was already replaced when the
                             ;; download failed, and is gone. The remote
                             ;; graph is in the list, ready to download.
                             (do
                               (notification/show!
                                (t :graph.rebind/error-local-removed reason)
                                :error)
                               (route-handler/redirect-to-all-graphs))
                             (notification/show!
                              (t :graph.rebind/error reason)
                              :error)))))
              (p/finally (fn []
                           (shui/dialog-close! dialog-id)))))}
       (when replacing? (ui/loading nil))
       (t :graph.rebind/connect-action))]
     (when (and (string? remote-graph-id)
                (not (string/blank? remote-graph-id)))
       [:div.text-xs.opacity-50 (t :graph.rebind/footer-hint)])]))

(defn- use-unbound-remote-graph
  "The remote graph that carries `repo`'s name while the local db is not
  bound to it, or nil. Asked once the graph is open, and again whenever the
  remote list changes and after an upload or download: both end with the
  local db bound."
  [repo]
  (let [rtc-graphs (rfx/use-sub [:rtc/graphs])
        downloading? (boolean (rfx/use-sub [:rtc/downloading-graph-uuid]))
        uploading? (boolean (rfx/use-sub [:rtc/uploading?]))
        ;; The worker answers "no graph id" while the graph is not open yet,
        ;; which would flag every synced graph. :db/restoring? is nil before
        ;; the first restore and false once it is done.
        restored? (false? (rfx/use-sub [:db/restoring?]))
        db-worker-ready? (hooks/use-atom-value state/db-worker-ready?)
        [remote set-remote!] (hooks/use-state nil)]
    (hooks/use-effect!
     (fn []
       (set-remote! nil)
       (when (and repo db-worker-ready? restored? (not downloading?) (not uploading?))
         (let [cancelled? (atom false)]
           (-> (rtc-handler/<unbound-remote-graph repo)
               (p/then (fn [remote']
                         (when-not @cancelled?
                           (set-remote! remote'))))
               (p/catch (fn [e]
                          (log/error :graph.rebind/check-failed {:repo repo :error e}))))
           #(reset! cancelled? true))))
     [repo rtc-graphs db-worker-ready? restored? downloading? uploading?])
    remote))

(hsx/defc connect-remote-graph-button
  "HYPHA-PATCH-014: header button for an open graph that shares its name
  with a remote graph without being that graph. Such a graph is not synced
  (see `<rtc-start!`) and cannot be uploaded under its name; the button
  opens the resolve dialog."
  [repo]
  (when-let [{:keys [GraphUUID graph-e2ee? updated-at]} (use-unbound-remote-graph repo)]
    (ui/tooltip
     (shui/button-ghost-icon :cloud-off
                             {:class "hypha-graph-rebind-btn text-warning"
                              :on-click #(state/pub-event!
                                          [:rtc/graph-already-exists-resolve
                                           {:repo repo
                                            :graph-name (config/db-graph-name repo)
                                            :remote-graph-id GraphUUID
                                            :remote-graph-e2ee? graph-e2ee?
                                            :remote-updated-at updated-at}])})
     (t :graph.rebind/not-connected)
     {:trigger-props {:as-child true}})))

