(ns frontend.handler.events.rtc-test
  "HYPHA-PATCH-013: the name-collision resolve dialog blocks the editor while
  the local graph is replaced, so nothing but its own buttons may close it."
  (:require [cljs.test :refer [deftest is testing use-fixtures]]
            [frontend.components.graph-rebind :as graph-rebind]
            [frontend.handler.events :as events]
            [frontend.handler.events.rtc]
            [logseq.shui.dialog.core :as shui-dialog]
            [logseq.shui.ui :as shui]))

(defn- forget-dialogs!
  "A closed dialog stays registered until its component unmounts, which
  never happens here."
  []
  (reset! @#'shui-dialog/*dialogs []))

(use-fixtures :each {:before forget-dialogs! :after forget-dialogs!})

(defn- handle!
  [event]
  ((get @@#'events/event-definitions (first event)) event))

(defn- request-e2ee-password!
  []
  ;; The test build loads the mobile app, which replaces shui/popup-hide!
  ;; with a version that needs its router.
  (with-redefs [shui/popup-hide! (fn [& _] nil)]
    (-> (handle! [:rtc/request-e2ee-password {:reason :decrypt-user-rsa-private-key}])
        (.catch (fn [_] nil)))))

(defn- open-resolve-dialog!
  []
  (handle! [:rtc/graph-already-exists-resolve
            {:repo "logseq_db_foo"
             :graph-name "foo"
             :remote-graph-id "11111111-1111-1111-1111-111111111111"
             :remote-graph-e2ee? true}]))

(defn- open-dialog-ids
  []
  (->> @@#'shui-dialog/*dialogs (filter :open?) (mapv :id)))

(defn- fake-open-change-event
  [reason]
  (let [native #js {:defaultPrevented false}
        details #js {:reason reason :event native}]
    (set! (.-preventDefault native) (fn [] (set! (.-defaultPrevented native) true)))
    (set! (.-cancel details) (fn [] nil))
    details))

(deftest resolve-dialog-has-no-way-out-but-its-buttons-test
  (open-resolve-dialog!)
  (let [[_ config] (shui-dialog/get-dialog graph-rebind/dialog-id)]
    (testing "no X in the corner: it stayed clickable while the graph was replaced"
      (is (false? (:close-btn? config))))
    (testing "escape and a click outside do not close it"
      (doseq [reason ["escape-key" "outside-press"]]
        (#'shui-dialog/on-root-open-change config false (fake-open-change-event reason))
        (is (= [graph-rebind/dialog-id] (open-dialog-ids)) reason)))))

(deftest e2ee-password-request-keeps-the-resolve-dialog-open-test
  (testing "the take-over of an encrypted graph asks for the password before
            the local db is replaced; the resolve dialog stays underneath"
    (open-resolve-dialog!)
    (request-e2ee-password!)
    (is (= graph-rebind/dialog-id (first (open-dialog-ids))))
    (is (= 2 (count (open-dialog-ids))) "the password dialog opened on top")))

(deftest e2ee-password-request-still-closes-other-dialogs-test
  (shui-dialog/open! [:div "some dialog"] {:id :some-other-dialog})
  (request-e2ee-password!)
  (is (not-any? #{:some-other-dialog} (open-dialog-ids)))
  (is (= 1 (count (open-dialog-ids)))))
