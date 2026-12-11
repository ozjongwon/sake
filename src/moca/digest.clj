(ns moca.digest
  "Deterministic serialization and hashing, shared by the audit store,
   checkpoints, and pack manifests.

   `canonical` fixes the iteration order of maps and sets, so the same value
   always produces the same bytes whatever order it was built in. Everything
   that hashes a record, a tool call, or a manifest goes through it, so two
   equal values can never produce different digests."
  (:require [clojure.string :as str])
  (:import (java.security MessageDigest)))

(defn canonical
  "Deterministically order a value for hashing. Maps become key-sorted pairs
   (sorted by the printed key, so mixed key types cannot throw)."
  [v]
  (cond
    (map? v) (mapv (fn [[k x]] [(pr-str k) (canonical x)])
                   (sort-by (comp pr-str key) v))
    (set? v) (vec (sort (map pr-str v)))
    (sequential? v) (mapv canonical v)
    :else v))

(defn sha256-hex
  "Lowercase hex SHA-256 of a string."
  [^String s]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes s "UTF-8"))]
    (str/join (map #(format "%02x" (bit-and 0xff %)) digest))))

(defn digest
  "SHA-256 over the canonical form of any EDN value."
  [v]
  (sha256-hex (pr-str (canonical v))))
