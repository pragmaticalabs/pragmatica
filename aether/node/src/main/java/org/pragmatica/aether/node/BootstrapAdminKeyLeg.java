// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Supplier;

import org.pragmatica.aether.http.handler.security.AuthorizationRole;
import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyAuditKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.ApiKeyKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyAuditValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.ApiKeyValue;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.LeaderKey;
import org.pragmatica.cluster.state.kvstore.LeaderValue;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.net.tcp.security.ClusterSecretDerivation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/// #290 — the cluster-write leg used by [`BootstrapAdminKeyRegistrar`]. Pure of any scheduling /
/// retry concern: it (1) checks the KV store for a key record that settles the question and resolves to
/// `None` when there is one (idempotent), or (2) produces a key, commits its hash + audit
/// entry through consensus, and resolves to `Some(plaintext)` for one-time display.
///
/// **A stored record is final.** The leg writes only when the store holds neither a [#KEY_ID] record, whatever its
/// status or role, nor any record with role ADMIN, whatever its status. When there is such a record but no valid ADMIN
/// key, the leg writes nothing and logs one WARN naming the way back: a key with role ADMIN in the configuration file of
/// every node, which takes new nodes (one at a time, started by the operator, or a whole-cluster restart). The read
/// decides what the leg attempts; the applier decides what lands: record and audit
/// entry are ONE [KVCommand.LeaderTransaction] that expects both keys absent under the committed leader, so a [#KEY_ID]
/// record committed after the read, or a change of leader, refuses the write as a whole. A refused pass fails, and the
/// registrar's next pass reads the store again.
///
/// The hash is SHA-256 hex, byte-for-byte the format
/// [`org.pragmatica.aether.http.security.KvStoreApiKeyValidator`] compares against, so the printed
/// plaintext authenticates cluster-wide via the `X-API-Key` header.
///
/// #980 — the key is DERIVED from the cluster secret via
/// [`ClusterSecretDerivation#bootstrapAdminKey`] rather than randomised, so `aether cluster
/// bootstrap` can authenticate its own quorum poll. The CLI mints the cluster secret in phase 1 and
/// the node cannot boot without it, so both sides reach the same key with none of it crossing the
/// wire. Registration is unchanged: hash + audit entry, committed through consensus at first
/// leadership, which keeps the key enumerable via `GET /api/v1/cluster/keys`, revocable and
/// auditable — the properties a boot-time injection into the validator set would have discarded.
///
/// Without a cluster secret the key stays RANDOM, exactly as before #980. That is the in-JVM
/// harness case (Ember/Forge nodes that never pass through `Main`), and the fallback is strictly
/// stronger, never weaker — a random key is unguessable; it is simply not re-derivable by an
/// operator holding the secret. Which path ran is logged.
public sealed interface BootstrapAdminKeyLeg {
    String KEY_ID = "bootstrap-admin";
    String KEY_PREFIX = ClusterSecretDerivation.BOOTSTRAP_ADMIN_KEY_PREFIX;

    int KEY_BYTES = ClusterSecretDerivation.BOOTSTRAP_ADMIN_KEY_BYTES;

    /// Build the [`BootstrapAdminKeyRegistrar`] leg bound to a live node's KV store and consensus
    /// command applier. The applier is the same `clusterNode.apply` path used by the API-key routes.
    ///
    /// @param clusterSecret this node's cluster secret, when it has one. Present for any node booted
    ///                      through `Main` (a missing secret aborts startup) and for Ember clusters;
    ///                      absent only where no secret exists at all, which selects the random key.
    static Supplier<Promise<Option<String>>> bootstrapAdminKeyLeg(Supplier<KVStore<AetherKey, AetherValue>> kvStoreSupplier,
                                                                  Supplier<Boolean> isLeader,
                                                                  Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                                  Option<String> clusterSecret) {
        return () -> attempt(kvStoreSupplier.get(), isLeader.get(), applier, clusterSecret);
    }

    private static Promise<Option<String>> attempt(KVStore<AetherKey, AetherValue> kvStore,
                                                   boolean isLeader,
                                                   Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                   Option<String> clusterSecret) {
        if (!isLeader) {
            return LegError.notLeader().promise();
        }

        if (holdsRecord(kvStore, BootstrapAdminKeyLeg::isValidAdmin)) {
            return Promise.success(Option.none());
        }

        return holdsRecord(kvStore, BootstrapAdminKeyLeg::settlesBootstrap)
               ? leaveAsStored()
               : generateAndCommit(kvStore, applier, clusterSecret);
    }

