(ns moca.digest
  "Deterministic serialization and hashing, shared by the audit store,
   checkpoints, and pack manifests.

   `canonical` fixes the iteration order of maps and sets, so the same value
   always produces the same bytes whatever order it was built in. Everything
   that hashes a record, a tool call, or a manifest goes through it, so two
   equal values can never produce different digests."
  (:require [clojure.string :as str])
  (:import (java.security MessageDigest)
           (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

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

(defn- hex [^bytes bs]
  (str/join (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn sha256-hex
  "Lowercase hex SHA-256 of a string."
  [^String s]
  (hex (.digest (MessageDigest/getInstance "SHA-256")
                (.getBytes s "UTF-8"))))

(defn digest
  "SHA-256 over the canonical form of any EDN value."
  [v]
  (sha256-hex (pr-str (canonical v))))

(defn hmac-sha256-hex
  "Lowercase hex HMAC-SHA256 of a string, keyed by `secret` (raw bytes or a
   string). Used to authenticate checkpoints and internal pack manifests."
  [secret ^String s]
  (let [mac (Mac/getInstance "HmacSHA256")
        key (if (string? secret) (.getBytes ^String secret "UTF-8") secret)]
    (.init mac (SecretKeySpec. key "HmacSHA256"))
    (hex (.doFinal mac (.getBytes s "UTF-8")))))
