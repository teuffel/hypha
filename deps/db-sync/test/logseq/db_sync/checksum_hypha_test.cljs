(ns logseq.db-sync.checksum-hypha-test
  "HYPHA: the checksum has to come out the same on client and server although
  they do not hold the same datoms: offloaded titles, and a recycle bin that
  each client empties on its own."
  (:require ["better-sqlite3" :as sqlite3]
            [cljs.test :refer [async deftest is testing]]
            [clojure.string :as string]
            [datascript.core :as d]
            [logseq.common.config :as common-config]
            [logseq.db :as ldb]
            [logseq.db-sync.checksum :as checksum]
            [logseq.db-sync.storage :as storage]
            [logseq.db-sync.test-sql :as test-sql]
            [logseq.db-sync.worker.handler.sync :as sync-handler]
            [logseq.db.frontend.schema :as db-schema]
            [logseq.db.test.helper :as db-test]
            [logseq.outliner.page :as outliner-page]
            [logseq.outliner.recycle :as recycle]
            [promesa.core :as p]))

(def ^:private month-ms (* 31 24 3600 1000))

(defn- track-checksum!
  "Keeps the checksum of conn incrementally, as client and server do, and
  checks after every transaction that it equals a full recompute."
  [conn]
  (let [*checksum (atom (checksum/recompute-checksum @conn))]
    (d/listen! conn ::track-checksum
               (fn [{:keys [db-after tx-meta] :as tx-report}]
                 (let [incremental (checksum/update-checksum @*checksum tx-report)]
                   (is (= (checksum/recompute-checksum db-after) incremental)
                       (str "incremental = recompute after " (:outliner-op tx-meta)))
                   (reset! *checksum incremental))))
    *checksum))

(defn- block-count
  [db]
  (count (d/datoms db :avet :block/uuid)))

(defn- utf8-bytes
  [s]
  (.-length (.encode (js/TextEncoder.) s)))

;; ---------------------------------------------------------------------------
;; Large titles

(deftest large-title-limit-is-counted-in-utf8-bytes-test
  (let [limit checksum/large-title-byte-limit]
    (testing "ascii: one byte per character"
      (is (false? (checksum/large-title? (apply str (repeat limit "a")))))
      (is (true? (checksum/large-title? (apply str (repeat (inc limit) "a"))))))
    (testing "three-byte characters cross the limit long before the length does"
      (let [below (apply str (repeat 1365 "€"))
            above (apply str (repeat 1366 "€"))]
        (is (= 4095 (utf8-bytes below)))
        (is (= 4098 (utf8-bytes above)))
        (is (false? (checksum/large-title? below)))
        (is (true? (checksum/large-title? above)))))
    (testing "surrogate pairs: two code units, four bytes"
      (is (false? (checksum/large-title? (apply str (repeat 1024 "😀")))))
      (is (true? (checksum/large-title? (str (apply str (repeat 1024 "😀")) "a")))))
    (testing "the answer is the byte count, for lengths around the limit"
      (doseq [n [1300 1365 1366 1400 2047 2048 2049 4095 4096 4097]
              ch ["a" "é" "€"]]
        (let [s (apply str (repeat n ch))]
          (is (= (> (utf8-bytes s) limit) (checksum/large-title? s))
              (str n " x " ch)))))
    (testing "only strings can be large"
      (is (false? (checksum/large-title? nil)))
      (is (false? (checksum/large-title? 12345))))))

(defn- title-db
  [title extra]
  (-> (d/empty-db db-schema/schema)
      (d/db-with [{:db/id 1
                   :block/uuid #uuid "00000000-0000-0000-0000-000000000001"
                   :block/name "page"
                   :block/title "Page"}
                  (merge {:db/id 2
                          :block/uuid #uuid "00000000-0000-0000-0000-000000000002"
                          :block/title title
                          :block/parent 1
                          :block/page 1}
                         extra)])))

