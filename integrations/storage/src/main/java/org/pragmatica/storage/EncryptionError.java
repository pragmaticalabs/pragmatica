package org.pragmatica.storage;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;


/// Encryption error hierarchy.
public sealed interface EncryptionError extends Cause {
    record EncryptionFailed(Throwable cause) implements EncryptionError {
        @Override
        public String message() {
            return "Encryption failed: " + Causes.fromThrowable(cause).message();
        }

        @Override
        public String clientMessage() {
            return "Encryption failed: " + Causes.fromThrowable(cause).clientMessage();
        }
    }

    record DecryptionFailed(Throwable cause) implements EncryptionError {
        @Override
        public String message() {
            return "Decryption failed: " + Causes.fromThrowable(cause).message();
        }

        @Override
        public String clientMessage() {
            return "Decryption failed: " + Causes.fromThrowable(cause).clientMessage();
        }
    }

    /// #253 SHOULD-FIX #7: every other resolution/decryption failure in this hierarchy names the key
    /// id involved; this one didn't, though the caller (`AesGcmBlockEncryptor.aesGcmBlockEncryptor`)
    /// always has it in scope.
    record InvalidKeyLength(String keyId, int actual, int expected) implements EncryptionError {
        @Override
        public String message() {
            return "Invalid key length for key id '" + keyId + "': " + actual + " bytes, expected " + expected;
        }
    }

    /// #253 SHOULD-FIX #5: the framed header's VERSION byte doesn't match this build's
    /// [EncryptingStorageTier#VERSION]. Written since the first cut of the wire format but never
    /// read until this fix. Recovery: run the build that wrote this version, or migrate the block
    /// (tracked separately -- #253 ships detection, not migration).
    record UnsupportedVersion(String blockId, int actualVersion, int expectedVersion) implements EncryptionError {
        @Override
        public String message() {
            return "Block " + blockId
                 + " has encryption format version " + actualVersion
                 + ", this build only supports version " + expectedVersion;
        }
    }

    /// #253 BLOCKING #3 (2026-09-04 ruling), extended by SHOULD-FIX #1 (2026-09-04 ruling):
    /// `instanceName` carries the `.encryption-enabled` marker -- either as a file at the root of its
    /// local-disk tier's directory, or as a key under its DHT tier's `<name>-blocks` namespace -- so
    /// it holds, or held, ciphertext written under `keyId`; but this boot supplies no keyring for it
    /// (`encrypted = false`, or `[storage.encryption]` absent entirely). The marker means "blocks
    /// here are encrypted"; returning the bare, unwrapped tier would hand back `AEC1...` framed bytes
    /// as plaintext on every read, and a `put` during this disabled window writes real plaintext that
    /// a later re-enable's legacy-plaintext guard cannot tell apart from the ciphertext already there
    /// (the marker already exists, so that guard short-circuits straight past it). Recovery: set
    /// `encrypted = true` (or `streams_encrypted = true`) and keep `keyId` resolvable in
    /// `[storage.encryption.keys]`, or migrate to a fresh, unmarked directory or DHT namespace
    /// (tracked separately -- #831).
    ///
    /// #1052: [Cause.Terminal] -- a definite answer read back from the store, which no retry can change.
    /// It is the one DHT encryption-marker outcome that ends the post-formation check (and `start()`);
    /// every other outcome of that check is retried.
    record EncryptedTierRequiresKeyring(String instanceName, String keyId) implements EncryptionError, Cause.Terminal {
        /// D6 (C-D6-2): the `keyId` of a refusal read from the Core KV marker, which records that a namespace is encrypted and
        /// not under which key. It names no key the operator could keep, so [#message] never tells them to keep it.
        public static final String KEY_ID_NOT_RECORDED = "<not recorded by the Core KV marker>";

        @Override
        public String message() {
            return KEY_ID_NOT_RECORDED.equals(keyId)
                   ? unrecordedKeyIdMessage()
                   : recordedKeyIdMessage();
        }

        private String recordedKeyIdMessage() {
            return "Storage instance '" + instanceName
                 + "' was encrypted under key id '" + keyId
                 + "' but no encryption keyring is configured for it now: set encrypted = true and keep key id '" + keyId
                 + "' in [storage.encryption.keys], or migrate to a fresh directory or DHT namespace (#831)";
        }

        private String unrecordedKeyIdMessage() {
            return "Storage instance '" + instanceName
                 + "' was encrypted but its key id is not recorded (the cluster marker holds none) and no encryption keyring is"
                 + " configured for it now: the namespace is encrypted; migrate to a fresh namespace, or set encrypted = true and"
                 + " supply the original keyring in [storage.encryption.keys] (#831, O-1219-ENC-A)";
        }
    }

