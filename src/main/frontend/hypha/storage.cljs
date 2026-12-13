(ns frontend.hypha.storage
  "HYPHA-PATCH-031: shows how much disk space the server's data directory
  takes (GET /storage/usage on hypha-server), in the help panel."
  (:require [cljs-http.client :as http]
            [cljs.core.async :refer [<! go]]
            [frontend.context.i18n :refer [t] :as i18n]
            [io.factorhouse.hsx.core :as hsx]
            [lambdaisland.glogi :as log]
            [logseq.shui.hooks :as hooks]))

(defn bytes->size
  "`n` bytes as the largest unit that keeps it at 1 or more: {:value :unit},
  unit being an Intl.NumberFormat unit name."
  [n]
  (loop [value n
         units ["byte" "kilobyte" "megabyte" "gigabyte" "terabyte"]]
    (if (and (>= value 1024) (next units))
      (recur (/ value 1024) (rest units))
      {:value value :unit (first units)})))

(defn- format-size
  [n]
  (let [{:keys [value unit]} (bytes->size n)]
    (i18n/locale-format-number value {:style "unit"
                                      :unit unit
                                      :maximumFractionDigits 1})))

(hsx/defc server-usage
  []
  (let [[size set-size!] (hooks/use-state nil)]
    (hooks/use-effect!
     (fn []
       (go
         (let [resp (<! (http/get "/storage/usage" {:with-credentials? true}))]
           (if (= 200 (:status resp))
             (set-size! (get-in resp [:body :bytes]))
             (log/warn :hypha/storage-usage-failed {:status (:status resp)}))))
       js/undefined)
     [])
    (when size
      [:span.opacity.text-xs.opacity-30 (t :hypha.storage/server-usage (format-size size))])))