    private static boolean holdsRecord(KVStore<AetherKey, AetherValue> kvStore,
                                       BiPredicate<ApiKeyKey, ApiKeyValue> matching) {
        var found = new AtomicBoolean(false);

        kvStore.forEach(ApiKeyKey.class,
                        ApiKeyValue.class,
                        (key, value) -> found.compareAndSet(false, matching.test(key, value)));

        return found.get();
    }

    private static boolean isValidAdmin(ApiKeyKey key, ApiKeyValue value) {
        return value.isValidForAuth() && isAdmin(value);
    }

    /// A record of the bootstrap key itself, or of any ADMIN key: either means this cluster is past its first start.
    private static boolean settlesBootstrap(ApiKeyKey key, ApiKeyValue value) {
        return key.equals(ApiKeyKey.apiKeyKey(KEY_ID)) || isAdmin(value);
    }

    private static boolean isAdmin(ApiKeyValue value) {
        return AuthorizationRole.ADMIN.name().equalsIgnoreCase(value.authorizationRole());
    }

    private static Promise<Option<String>> leaveAsStored() {
        LOG.warn("Bootstrap admin key: the stored API key records include no valid ADMIN key, and a stored record is final "
                + "while the cluster has it, so no key is created. To get back in, declare an API key with role ADMIN "
                + "(authorization_role = \"ADMIN\") under [app-http.api-keys] in the configuration file of EVERY node: "
                + "replace the nodes one at a time, each by POST /api/v1/nodes/replace/<node-id> with "
                + "{\"replacement\": \"<fresh id>\"} and starting that node yourself (takes a valid key with role OPERATOR), "
                + "or restart the whole cluster and restore. Then create a new ADMIN key via /api/v1/cluster/keys. While only "
                + "some nodes have the entry, requests with that key are refused at times.");

        return Promise.success(Option.none());
    }

    private static Promise<Option<String>> generateAndCommit(KVStore<AetherKey, AetherValue> kvStore,
                                                             Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                             Option<String> clusterSecret) {
        return kvStore.getTyped(LeaderKey.INSTANCE, LeaderValue.class)
                      .async(LegError.NO_COMMITTED_LEADER)
                      .flatMap(leader -> generateAndCommit(leader, applier, clusterSecret));
    }

    private static Promise<Option<String>> generateAndCommit(LeaderValue leader,
                                                             Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                             Option<String> clusterSecret) {
        return generateKey(clusterSecret).async()
                          .flatMap(plaintext -> commit(applier, leader, plaintext));
    }

    private static Promise<Option<String>> commit(Function<List<KVCommand<AetherKey>>, Promise<List<Object>>> applier,
                                                  LeaderValue leader,
                                                  String plaintext) {
        var transactionId = UUID.randomUUID().toString();

        return applier.apply(List.of(creation(leader, transactionId, plaintext)))
                      .flatMap(results -> outcome(results, transactionId, plaintext));
    }

    private static Promise<Option<String>> outcome(List<Object> results, String transactionId, String plaintext) {
        return accepted(results, transactionId)
               ? Promise.success(Option.some(plaintext))
               : LegError.WRITE_REFUSED.promise();
    }

    private static KVCommand<AetherKey> creation(LeaderValue leader, String transactionId, String plaintext) {
        var recordKey = ApiKeyKey.apiKeyKey(KEY_ID);
        var keyValue = ApiKeyValue.apiKeyValue(KEY_ID, hashKey(plaintext), 0L, AuthorizationRole.ADMIN.name());
        var auditKey = ApiKeyAuditKey.apiKeyAuditKey(KEY_ID + "-" + System.currentTimeMillis());
        var auditValue = ApiKeyAuditValue.apiKeyAuditValue(KEY_ID,
                                                           ApiKeyAuditValue.ACTION_CREATED,
                                                           "cluster-formation-bootstrap");

        return new KVCommand.LeaderTransaction<AetherKey, AetherValue>(recordKey,
                                                                       transactionId,
                                                                       leader,
                                                                       List.of(),
                                                                       List.of(whenAbsent(recordKey, keyValue),
                                                                               whenAbsent(auditKey, auditValue)));
    }

    private static KVCommand.Mutation<AetherKey, AetherValue> whenAbsent(AetherKey key, AetherValue value) {
        return new KVCommand.Mutation<>(key, Option.none(), Option.some(value));
    }

    private static boolean accepted(List<Object> results, String transactionId) {
        return results.stream()
                      .filter(KVCommand.TransactionResult.class::isInstance)
                      .map(KVCommand.TransactionResult.class::cast)
                      .anyMatch(result -> result.transactionId()
                                                .equals(transactionId) && result.accepted());
    }

