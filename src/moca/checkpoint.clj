(ns moca.checkpoint
  "Checkpoints: signed, single-use, expiring approval proposals
   (§CK-1–CK-4, §6.2, §6.3 of docs/ARCHITECTURE.md).

   A checkpoint is NOT an authorization token. It records that a specific
   principal approved a specific call in a specific state. Resume re-verifies
   the signature, status, expiry, nonce, principal, and every bound value, then
   re-runs authorization (`reauthorize`). A user's approval can satisfy an
   `Ask`; it can never override a `Deny` (§6.2 step 5).

   Status is store-mediated and deliberately excluded from the signature: an
   attacker who can edit the presented copy must not be able to change the
   stored record's state, and replay is caught by the nonce, not by the
   signature. Conversely, a rejected resume only mutates the store when the
   *state* changed (`:material-change` → revoked) or the clock proves expiry.
   A tampered, replayed, or unauthorized resume mutates nothing: otherwise a
   forged copy could revoke a valid approval."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [moca.config :as cfg]
            [moca.digest :as digest]
            [moca.types :as types])
  (:import (java.io File FileOutputStream)
           (java.nio.file CopyOption Files StandardCopyOption)
           (java.security SecureRandom)))

;; ---- Statuses (CK-4) ----

(defn statuses
  "Checkpoint statuses. Only `PENDING` is executable (§CK-4)."
  []
  #{:moca.checkpoint/PENDING
    :moca.checkpoint/CONSUMED
    :moca.checkpoint/DENIED
    :moca.checkpoint/EXPIRED
    :moca.checkpoint/REVOKED})

(def pending-status :moca.checkpoint/PENDING)

;; ---- Canonical call and hashing ----

(defn call-hash
  "Hash of the normalized pending call (§CK-1). Covers tool, arguments, target,
   risk, and the side-effecting flag, so changing the body or the recipient
   changes the hash."
  [call]
  (digest/digest (select-keys call [:tool :args :target :risk :side-effecting?])))

;; ---- Signing (CK-2) ----

(def signed-field-keys
  "The immutable fields bound by the signature. `:status` and `:signature` are
   excluded by design: status is store-mediated, and the signature cannot cover
   itself."
  [:id :run-id :principal :tenant :pending-call-hash :target :data-scope
   :context-hash :policy-version :pack-set-digest :created-at :expires-at
   :nonce])

