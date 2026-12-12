(ns sake.secrets
  "Harness secret broker (§TL-5, §DP-4).

   Pack code never receives harness secrets. It asks the broker for a scope and
   the broker answers only if the deployment granted that scope to that pack.
   An ungranted read throws rather than returning nil: 'no secret here' and
   'you may not have this secret' must not be the same answer."
  (:require [clojure.set :as set]))

(defn make-broker
  "Build a broker.

   :secrets  map of scope -> value (the harness's own secrets)
   :grants   map of pack-id -> set of scopes the deployment granted that pack"
  [& {:keys [secrets grants]}]
  {:secrets (or secrets {})
   :grants (or grants {})})

(defn requested-scopes
  "The secret scopes a pack asks for, from its manifest's capability requests."
  [pack]
  (let [requests (:capability-requests pack)]
    (if (map? requests)
      (into #{} (get requests :secret-scopes []))
      #{})))

(defn grant-scopes
  "Scopes actually granted to a pack: deployment grants ∩ pack requests (§DP-4)."
  [pack deployment-grants]
  (set/intersection (requested-scopes pack) (set deployment-grants)))

(defn granted?
  [broker pack-id scope]
  (contains? (get (:grants broker) pack-id #{}) scope))

(defn fetch
  "Fetch a secret scope for a pack (§TL-5).

   Throws ex-info `:type :sake.secrets/DENIED` when the scope was not granted."
  [broker pack-id scope]
  (if (granted? broker pack-id scope)
    (get (:secrets broker) scope)
    (throw (ex-info "Secret scope not granted to pack"
                    {:type :sake.secrets/DENIED
                     :pack-id pack-id
                     :scope scope}))))