    /// #980 — derived from the cluster secret when the node has one, random otherwise. A blank
    /// secret is treated as absent: `BootstrapContext` defaults it to `""`, and deriving a
    /// cluster-wide ADMIN credential from the empty string would be a fixed, publicly-computable key.
    private static Result<String> generateKey(Option<String> clusterSecret) {
        return clusterSecret.filter(secret -> !secret.isBlank())
                            .map(BootstrapAdminKeyLeg::derivedKey)
                            .or(() -> Result.success(randomKey()));
    }

    private static Result<String> derivedKey(String clusterSecret) {
        LOG.info("Bootstrap admin key: deriving from the cluster secret (HKDF info label '{}')",
                 ClusterSecretDerivation.BOOTSTRAP_ADMIN_KEY_INFO);

        return ClusterSecretDerivation.bootstrapAdminKey(clusterSecret);
    }

    /// WARN, not INFO, and deliberately blunt about the consequence. This branch is a FAIL-OPEN: it
    /// substitutes a plausible-looking credential for the derivation that did not happen, and the
    /// operator-visible result is `aether cluster bootstrap` taking a 401 from a healthy cluster —
    /// **precisely the defect #980 exists to fix**, with nothing saying the derived path was skipped.
    /// A silent substitution that masks a refusal is a shape this project has shipped before, so the
    /// message names what did not happen, what will break because of it, and how to fix it.
    ///
    /// **Reachability, stated precisely — "unreachable in production" is too strong.** There are two
    /// routes to an empty secret and only the first is closed:
    ///
    ///   - **Via the boot path: unreachable.** A node with no cluster secret does not boot — `Main.run`
    ///     `.expect`s `resolveTls`, which fails with `MISSING_CLUSTER_SECRET`. Verified rather than
    ///     asserted by `MainClusterSecretStampTest#resolveTls_noClusterSecretAnywhere_failsSoTheNodeCannotBoot`,
    ///     with `#resolveTls_clusterSecretConfigured_succeeds` as its control.
    ///   - **Via a SKIPPED STAMP: reachable, on a node holding a perfectly good secret.**
    ///     `AetherNodeConfig.clusterSecret` is stamped separately in `Main.run`
    ///     ([`Main#withResolvedClusterSecret`]); if that stamp is skipped the `Option` arrives empty
    ///     even though the secret was present and valid the whole time. That call site is the one hunk
    ///     no in-JVM test can defend — deleting it leaves the suite green — and mutating the
    ///     equivalent `AetherNode` and `EmberCluster` hunks degrades into exactly this branch, with
    ///     the probe reporting that the node minted a random key.
    ///
    /// So this WARN is not cosmetic: it is the **compensating control** for the one gap no test
    /// covers. Where a test would otherwise stand, this diagnostic stands instead — which is why it is
    /// WARN and not INFO, and why the branch warns rather than being deleted.
    private static String randomKey() {
        LOG.warn("Bootstrap admin key: NO CLUSTER SECRET — the key was NOT derived and is RANDOM. "
                + "`aether cluster bootstrap` derives its credential from the cluster secret, so it "
                + "CANNOT match this key and its quorum poll will fail authentication with 401. The "
                + "key is still enumerable and revocable via /api/v1/cluster/keys and is printed once "
                + "below. Set `[tls] cluster_secret` or AETHER_CLUSTER_SECRET so the key is derived.");
        var bytes = new byte[KEY_BYTES];

        RANDOM.nextBytes(bytes);

        return KEY_PREFIX + Base64.getUrlEncoder()
                                  .withoutPadding()
                                  .encodeToString(bytes);
    }

    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-EX-01"})
    static String hashKey(String key) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            var hash = digest.digest(key.getBytes(StandardCharsets.UTF_8));

            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 not available", e);
        }
    }

    Logger LOG = LoggerFactory.getLogger(BootstrapAdminKeyLeg.class);
    SecureRandom RANDOM = new SecureRandom();

    enum LegError implements org.pragmatica.lang.Cause {
        NOT_LEADER("Bootstrap admin key: node is not leader"),
        NO_COMMITTED_LEADER("Bootstrap admin key: no leader is committed yet"),
        WRITE_REFUSED("Bootstrap admin key: the write was not accepted; the store is read again on the next pass");
        private final String message;
        LegError(String message) {
            this.message = message;
        }
        static LegError notLeader() {
            return NOT_LEADER;
        }
        @Override
        public String message() {
            return message;
        }
    }

    record unused() implements BootstrapAdminKeyLeg {}
}