(defn- hex [^bytes bs]
  (str/join (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn sign
  "HMAC-SHA256 over the canonical bound fields, keyed by a server-side secret
   that is never stored with the checkpoint (§CK-2)."
  [secret ck]
  (digest/hmac-sha256-hex
   secret
   (pr-str (digest/canonical (select-keys ck signed-field-keys)))))

(defn- constant-time=
  "Compare two strings without leaking length/prefix information through
   timing."
  [a b]
  (and (string? a) (string? b)
       (= (count a) (count b))
       (zero? (reduce bit-or 0 (map bit-xor (map int a) (map int b))))))

(defn verify-signature
  "True when the checkpoint's signature matches its bound fields."
  [secret ck]
  (and (some? ck)
       (constant-time= (sign secret ck) (:signature ck))))

;; ---- Trusted clock and expiry (CK-7, CK-8) ----

(defn- clock-now
  "The instant the harness believes it is (§CK-7).

   A clock is configuration (`:clock`, a fn returning epoch ms), never call data.
   A caller that can name the current time can extend an approval's life or
   expire somebody else's, so `verify` and `resume` take a clock, not an instant."
  [clock]
  ((or clock #(System/currentTimeMillis))))

(defn expired?
  "True when the trusted clock has passed the absolute `expires-at` (§CK-8),
   allowing a documented skew tolerance (§CK-7)."
  [ck now & {:keys [skew-ms]}]
  (let [exp (:expires-at ck)
        skew (or skew-ms 0)]
    (and (number? exp) (> now (+ exp skew)))))

(defn clock-skew-exceeded?
  "True when the verifying clock lags the minting clock by more than `skew-ms`
   (§CK-7).

   This is the direction that silently passes today: a verifier whose clock is
   *behind* the minting replica sees a checkpoint that has not started yet, and
   `expired?` dutifully answers \"not expired\" — so an approval minted with a
   ten-minute life is honoured hours later.

   The opposite direction is not detectable from the checkpoint alone: a verifier
   running ahead sees a checkpoint that merely looks older. It also fails safe —
   it expires sooner, never later — so only the lagging clock needs rejecting."
  [ck now & {:keys [skew-ms]}]
  (let [created (:created-at ck)
        skew (or skew-ms 0)]
    (and (number? created) (< now (- created skew)))))

(defn executable?
  "True only for a pending, unexpired checkpoint: expired, denied, consumed,
   and revoked checkpoints are never executable (§CK-4)."
  ([ck now] (executable? ck now {}))
  ([ck now {:keys [skew-ms] :or {skew-ms cfg/checkpoint-clock-skew-ms}}]
   (and (some? ck)
        (= pending-status (:status ck))
        (not (expired? ck now :skew-ms skew-ms)))))

;; ---- Nonce store (CK-2) ----

(defprotocol NonceStore
  "Single-use nonce bookkeeping. `burn!` MUST be atomic: two concurrent resumes
   presenting the same checkpoint must not both succeed (§CK-2)."
  (burn! [store nonce]
         "Atomically consume a nonce. True if this call spent it, false if it
          was already spent.")
  (spent? [store nonce]
          "True if the nonce has already been consumed."))

(defn memory-nonce-store
  "In-memory NonceStore. Atomic within one process; use the filesystem store
   when several processes can resume the same checkpoint."
  []
  (let [spent (atom #{})]
    (reify NonceStore
      (burn! [_ nonce]
        (let [[before] (swap-vals! spent conj nonce)]
          (not (contains? before nonce))))
      (spent? [_ nonce]
        (contains? @spent nonce)))))

(defn- nonce-file [^File dir nonce]
  (io/file dir (str nonce ".spent")))

(defn fs-nonce-store
  "Filesystem NonceStore. Single use relies on atomic file creation, so two
   processes cannot both spend the same nonce."
  [dir]
  (let [d (if (instance? File dir) dir (io/file dir))]
    (.mkdirs d)
    (reify NonceStore
      (burn! [_ nonce]
        (try
          (.createNewFile (nonce-file d nonce))
          (catch java.io.IOException _ false)))
      (spent? [_ nonce]
        (.exists (nonce-file d nonce))))))

;; ---- Checkpoint store (CL-8) ----

(defprotocol CheckpointStore
  "Durable checkpoint persistence (§CL-8). Persisted checkpoints survive a
   process restart while the run is paused for approval."
  (save! [store ck]
         "Persist a checkpoint atomically.")
  (fetch [store id]
         "Load a checkpoint by id, or nil.")
  (set-status! [store id status]
               "Record a status transition. Returns the updated checkpoint."))

(defn memory-store
  "In-memory CheckpointStore (tests, single-process runs)."
  []
  (let [cks (atom {})]
    (reify CheckpointStore
      (save! [_ ck]
        (swap! cks assoc (:id ck) ck)
        ck)
      (fetch [_ id] (get @cks id))
      (set-status! [this id status]
        (when-let [ck (fetch this id)]
          (let [updated (assoc ck :status status)]
            (save! this updated)
            updated))))))

(defn- write-edn!
  "Write EDN atomically: temp file, fsync, rename. A crash mid-write must not
   leave a half-written checkpoint behind."
  [^File f data]
  (let [tmp (io/file (str (.getPath f) ".tmp"))]
    (when-let [parent (.getParentFile f)]
      (.mkdirs parent))
    (spit tmp (pr-str data))
    (with-open [fos (FileOutputStream. tmp true)]
      (.sync (.getFD fos)))
    (Files/move (.toPath tmp) (.toPath f)
                (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                        StandardCopyOption/REPLACE_EXISTING]))))

(defn- ck-file [^File dir id]
  (io/file dir (str id ".edn")))

(defn fs-store
  "Filesystem CheckpointStore: one EDN file per checkpoint, written atomically."
  [dir]
  (let [d (if (instance? File dir) dir (io/file dir))]
    (.mkdirs d)
    (reify CheckpointStore
      (save! [_ ck]
        (write-edn! (ck-file d (:id ck)) ck)
        ck)
      (fetch [_ id]
        (let [f (ck-file d id)]
          (when (.exists f)
            (edn/read-string (slurp f)))))
      (set-status! [this id status]
        (when-let [ck (fetch this id)]
          (let [updated (assoc ck :status status)]
            (save! this updated)
            updated))))))

;; ---- Mint (CK-1, CK-2, CL-8) ----

(def ^:private secure-random (SecureRandom.))

(def ^:private nonce-bytes
  "Nonce width in bytes (128 bits). Named because the guess-resistance of a
   single-use nonce (§CK-4) is this number, and it should not read as an
   arbitrary 16 in the middle of a function."
  16)

(defn- new-nonce
  "Unguessable single-use nonce."
  []
  (let [bs (byte-array nonce-bytes)]
    (.nextBytes secure-random bs)
    (hex bs)))

(defn mint
  "Mint, sign, and persist a checkpoint for a pending call (§CK-1, §CK-2).

   Options: :secret :store :clock, plus the bound values :run-id :principal
   :tenant :pending-call :context-hash :policy-version :pack-set-digest
   :data-scope, and :ttl-ms (defaults to `cfg/checkpoint-ttl-ms`).

   Returns the signed checkpoint with an absolute `:expires-at` (CK-8)."
  [& {:keys [secret store clock run-id principal tenant pending-call
             context-hash policy-version pack-set-digest data-scope ttl-ms]}]
  (let [now (clock-now clock)
        ck (types/checkpoint
            :id (str (java.util.UUID/randomUUID))
            :run-id run-id
            :principal principal
            :tenant tenant
            :pending-call-hash (call-hash pending-call)
            :target (:target pending-call)
            :data-scope data-scope
            :context-hash context-hash
            :policy-version policy-version
            :pack-set-digest pack-set-digest
            :created-at now
            :expires-at (+ now (or ttl-ms cfg/checkpoint-ttl-ms))
            :nonce (new-nonce)
            :status pending-status)
        signed (assoc ck :signature (sign secret ck))]
    (save! store signed)
    signed))

;; ---- Verify (§6.2 steps 1–4, CK-2, CK-3, CK-4) ----

(defn verify
  "Verify a checkpoint before it is executed (§6.2).

   Order matters: signature, then status, then clock, then expiry, then
   principal, then nonce, then material change. Options: :secret is required;
   :clock (a fn returning epoch ms, defaulting to the harness clock); :principal,
   :nonce-store, :context-hash, :policy-version, :pack-set-digest,
   :pending-call, and :data-scope are checked when supplied; :skew-ms defaults to
   `cfg/checkpoint-clock-skew-ms`.

   Clock before expiry is deliberate: if the verifier cannot agree with the
   minting replica about what time it is, its answer to \"has this expired?\" is
   not an answer, and an approval minted in what it sees as the future must not
   be honoured. The clock is a fn rather than an instant because a caller-supplied
   `:now` would let a remote caller decide an approval's lifetime.

   Returns {:status :ok} or {:status :rejected, :reason <kw>}. `:reason` is
   `:clock-skew` — distinct from `:expired` — when the clocks disagree."
  [ck & {:keys [secret principal clock nonce-store context-hash policy-version
                pack-set-digest pending-call data-scope skew-ms]
         :or {skew-ms cfg/checkpoint-clock-skew-ms}}]
  (let [now (clock-now clock)]
    (cond
      (nil? ck)
      {:status :rejected :reason :unknown-checkpoint}

      (not (verify-signature secret ck))
      {:status :rejected :reason :tampered}

      (not= pending-status (:status ck))
      {:status :rejected
       :reason (if (= :moca.checkpoint/CONSUMED (:status ck)) :replay :not-pending)}

      (clock-skew-exceeded? ck now :skew-ms skew-ms)
      {:status :rejected :reason :clock-skew}

      (expired? ck now :skew-ms skew-ms)
      {:status :rejected :reason :expired}

      (and (some? principal) (not= principal (:principal ck)))
      {:status :rejected :reason :unauthorized-principal}

      (and (some? nonce-store) (spent? nonce-store (:nonce ck)))
      {:status :rejected :reason :replay}

      (and (some? pending-call) (not= (:pending-call-hash ck) (call-hash pending-call)))
      {:status :rejected :reason :material-change}

      (and (some? data-scope) (not= (:data-scope ck) data-scope))
      {:status :rejected :reason :material-change}

      (and (some? context-hash) (not= (:context-hash ck) context-hash))
      {:status :rejected :reason :material-change}

      (and (some? policy-version) (not= (:policy-version ck) policy-version))
      {:status :rejected :reason :material-change}

      (and (some? pack-set-digest) (not= (:pack-set-digest ck) pack-set-digest))
      {:status :rejected :reason :material-change}

      :else
      {:status :ok})))

(def ^:private status-on-reject
  "How a rejected resume is reflected in the store. Only the two cases where
   the durable state genuinely differs are recorded: an expired checkpoint is
   expired, and a material change revokes the approval. A tampered, replayed,
   or unauthorized resume writes nothing -- the input is untrusted, so it must
   not be able to mutate (or revoke) a valid approval.

   `:clock-skew` is deliberately absent too, for the opposite reason: the
   checkpoint is presumably fine and the *verifier* is the thing that disagrees.
   Expiring a valid approval because one replica's clock drifted would turn a
   fleet problem into a policy decision."
  {:expired :moca.checkpoint/EXPIRED
   :material-change :moca.checkpoint/REVOKED})

;; ---- Resume (§6.2) ----

(defn resume
  "Resume a paused approval (§6.2). Returns
   {:outcome kw, :reason kw | nil, :checkpoint <current checkpoint>}.

   Outcomes:
     :moca.checkpoint/CONSUMED  the approval is spent; the caller may execute
                                the pending call exactly once
     :moca.checkpoint/DENIED    the principal denied, or re-authorization
                                returned Deny (approval cannot override a Deny)
     :moca.checkpoint/NEW_ASK   material change: the approval no longer applies
     :moca.checkpoint/REJECTED  verification failed (:reason says why)

   Options: :ck (or :checkpoint-id), :secret, :store, :nonce-store (required),
   :principal, :clock (a fn returning epoch ms; the harness clock by default),
   :decision (:approve | :deny), :reauthorize (a fn of the pending call that
   re-runs [G]+[P]+[C]), and the material-change values :pending-call,
   :context-hash, :policy-version, :pack-set-digest, :data-scope. `:skew-ms`
   defaults to `cfg/checkpoint-clock-skew-ms`.

   §6.2 step 1 loads the checkpoint, so the *stored* copy is authoritative: a
   stale copy must not resume a checkpoint the store has already denied,
   expired, or consumed. A presented copy that differs from the stored one in
   any bound field is rejected as tampered."
  [& {:keys [ck checkpoint-id secret store nonce-store principal clock decision
             reauthorize pending-call context-hash policy-version
             pack-set-digest data-scope skew-ms]
      :or {skew-ms cfg/checkpoint-clock-skew-ms}}]
  (when-not nonce-store
    ;; Failing closed beats silently allowing a replayable approval.
    (throw (ex-info "resume requires a nonce store (§CK-2)"
                    {:type :missing-nonce-store})))
  (when-not store
    (throw (ex-info "resume requires a checkpoint store (§6.2)"
                    {:type :missing-checkpoint-store})))
  (let [id (or checkpoint-id (:id ck))
        stored (fetch store id)
        presented-altered? (and (some? ck) (some? stored)
                                (not= (select-keys ck signed-field-keys)
                                      (select-keys stored signed-field-keys)))
        ;; One instant for the whole resume: verification, the clock-skew
        ;; check and the expiry decision must not straddle a boundary.
        clock (or clock #(System/currentTimeMillis))
        {verification :status reason :reason}
        (if presented-altered?
          {:status :rejected :reason :tampered}
          (verify stored :secret secret :principal principal :clock clock
                  :nonce-store nonce-store
                  :context-hash context-hash :policy-version policy-version
                  :pack-set-digest pack-set-digest :pending-call pending-call
                  :data-scope data-scope :skew-ms skew-ms))
        authoritative (or stored ck)
        record! (fn [status] (when status (set-status! store id status)))]
    (if (= :ok verification)
      (cond
        (= :deny decision)
        {:outcome :moca.checkpoint/DENIED
         :checkpoint (or (record! :moca.checkpoint/DENIED) authoritative)}

        ;; Re-run authorization: the approval satisfies an Ask, never a Deny.
        (= :moca.decision/DENY (:effect (when reauthorize (reauthorize pending-call))))
        {:outcome :moca.checkpoint/DENIED
         :reason :deny-not-overridable
         :checkpoint (or (record! :moca.checkpoint/DENIED) authoritative)}

        (not (burn! nonce-store (:nonce stored)))
        {:outcome :moca.checkpoint/REJECTED
         :reason :replay
         :checkpoint stored}

        :else
        {:outcome :moca.checkpoint/CONSUMED
         :checkpoint (record! :moca.checkpoint/CONSUMED)})

      (let [status (get status-on-reject reason)]
        (record! status)
        {:outcome (if (= :material-change reason)
                    :moca.checkpoint/NEW_ASK
                    :moca.checkpoint/REJECTED)
         :reason reason
         :checkpoint (fetch store id)}))))

;; ---- Cancellation and revocation (CK-4) ----

(defn cancel!
  "The principal withdrew the request: mark the checkpoint denied."
  [store id]
  (set-status! store id :moca.checkpoint/DENIED))

(defn revoke!
  "State changed or integrity failed: mark the checkpoint revoked. Revoked
   checkpoints are never executable (§CK-4)."
  [store id]
  (set-status! store id :moca.checkpoint/REVOKED))
