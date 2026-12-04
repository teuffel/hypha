(ns frontend.hypha.login
  "Hypha access-code login modal.

  Opened by Patch #1 in `frontend.handler.events.ui` when `:user/login` is
  dispatched in Hypha mode. Replaces the Cognito modal from
  `frontend.components.user.login` for self-hosted setups.

  Flow:
    - User types the access code into a single input.
    - Submit → POST /auth/login with `{ \"code\": <code> }`.
    - 200 → store the returned JWT in memory via
      `frontend.hypha.init/set-hypha-id-token!`, close the modal.
    - 401 → show an inline error, keep the modal open.
    - 429 → too many wrong codes; show how long to wait.
    - Network/other → show an inline error, keep the modal open.

  See `docs/hypha/phase-1-plan.md` section 4.6 step 1."
  (:require [cljs-http.client :as http]
            [cljs.core.async :refer [<! go]]
            [clojure.string :as string]
            [frontend.context.i18n :refer [t]]
            [frontend.hypha.init :as hypha-init]
            [io.factorhouse.hsx.core :as hsx]
            [logseq.shui.hooks :as hooks]
            [logseq.shui.ui :as shui]))

(defn- <login
  "POST /auth/login with the supplied access code. Returns the cljs-http
   response map."
  [code]
  (http/post "/auth/login"
             {:json-params {:code code}
              :with-credentials? true}))

(def ^:private login-modal-id :hypha-login)

(hsx/defc modal-inner
  []
  (let [[code set-code!] (hooks/use-state "")
        [code-visible? set-code-visible!] (hooks/use-state false)
        [error set-error!] (hooks/use-state nil)
        [submitting? set-submitting!] (hooks/use-state false)
        submit!
        (fn submit! []
          (when-not (or submitting? (string/blank? code))
            (set-submitting! true)
            (set-error! nil)
            (go
              (let [resp (<! (<login code))]
                (set-submitting! false)
                (cond
                  (= 200 (:status resp))
                  (when-let [id-token (get-in resp [:body :id-token])]
                    (hypha-init/set-hypha-id-token! id-token)
                    (shui/dialog-close! login-modal-id))

                  (= 401 (:status resp))
                  (set-error! (t :hypha.login/invalid-code))

                  (= 429 (:status resp))
                  (set-error! (t :hypha.login/too-many-attempts
                                 (get-in resp [:body :retry-after])))

                  :else
                  (set-error! (t :hypha.login/network-error)))))))]
    [:form.cp__hypha-login.flex.flex-col.gap-3.p-2
     {:on-submit (fn [e]
                   (.preventDefault e)
                   (submit!))}
     [:div.relative
      (shui/input
       {:type (if code-visible? "text" "password")
        :class "pr-9"
        :autoFocus true
        :disabled submitting?
        :value code
        :on-change #(set-code! (.. % -target -value))
        :placeholder (t :hypha.login/access-code-placeholder)})
      (let [label (t (if code-visible?
                       :hypha.login/hide-access-code
                       :hypha.login/show-access-code))]
        (shui/button
         {:type "button"
          :variant :ghost
          :size :icon
          :class "absolute right-1 top-1/2 h-7 w-7 -translate-y-1/2 opacity-70 hover:opacity-100"
          :title label
          :aria-label label
          :aria-pressed code-visible?
          ;; Keep the focus in the input, so typing continues after a click.
          :on-pointer-down #(.preventDefault %)
          :on-click #(set-code-visible! (not code-visible?))}
         (shui/tabler-icon (if code-visible? "eye-off" "eye") {:size 16})))]
     (when error
       [:div.text-sm.text-error error])
     (shui/button
      {:type "submit"
       :disabled (or submitting? (string/blank? code))}
      (t :ui/login))]))

(defn open-login-modal!
  "Public entry point invoked by Patch #1.

  Every caller that finds the session gone asks for the login (sync start,
  graph list, member list, ...), often several at once. Open one dialog."
  []
  (when-not (shui/dialog-get login-modal-id)
    (shui/dialog-open!
     (fn [_close] (modal-inner))
     {:id login-modal-id
      :close #(shui/dialog-close! login-modal-id)
      :label :hypha-login
      :title (t :ui/login)})))