(deftest offloaded-title-counts-the-same-on-client-and-server-test
  (let [large (string/join " " (repeat 900 "large title"))
        client-db (title-db large nil)
        ;; what the server stores after the upload offloaded the title
        server-db (title-db "" {:logseq.property.sync/large-title-object
                                {:asset-uuid "asset-1" :asset-type "txt"}})]
    (is (true? (checksum/large-title? large)))
    (is (= (checksum/recompute-checksum server-db)
           (checksum/recompute-checksum client-db))
        "full text on the client, placeholder on the server")
    (testing "a title below the limit still counts in full"
      (is (not= (checksum/recompute-checksum (title-db "short" nil))
                (checksum/recompute-checksum (title-db "" nil)))))
    (testing "the diagnostics show what was hashed"
      (is (= "" (->> (checksum/recompute-checksum-diagnostics client-db)
                     :blocks
                     (some #(when (= #uuid "00000000-0000-0000-0000-000000000002" (:block/uuid %))
                              (:block/title %)))))))))

(deftest incremental-checksum-follows-a-title-across-the-limit-test
  (let [large (apply str (repeat 5000 "x"))
        larger (apply str (repeat 6000 "y"))
        db0 (title-db "short" nil)
        step (fn [{:keys [db checksum]} tx-data]
               (let [tx-report (d/with db tx-data)
                     incremental (checksum/update-checksum checksum tx-report)]
                 (is (= (checksum/recompute-checksum (:db-after tx-report)) incremental)
                     (pr-str (map #(subs (str (last %)) 0 (min 12 (count (str (last %))))) tx-data)))
                 {:db (:db-after tx-report) :checksum incremental}))
        s0 {:db db0 :checksum (checksum/recompute-checksum db0)}
        s1 (step s0 [[:db/add 2 :block/title large]])
        s2 (step s1 [[:db/add 2 :block/title larger]])
        s3 (step s2 [[:db/add 2 :block/title "short"]])]
    (is (not= (:checksum s0) (:checksum s1)) "growing over the limit changes the checksum")
    (is (= (:checksum s1) (:checksum s2)) "one large title counts like another")
    (is (= (:checksum s0) (:checksum s3)) "and back")))

;; ---------------------------------------------------------------------------
;; Recycle bin

(defn- recycle-conn
  []
  (db-test/create-conn-with-blocks
   [{:page {:block/title "keep"}
     :blocks [{:block/title "kept block"}
              {:block/title "branch"
               :build/children [{:block/title "twig"
                                 :build/children [{:block/title "leaf"}]}]}]}
    {:page {:block/title "gone"}
     :blocks [{:block/title "gone block"
               :build/children [{:block/title "gone child"}]}]}]))

(defn- add-view!
  "A view for `target`, as the app stores it: a block on the views page."
  [conn target]
  (let [views-page (ldb/get-built-in-page @conn common-config/views-page-name)
        view-uuid (random-uuid)]
    (assert (some? views-page) "the test graph has a views page")
    (ldb/transact! conn [{:block/uuid view-uuid
                          :block/title "All"
                          :block/parent (:db/id views-page)
                          :block/page (:db/id views-page)
                          :block/order "a0"
                          :block/created-at 1
                          :block/updated-at 1
                          :logseq.property/view-for (:db/id target)}]
                   {:outliner-op :insert-blocks})
    view-uuid))

(deftest recycled-page-counts-the-same-with-or-without-the-emptied-bin-test
  (let [conn (recycle-conn)
        gone (ldb/get-page @conn "gone")
        gone-uuid (:block/uuid gone)
        view-uuid (add-view! conn gone)
        *checksum (track-checksum! conn)
        before @*checksum]
    (ldb/transact! conn
                   (recycle/recycle-page-tx-data @conn gone {:now-ms 0})
                   {:outliner-op :delete-page})
    (let [server-db @conn
          recycled @*checksum]
      (is (not= before recycled) "the page and its blocks drop out of the checksum")
      (testing "the client empties its bin; the server keeps the page"
        (is (true? (recycle/gc! conn {:now-ms month-ms})))
        (let [client-db @conn]
          (is (< (block-count client-db) (block-count server-db)))
          (is (nil? (d/entity client-db [:block/uuid gone-uuid])))
          (is (nil? (d/entity client-db [:block/uuid view-uuid])) "the view went with its page")
          (is (some? (d/entity server-db [:block/uuid view-uuid])))
          (is (= recycled @*checksum) "emptying the bin changes nothing")
          (is (= (checksum/recompute-checksum server-db)
                 (checksum/recompute-checksum client-db))))))))

;; HYPHA-PATCH-029. Emptying the bin used to rewrite, on that client only, the
;; title of a live block that referred to something in it.
(deftest live-reference-into-the-bin-reads-the-same-on-client-and-server-test
  (let [conn (recycle-conn)
        gone (ldb/get-page @conn "gone")
        quoted (db-test/find-block-by-content @conn "gone block")
        quoting (db-test/find-block-by-content @conn "kept block")
        _ (ldb/transact! conn [{:db/id (:db/id quoting)
                                :block/title (str "see [[" (:block/uuid quoted) "]] here")
                                :block/refs [(:db/id quoted)]}]
                         {:outliner-op :save-block})
        *checksum (track-checksum! conn)]
    (is (true? (outliner-page/delete! conn (:block/uuid gone) {})))
    (let [server-db @conn
          recycled @*checksum]
      (recycle/gc! conn {:now-ms (+ (js/Date.now) month-ms month-ms)})
      (let [client-db @conn]
        (is (= (:block/title (d/entity server-db (:db/id quoting)))
               (:block/title (d/entity client-db (:db/id quoting))))
            "the client does not turn the reference into text on its own")
        (is (= recycled @*checksum))
        (is (= (checksum/recompute-checksum server-db)
               (checksum/recompute-checksum client-db)))))))

(deftest restored-page-counts-again-test
  (let [conn (recycle-conn)
        gone (ldb/get-page @conn "gone")
        _ (add-view! conn gone)
        *checksum (track-checksum! conn)]
    (ldb/transact! conn
                   (recycle/recycle-page-tx-data @conn gone {:now-ms 0})
                   {:outliner-op :delete-page})
    (let [recycled @*checksum]
      (is (true? (recycle/restore! conn (:block/uuid gone))))
      (is (not= recycled @*checksum))
      (testing "the page's blocks and its view are back in the checksum"
        (let [titles (set (map :block/title (:blocks (checksum/recompute-checksum-diagnostics @conn))))]
          (is (contains? titles "gone block"))
          (is (contains? titles "gone child"))
          (is (contains? titles "All")))))))

(deftest recycled-block-counts-the-same-with-or-without-the-emptied-bin-test
  (let [conn (recycle-conn)
        branch (db-test/find-block-by-content @conn "branch")
        branch-uuid (:block/uuid branch)
        *checksum (track-checksum! conn)
        before @*checksum]
    (ldb/transact! conn
                   (recycle/recycle-blocks-tx-data @conn [branch] {:now-ms 0})
                   {:outliner-op :delete-blocks})
    (let [server-db @conn
          recycled @*checksum
          titles (set (map :block/title (:blocks (checksum/recompute-checksum-diagnostics server-db))))]
      (is (not= before recycled))
      (is (contains? titles "kept block"))
      (is (not-any? titles ["branch" "twig" "leaf"]) "the whole subtree is out")
      (is (true? (recycle/gc! conn {:now-ms month-ms})))
      (let [client-db @conn]
        (is (nil? (d/entity client-db [:block/uuid branch-uuid])))
        (is (= recycled @*checksum))
        (is (= (checksum/recompute-checksum server-db)
               (checksum/recompute-checksum client-db)))))))

(deftest restored-block-counts-again-test
  (let [conn (recycle-conn)
        branch (db-test/find-block-by-content @conn "branch")
        *checksum (track-checksum! conn)
        before @*checksum]
    (ldb/transact! conn
                   (recycle/recycle-blocks-tx-data @conn [branch] {:now-ms 0})
                   {:outliner-op :delete-blocks})
    (is (not= before @*checksum))
    (is (true? (recycle/restore! conn (:block/uuid branch))))
    (let [titles (set (map :block/title (:blocks (checksum/recompute-checksum-diagnostics @conn))))]
      (is (every? titles ["branch" "twig" "leaf"])))))

(deftest block-moved-under-a-recycled-block-leaves-the-checksum-test
  (let [conn (recycle-conn)
        branch (db-test/find-block-by-content @conn "branch")
        kept (db-test/find-block-by-content @conn "kept block")
        _ (track-checksum! conn)]
    (ldb/transact! conn
                   (recycle/recycle-blocks-tx-data @conn [branch] {:now-ms 0})
                   {:outliner-op :delete-blocks})
    (testing "only the parent changes; the block itself is not marked"
      (ldb/transact! conn [[:db/add (:db/id kept) :block/parent (:db/id branch)]]
                     {:outliner-op :move-blocks})
      (is (not (contains? (set (map :block/title (:blocks (checksum/recompute-checksum-diagnostics @conn))))
                          "kept block"))))))

(deftest recycle-bin-with-a-link-cycle-does-not-hang-test
  (let [db (-> (d/empty-db db-schema/schema)
               (d/db-with [{:db/id 1
                            :block/uuid #uuid "00000000-0000-0000-0000-000000000001"
                            :block/name "page"
                            :block/title "Page"}
                           {:db/id 2
                            :block/uuid #uuid "00000000-0000-0000-0000-000000000002"
                            :block/title "a"
                            :block/page 1}
                           {:db/id 3
                            :block/uuid #uuid "00000000-0000-0000-0000-000000000003"
                            :block/title "b"
                            :block/page 1}
                           {:db/id 4
                            :block/uuid #uuid "00000000-0000-0000-0000-000000000004"
                            :block/name "other"
                            :block/title "Other"
                            :logseq.property/deleted-at 1}
                           ;; damaged data: 2 and 3 are each other's parent
                           [:db/add 2 :block/parent 3]
                           [:db/add 3 :block/parent 2]]))
        titles (set (map :block/title (:blocks (checksum/recompute-checksum-diagnostics db))))]
    (is (string? (checksum/recompute-checksum db)))
    (is (= #{"Page" "a" "b"} titles) "the cycle is not in the bin; the recycled page is")))

;; ---------------------------------------------------------------------------
;; Formula version on the server

(def ^:private old-formula-checksum "aaaaaaaaaaaaaaaa")

(defn- sql-with-a-block
  "A graph store with one page and one block, and its conn."
  []
  (let [sql (test-sql/make-sql)
        _ (storage/init-schema! sql)
        conn (storage/open-conn sql)]
    (d/transact! conn [{:db/id -1
                        :block/uuid (random-uuid)
                        :block/name "page"
                        :block/title "Page"}
                       {:block/uuid (random-uuid)
                        :block/title "block"
                        :block/parent -1
                        :block/page -1}])
    {:sql sql :conn conn}))

(defn- forget-formula-version!
  "As stored before the formula had a version."
  [sql]
  (storage/set-meta! sql :checksum old-formula-checksum)
  (storage/mark-checksum-of-unknown-formula! sql))

(deftest stored-checksum-names-its-formula-test
  (let [{:keys [sql conn]} (sql-with-a-block)]
    (is (= (checksum/recompute-checksum @conn) (storage/get-checksum sql)))
    (is (true? (storage/checksum-of-current-formula? sql)))
    (is (= (storage/get-checksum sql) (storage/get-current-formula-checksum sql)))))

(deftest checksum-of-another-formula-is-recomputed-when-the-graph-opens-test
  (let [{:keys [sql conn]} (sql-with-a-block)
        expected (checksum/recompute-checksum @conn)]
    (forget-formula-version! sql)
    (is (nil? (storage/get-current-formula-checksum sql)))
    (storage/ensure-current-formula-checksum! sql @conn)
    (is (= expected (storage/get-checksum sql)) "replaced, without a transaction")
    (is (true? (storage/checksum-of-current-formula? sql)))
    (testing "and only once"
      (with-redefs [checksum/recompute-checksum (fn [_] (throw (ex-info "recomputed again" {})))]
        (storage/ensure-current-formula-checksum! sql @conn))
      (is (= expected (storage/get-checksum sql))))
    (testing "opening a graph does this"
      (let [calls (atom 0)]
        (with-redefs [storage/ensure-current-formula-checksum! (fn [_sql _db] (swap! calls inc))]
          (storage/open-conn sql))
        (is (= 1 @calls))))))

(defn- with-sqlite-store
  "A graph store in a real sqlite database, which keeps the graph when its
  conn is opened again (the store of test-sql does not)."
  [f]
  (let [^js db (new sqlite3 ":memory:" nil)
        sql #js {:transaction (fn [g] ((.transaction db g)))
                 :exec (fn [sql-str & args]
                         (let [^js stmt (.prepare db sql-str)]
                           (if (string/starts-with? (string/lower-case (string/trim sql-str)) "select")
                             (.apply (.-all stmt) stmt (to-array args))
                             (do (.apply (.-run stmt) stmt (to-array args))
                                 nil))))}]
    (try
      (f sql)
      (finally
        (.close db)))))

(deftest reopened-graph-replaces-the-checksum-of-another-formula-test
  (with-sqlite-store
    (fn [sql]
      (storage/init-schema! sql)
      (let [conn (storage/open-conn sql)
            _ (d/transact! conn [{:db/id -1
                                  :block/uuid (random-uuid)
                                  :block/name "page"
                                  :block/title "Page"}
                                 {:block/uuid (random-uuid)
                                  :block/title (apply str (repeat 5000 "x"))
                                  :block/parent -1
                                  :block/page -1}])
            expected (checksum/recompute-checksum @conn)]
        (testing "as an update finds a graph: a checksum, no version"
          (forget-formula-version! sql)
          (is (= old-formula-checksum (storage/get-checksum sql))))
        (let [reopened (storage/open-conn sql)]
          (is (= 2 (count (d/datoms @reopened :avet :block/uuid))) "the graph is still there")
          (is (= expected (storage/get-checksum sql)))
          (is (= (str checksum/checksum-version) (storage/get-meta sql :checksum-version))))))))

(deftest checksum-of-another-formula-is-not-carried-on-by-a-transaction-test
  (let [{:keys [sql conn]} (sql-with-a-block)]
    (forget-formula-version! sql)
    (d/transact! conn [{:block/uuid (random-uuid)
                        :block/name "second"
                        :block/title "Second"}])
    (is (= (checksum/recompute-checksum @conn) (storage/get-checksum sql))
        "the update starts from a recompute, not from the old value")
    (is (true? (storage/checksum-of-current-formula? sql)))))

(deftest graph-without-a-checksum-gets-none-when-it-opens-test
  (let [sql (test-sql/make-sql)]
    (storage/init-schema! sql)
    (storage/open-conn sql)
    (is (nil? (storage/get-checksum sql))
        "a snapshot upload in progress must not find one")))

(defn- <finish-snapshot-upload
  "Finishes a snapshot upload with the client's checksum; `version-param` is
  the query string part that names the formula, or nil."
  [sql version-param]
  (let [conn (d/create-conn db-schema/schema)
        self #js {:sql sql
                  :conn conn
                  :schema-ready true
                  :env #js {"DB" nil}}
        request (js/Request. (str "http://localhost/sync/graph-1/snapshot/upload?graph-id=graph-1&finished=true"
                                  "&checksum=" old-formula-checksum version-param)
                             #js {:method "POST"
                                  :body (js/Uint8Array. 0)})]
    (p/with-redefs [sync-handler/import-snapshot-stream! (fn [_self _stream _reset?]
                                                           (p/resolved 0))
                    sync-handler/<set-graph-ready-for-use! (fn [_self _graph-id _graph-ready-for-use?]
                                                             (p/resolved true))]
      (p/let [resp (sync-handler/handle {:self self
                                         :request request
                                         :url (js/URL. (.-url request))
                                         :route {:handler :sync/snapshot-upload}})]
        (.-status resp)))))

(deftest snapshot-checksum-counts-as-current-only-when-the-client-names-the-formula-test
  (async done
         (let [named (test-sql/make-sql)
               unnamed (test-sql/make-sql)
               other (test-sql/make-sql)]
           (-> (p/let [status-named (<finish-snapshot-upload named (str "&checksum-version=" checksum/checksum-version))
                       status-unnamed (<finish-snapshot-upload unnamed nil)
                       status-other (<finish-snapshot-upload other "&checksum-version=1")]
                 (is (= [200 200 200] [status-named status-unnamed status-other]))
                 (testing "all three are stored, as before"
                   (is (= [old-formula-checksum old-formula-checksum old-formula-checksum]
                          (mapv storage/get-checksum [named unnamed other]))))
                 (is (true? (storage/checksum-of-current-formula? named)))
                 (is (false? (storage/checksum-of-current-formula? unnamed)))
                 (is (false? (storage/checksum-of-current-formula? other))))
               (p/catch (fn [error]
                          (is false (str error))))
               (p/finally done)))))

