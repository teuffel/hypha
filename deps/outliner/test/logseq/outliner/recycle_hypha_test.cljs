(ns logseq.outliner.recycle-hypha-test
  "HYPHA-PATCH-029: the recycle gc runs on each client on its own and is not
  synced. It must not remove what a live block still refers to: that would
  turn the reference into text on this client only."
  (:require [cljs.test :refer [deftest is testing]]
            [datascript.core :as d]
            [logseq.db :as ldb]
            [logseq.db.test.helper :as db-test]
            [logseq.outliner.page :as outliner-page]
            [logseq.outliner.recycle :as recycle]))

(def ^:private after-retention (* 40 24 3600 1000))

(defn- gc!
  "Runs the gc as it would run long after everything was recycled."
  [conn]
  (recycle/gc! conn {:now-ms (+ (js/Date.now) after-retention)}))

(defn- refer-to!
  "Makes `block` refer to `target` in its title, as the editor stores it."
  [conn block target]
  (ldb/transact! conn [{:db/id (:db/id block)
                        :block/title (str "see [[" (:block/uuid target) "]] here")
                        :block/refs [(:db/id target)]}]
                 {:outliner-op :save-block}))

(defn- title
  [conn block]
  (:block/title (d/entity @conn (:db/id block))))

(defn- conn-with-two-pages
  []
  (db-test/create-conn-with-blocks
   [{:page {:block/title "keep"}
     :blocks [{:block/title "quoting"}]}
    {:page {:block/title "gone"}
     :blocks [{:block/title "quoted text"}]}
    {:page {:block/title "also gone"}
     :blocks [{:block/title "nobody refers to this"}]}]))

(deftest gc-keeps-a-recycled-page-a-live-block-refers-into-test
  (let [conn (conn-with-two-pages)
        gone (ldb/get-page @conn "gone")
        also-gone (ldb/get-page @conn "also gone")
        quoted (db-test/find-block-by-content @conn "quoted text")
        quoting (db-test/find-block-by-content @conn "quoting")]
    (refer-to! conn quoting quoted)
    (let [title-with-reference (title conn quoting)]
      (is (true? (outliner-page/delete! conn (:block/uuid gone) {})))
      (is (true? (outliner-page/delete! conn (:block/uuid also-gone) {})))
      (is (= title-with-reference (title conn quoting))
          "deleting the page leaves a reference to one of its blocks alone")
      (is (true? (gc! conn)) "the page nobody refers to is removed")
      (testing "the page that is still referred to stays in the bin, whole"
        (is (some? (d/entity @conn (:db/id gone))))
        (is (some? (d/entity @conn (:db/id quoted))))
        (is (true? (ldb/recycled? (d/entity @conn (:db/id gone))))))
      (is (nil? (d/entity @conn (:db/id also-gone))))
      (is (= title-with-reference (title conn quoting))
          "and the live block keeps its reference")
      (is (nil? (gc! conn)) "nothing more to do"))))

(deftest gc-removes-the-page-once-nothing-outside-the-bin-refers-to-it-test
  (let [conn (conn-with-two-pages)
        gone (ldb/get-page @conn "gone")
        quoted (db-test/find-block-by-content @conn "quoted text")
        quoting (db-test/find-block-by-content @conn "quoting")]
    (refer-to! conn quoting quoted)
    (outliner-page/delete! conn (:block/uuid gone) {})
    (gc! conn)
    (is (some? (d/entity @conn (:db/id gone))))
    (testing "the user removes the reference"
      (ldb/transact! conn [[:db/retract (:db/id quoting) :block/refs (:db/id quoted)]
                           [:db/add (:db/id quoting) :block/title "no reference any more"]]
                     {:outliner-op :save-block})
      (is (true? (gc! conn)))
      (is (nil? (d/entity @conn (:db/id gone))))
      (is (nil? (d/entity @conn (:db/id quoted))))
      (is (= "no reference any more" (title conn quoting))))))

(deftest gc-ignores-references-from-inside-the-bin-test
  (let [conn (conn-with-two-pages)
        gone (ldb/get-page @conn "gone")
        also-gone (ldb/get-page @conn "also gone")
        quoted (db-test/find-block-by-content @conn "quoted text")
        inside (db-test/find-block-by-content @conn "nobody refers to this")]
    (refer-to! conn inside quoted)
    (outliner-page/delete! conn (:block/uuid gone) {})
    (outliner-page/delete! conn (:block/uuid also-gone) {})
    (is (true? (gc! conn)))
    (is (nil? (d/entity @conn (:db/id gone))) "a recycled block's reference keeps nothing")
    (is (nil? (d/entity @conn (:db/id also-gone))))))
