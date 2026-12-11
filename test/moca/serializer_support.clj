(ns moca.serializer-support
  "Reading the request serializer's output from tests (CX-3, CX-4, T35).

   Both assertions that matter here are about *exactly* which bytes are in the
   stable prefix and which are in the volatile tail, so the tests have to cut the
   serialized request at the serializer's own headings.

   Those headings are the fragile part, and the cut must break when they change.
   The helper this replaces returned the whole string when its marker was
   missing:

       (if (neg? end) serialized (subs serialized 0 (+ end ...)))

   so renaming a heading made `(= (prefix-of a) (prefix-of b))` compare two
   entire requests and pass — including T35's \"a provider cannot add a byte to
   the stable prefix\", the one assertion that would have caught the change. The
   suite went quiet instead of red (#69). Every cut below throws instead, and
   this namespace is the only place the markers are defined.")

(def prefix-end-marker
  "The heading that closes the stable prefix (CX-3)."
  "--- End Prefix ---")

(def tail-marker
  "The heading that opens the volatile tail (CX-4)."
  "--- Tail")

(defn- marker-index
  "Index of `marker` in `serialized`, or throw.

   A missing marker means the test is reading a serializer format that no longer
   exists; there is no useful fallback, and a silent one is how a weakened
   assertion looks green."
  [serialized marker]
  (let [idx (.indexOf ^String serialized ^String marker)]
    (when (neg? idx)
      (throw (ex-info (str "serializer marker not found: " (pr-str marker)
                           " — the assertion would be reading whole requests")
                      {:marker marker
                       :serialized serialized
                       :expected (str "the request to contain " (pr-str marker))})))
    idx))

(defn prefix-of
  "The stable prefix of a serialized request, up to and including the end marker."
  [serialized]
  (let [idx (marker-index serialized prefix-end-marker)]
    (subs serialized 0 (+ idx (count prefix-end-marker)))))

(defn tail-of
  "The volatile tail of a serialized request, from the tail marker onwards."
  [serialized]
  (subs serialized (marker-index serialized tail-marker)))

(defn in-tail?
  "True when `needle` appears in `serialized` after the tail marker.

   An absent `needle` gives `false` rather than a `-1` that happens to satisfy a
   `>` comparison; an absent tail marker throws, since then nothing is in a tail."
  [serialized needle]
  (let [tail-idx (marker-index serialized tail-marker)
        needle-idx (.indexOf ^String serialized ^String needle)]
    (and (not (neg? needle-idx))
         (< tail-idx needle-idx))))