    /// O-1219-ENC-B.am1/am2: `instanceName` is encrypted over a DHT tier (or is `streams` with `streams_encrypted` over a
    /// DHT client), and the node has no `[backup]` with a `remote`. That namespace's encryption marker lives only in Core
    /// KV; a local-only backup shares the node's failure domain and only the leader holds it, so nothing would keep the
    /// marker if the cluster lost its state. Recovery: configure `[backup]` with a `remote`, or set the instance
    /// `encrypted = false` before it holds data, or give it an S3 shared tier, whose marker lives in its bucket.
    ///
    /// [Cause.Terminal]: a boot-time configuration answer that no retry can change.
    record EncryptedDhtRequiresBackup(String instanceName) implements EncryptionError, Cause.Terminal {
        @Override
        public String message() {
            return "Storage instance '" + instanceName
                 + "' is encrypted over a DHT tier, which requires [backup] with a remote: its encryption marker lives only in"
                 + " the cluster's KV state, and a missing or local-only backup keeps no copy outside the cluster. Set"
                 + " [backup] enabled = true with a non-blank path and remote, or turn encryption off for this instance before"
                 + " it holds data (O-1219-ENC-B)";
        }
    }

    /// #253: a block was read from an encrypted tier but carries no encryption header -- the tier
    /// was enabled over pre-existing plaintext data (see [EncryptingStorageTier]'s boot-time guard,
    /// which refuses this for local disk; a DHT tier has no directory to scan and relies on this
    /// per-read check instead). Recovery: run the data-migration path (tracked separately -- #253
    /// ships detection, not migration) or restore the tier from a snapshot taken before encryption
    /// was enabled.
    record LegacyPlaintextBlock(String blockId) implements EncryptionError {
        @Override
        public String message() {
            return "Block " + blockId + " has no encryption header: tier was enabled over pre-existing plaintext data";
        }
    }

    /// A block's header names a key id absent from the node's configured keyring -- e.g. the key
    /// was removed from `[storage.encryption.keys]` while blocks encrypted under it still exist.
    /// Recovery: restore the missing key id to the keyring (it may re-enter the ring for reads
    /// without becoming the active key again).
    record UnknownKeyId(String keyId) implements EncryptionError {
        @Override
        public String message() {
            return "Unknown encryption key id: " + keyId + " (not present in the configured keyring)";
        }
    }

    /// A stored block's bytes are shorter than the minimum framed-header size -- corruption, or a
    /// non-block file placed under the tier's directory by something other than this tier.
    record MalformedHeader(String blockId, String reason) implements EncryptionError {
        @Override
        public String message() {
            return "Block " + blockId + " has a malformed encryption header: " + reason;
        }
    }

    /// #253 boot guard: an operator enabled encryption (`encrypted = true`) on a local-disk tier
    /// whose directory already holds block files and no `.encryption-enabled` marker -- i.e. it may
    /// hold plaintext blocks written before encryption was turned on. Boot refuses rather than
    /// silently starting to write ciphertext alongside unreadable-as-ciphertext plaintext. Recovery:
    /// migrate the existing directory's contents out-of-band (tracked separately -- #253 ships
    /// detection, not migration) then retry, or point `disk_path` at a fresh empty directory.
    record EnablingOverExistingPlaintext(String path, long existingBlockCount) implements EncryptionError {
        @Override
        public String message() {
            return "Refusing to enable encryption at " + path
                 + ": " + existingBlockCount
                 + " existing block(s) with no encryption marker -- tier may hold plaintext data";
        }
    }

    /// #858 C2: ONE attempt of the post-formation DHT encryption-marker get/put (run after cluster
    /// formation completes, so the DHT client can route) did not resolve within
    /// `StorageFactory#DHT_MARKER_TIMEOUT` -- distinct from [EncryptedTierRequiresKeyring] (marker
    /// present, no keyring configured): this fires when the DHT client itself never answered within the
    /// bound, so the attempt cannot tell whether a marker exists at all. It never falls through to
    /// either the encrypted or the plaintext assumption.
    ///
    /// #1052: transient, not fatal. A ring still converging produces it, so the check retries with
    /// backoff while the instance's DHT tier stays gated and the node stays not-ready -- it no longer
    /// fails `start()`.
    record DhtMarkerCheckTimedOut(String instanceName, long timeoutMillis) implements EncryptionError {
        @Override
        public String message() {
            return "DHT encryption-marker check for instance '" + instanceName
                 + "' timed out after " + timeoutMillis
                 + "ms";
        }
    }

    /// #1052: the post-formation DHT encryption-marker check for `instanceName` stopped retrying because
    /// its node was stopped before the check completed. [Cause.Terminal] so the retry loop ends instead
    /// of acting on behalf of a node that no longer exists. It says nothing about the marker itself.
    /// The instance's DHT tier was never admitted, so it stays refused.
    record DhtMarkerCheckAbandoned(String instanceName) implements EncryptionError, Cause.Terminal {
        @Override
        public String message() {
            return "DHT encryption-marker check for instance '" + instanceName
                 + "' abandoned: node stopped before the check completed";
        }
    }
}
