(ns frontend.hypha.editor-bar
  "HYPHA-PATCH-030: outdent/indent buttons for the web app on a phone.

  Upstream's editor toolbar (`mobile.components.editor-toolbar`) is drawn by
  the native apps. Hypha on a phone is the web app, where a touch keyboard
  has no Tab key, so a block could not be indented at all.

  The bar sits on top of the on-screen keyboard. The keyboard shrinks the
  visual viewport but not the layout viewport, so `bottom: 0` would end up
  behind it; the gap between the two is the bar's offset."
  (:require [frontend.context.i18n :refer [t]]
            [frontend.handler.editor :as editor-handler]
            [frontend.mobile.util :as mobile-util]
            [frontend.rfx :as rfx]
            [frontend.ui :as ui]
            [frontend.util :as util]
            [io.factorhouse.hsx.core :as hsx]
            [logseq.shui.hooks :as hooks]))

(defn- keyboard-inset
  "Pixels of the layout viewport's bottom edge the on-screen keyboard covers."
  []
  (let [^js vv js/window.visualViewport]
    (max 0 (- js/window.innerHeight (.-height vv) (.-offsetTop vv)))))

(hsx/defc ^:private bar-button
  [indent?]
  [:button.flex.items-center.justify-center.w-12.h-10.rounded
   {:aria-label (if indent? (t :mobile.toolbar/indent) (t :mobile.toolbar/outdent))
    ;; pointerdown, default prevented: a click would first move the focus off
    ;; the block, which ends editing and closes the keyboard.
    :on-pointer-down (fn [e]
                       (util/stop e)
                       (editor-handler/indent-outdent indent?))}
   (ui/icon (if indent? "indent-increase" "indent-decrease") {:size 24})])

(hsx/defc ^:private bar
  []
  (let [[inset set-inset!] (hooks/use-state (keyboard-inset))]
    (hooks/use-effect!
     (fn []
       (let [^js vv js/window.visualViewport
             update! #(set-inset! (keyboard-inset))]
         (.addEventListener vv "resize" update!)
         (.addEventListener vv "scroll" update!)
         #(do (.removeEventListener vv "resize" update!)
              (.removeEventListener vv "scroll" update!))))
     [])
    [:div.hypha-editor-bar.fixed.left-0.right-0.flex.justify-end.gap-1.px-2.py-1.border-t
     {:style {:bottom inset
              :z-index 50
              :background-color "var(--ls-primary-background-color)"}}
     (bar-button false)
     (bar-button true)]))

(hsx/defc editor-bar
  []
  (let [editing? (seq (rfx/use-sub [:editor/editing?]))]
    (when (and editing?
               (util/mobile?)
               (not (mobile-util/native-platform?)))
      (bar))))
