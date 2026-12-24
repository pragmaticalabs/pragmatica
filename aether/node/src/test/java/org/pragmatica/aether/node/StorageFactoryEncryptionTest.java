// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.dht.DHTClient;
import org.pragmatica.dht.Partition;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.storage.BlockEncryptor;
import org.pragmatica.storage.BlockId;
import org.pragmatica.storage.EncryptingStorageTier;
import org.pragmatica.storage.EncryptionError;
import org.pragmatica.storage.EncryptionKeyring;
import org.pragmatica.storage.LocalDiskTier;

import static java.util.Arrays.copyOf;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.Option.option;
import static org.pragmatica.lang.Unit.unit;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #253: proves `StorageFactory` wires [org.pragmatica.storage.EncryptingStorageTier] around the
/// tiers the per-instance config actually asks for -- and around no others.
///
/// `StorageInstance` exposes no `tiers()` accessor, so every assertion here is BEHAVIOURAL: write a
/// block through the assembled instance, then read the bytes the backing tier actually stored
/// (straight off the temp disk directory, or straight out of the fake DHT client's map) and compare
/// them against the plaintext. Byte-equal proves plaintext at rest; not-equal proves ciphertext.
/// Reading through the tier itself would decrypt transparently and prove nothing.
///
/// The raw-disk technique (and the `randomKey`/`singleKeyRing` helper shapes) mirror
/// `EncryptingStorageTierTest` in `integrations/storage`; those helpers are private to that class in
/// another module's test tree, so they are rewritten rather than reused -- the same duplication
/// precedent `StorageMaintenanceWiringTest`'s `InMemoryDHTClient` already records.
///
/// #253 BLOCKING #1 (2026-09-04 ruling): `createAll` now returns `Result<Map<String, StorageSetup>>`
/// instead of a plain `Map` -- every call site below that expects success unwraps the `Result`
/// (mirroring how `defaultStreamStorage`'s four-arg overload was already tested), and
/// [#createAll_fails_whenDiskAlreadyHoldsPlaintextAndEncryptionRequested] replaces the old
/// `createAll_omitsInstance_...` test that pinned the pre-ruling drop-and-continue behaviour.
class StorageFactoryEncryptionTest {
    private final ScriptedMarkerKv markers = ScriptedMarkerKv.scriptedMarkerKv()
                                                             .attestingCoverage();

    private static final byte[] PLAINTEXT = "storage-factory-plaintext-block-253".getBytes(StandardCharsets.UTF_8);
    private static final long MEMORY_MAX_BYTES = 8L * 1024 * 1024;
    private static final long DISK_MAX_BYTES = 64L * 1024 * 1024;
    private static final String INSTANCE = "vault";
    private static final String NODE_ID = "node-1";
    private static final String ARTIFACTS = "artifacts";
    private static final String CONTENT = "content";
    private static final String STREAMS = "streams";
    private static final String STREAM_SEGMENTS_PREFIX = "stream-segments";
    /// #858 C2 test seam bound -- far below the 30s production `DHT_MARKER_TIMEOUT` so the
    /// never-responding-client test proves the timeout cause in milliseconds. Mirrors
    /// `MavenProtocolRoutesTimeoutTest`'s injected `SHORT_TIMEOUT`.
    private static final TimeSpan SHORT_MARKER_TIMEOUT = timeSpan(150).millis();

    private static final int LATE_DHT_TRIALS = 25;

    @TempDir
    Path tempDir;

    private static byte[] randomKey() {
        var key = new byte[32];

        new SecureRandom().nextBytes(key);

        return key;
    }

    private static EncryptionKeyring singleKeyRing(String keyId) {
        return EncryptionKeyring.encryptionKeyring(Map.of(keyId, BlockEncryptor.aesGcm(randomKey(), keyId).unwrap()), keyId)
                                 .unwrap();
    }

    /// Each instance gets its OWN snapshot directory beside its disk directory. This fixture used to hand every
    /// instance the one `tempDir/snapshots` -- the shared-directory configuration #856 now refuses at boot, so
    /// it was encoding that defect rather than testing encryption.
    private StorageConfig storageConfigAt(Path diskPath, boolean encrypted) {
        return StorageConfig.storageConfig(MEMORY_MAX_BYTES,
                                            DISK_MAX_BYTES,
                                            diskPath.toString(),
                                            diskPath.resolveSibling(diskPath.getFileName() + "-snapshots").toString(),
                                            1000,
                                            "60s",
                                            5,
                                            "",
                                            encrypted);
    }

    /// Mirrors `LocalDiskTier`'s own private `blockPath` sharding (`{base}/{hex[0:2]}/{hex[2:4]}/{hex}`)
    /// so a test can inspect what landed on disk without going through the (possibly encrypting) tier.
    private static Path rawBlockPath(Path base, BlockId id) {
        var hex = id.hexString();

        return base.resolve(hex.substring(0, 2))
                   .resolve(hex.substring(2, 4))
                   .resolve(hex);
    }

    /// Seeds `dir` with a block written through the RAW, unwrapped disk tier -- i.e. exactly what a
    /// prior unencrypted boot of this instance would have left behind.
    private static void seedRawPlaintextBlock(Path dir) {
        LocalDiskTier.localDiskTier(dir, DISK_MAX_BYTES)
                     .unwrap()
                     .put(BlockId.blockId(PLAINTEXT).unwrap(), PLAINTEXT)
                     .await()
                     .onFailure(cause -> fail("seeding a raw plaintext block failed: " + cause.message()));
    }

    /// Runs the post-formation admission step production runs in `AetherNode.start()` -- resolving
    /// this instance's `readGate` via [StorageFactory#verifyKvMarker].
    ///
    /// #858 gated `DhtStorageTier.get()` on that gate; **#874 extended the gate to `put`, `delete` and
    /// `exists` as well**, because `AetherNode.start()` brings the HTTP servers up before
    /// `verifyDhtMarkers()` runs and an ungated `put` could persist a plaintext block into a namespace
    /// whose marker says encrypted. So ANY tier operation issued before admission -- read or write --
    /// now sits out the 30s bound and fails `StorageError.TierNotAdmitted`. Call this immediately after
    /// `createAll` in any test that touches a DHT-backed tier, before the first read OR write.
    private void admitDhtTier(StorageFactory.StorageSetup setup) {
        setup.dhtMarkerCheck()
             .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                               .await()
                                               .onFailure(cause -> fail("admitting the DHT tier for instance '"
                                                                        + setup.name() + "' failed: " + cause.message())));
    }

    private static BlockId writeThrough(StorageFactory.StorageSetup setup) {
        return setup.instance()
                    .put(PLAINTEXT)
                    .await()
                    .onFailure(cause -> fail("put through the assembled instance failed: " + cause.message()))
                    .unwrap();
    }

    /// #874: `put` is now gated on the same `readGate` as `get` (previously ungated) -- a raw
    /// `writeThrough` against a DHT-backed instance must first resolve the marker check the way
    /// `AetherNode.start()` does post-formation, or `admission()` blocks it for the full 30s
    /// `admissionTimeout` and fails with `StorageError.TierNotAdmitted`. Mirrors the
    /// `dhtMarkerCheck()`/`verifyKvMarker` sequence the read-side tests below already use
    /// (`verifyKvMarker_fails_...`, `createAll_stillRefusesLegacyPlaintextBlock_...`). A no-op for
    /// instances with no DHT tier (`dhtMarkerCheck()` empty).
    private void admitDhtMarker(StorageFactory.StorageSetup setup) {
        setup.dhtMarkerCheck()
             .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                .await()
                                                .onFailure(cause -> fail("verifying the DHT marker failed: " + cause.message())));
    }

    private static void assertCiphertextAtRest(byte[] stored, String where) {
        assertThat(stored).as("%s must hold ciphertext, not the plaintext block", where)
                          .isNotEqualTo(PLAINTEXT);
        assertThat(new String(stored, StandardCharsets.UTF_8))
                .as("%s must not contain the plaintext anywhere in the framed block", where)
                .doesNotContain(new String(PLAINTEXT, StandardCharsets.UTF_8));
    }

    private static void assertPlaintextAtRest(byte[] stored, String where) {
        assertThat(stored).as("%s must hold the block verbatim -- this instance did not opt into encryption", where)
                          .isEqualTo(PLAINTEXT);
    }

    /// Review round 2 (NOTE 7): every `Map.of()` case below leaves BOTH synthesized defaults
    /// (`artifacts`, and `content` as its sibling) on a disk root that cannot be created, so each
    /// degrades to memory+DHT (`handleDiskTierUnavailable`). #1276: that root used to be the production
    /// default's machine-global `/data/aether/...`, and the cases relied on `/data` not being writable. On
    /// a host where it WAS writable, a keyring-present case stamped `.encryption-enabled` onto the real
    /// disk and every later keyring-absent run refused to boot, in this tree and in every other one. The
    /// root is now injected through `StorageFactory.createAll`'s `defaults` overload and sits under a
    /// regular file in this test's `@TempDir` ([HermeticStorage]), so it is uncreatable on every host,
    /// root included. This check pins that the fixture still has that shape before any case relies on it.
    private void requireDefaultDiskRootUnwritable() {
        var blocker = tempDir.resolve(HermeticStorage.BLOCKER_FILE);
        var diskRoot = Path.of(synthesisDefaults().diskPath());

        assertThat(Files.isRegularFile(blocker) && diskRoot.startsWith(blocker))
                .as("PRECONDITION: the synthesized defaults' disk root %s must sit under the regular file %s, so "
                    + "no directory can be created for it and the cases below exercise the degraded "
                    + "memory+DHT path", diskRoot, blocker)
                .isTrue();
    }

    /// #1276: the defaults `createAll` synthesizes `artifacts`/`content` from, rooted in this test's
    /// `@TempDir` rather than the machine-global production default.
    private StorageConfig synthesisDefaults() {
        return HermeticStorage.synthesisDefaultsIn(tempDir);
    }

    private Map<String, StorageFactory.StorageSetup> createAllOrFail(Map<String, StorageConfig> configs,
                                                                      Option<DHTClient> dhtClient,
                                                                      Option<EncryptionKeyring> keyring) {
        return StorageFactory.createAll(configs, NODE_ID, dhtClient, keyring, synthesisDefaults())
                              .onFailure(cause -> fail("createAll must succeed: " + cause.message()))
                              .unwrap();
    }

    /// Ends a run of the node: its mounts are free for the next boot only after this.
    private static Unit shutDown(Map<String, StorageFactory.StorageSetup> setups) {
        setups.values().forEach(setup -> setup.instance().shutdown());

        return unit();
    }

    @Test
    void createAll_encryptsDiskTier_whenInstanceConfigEncryptedAndKeyringPresent() throws IOException {
        var diskDir = tempDir.resolve("vault-disk");
        var setups = createAllOrFail(Map.of(INSTANCE, storageConfigAt(diskDir, true)), Option.none(), Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(INSTANCE);

        var blockId = writeThrough(setups.get(INSTANCE));

        assertCiphertextAtRest(Files.readAllBytes(rawBlockPath(diskDir, blockId)), "the disk tier");
    }

    /// The critical anti-regression pin, and the exact inverse of the test above: same keyring, same
    /// factory call, only `encrypted` flipped. Mutation target is `createOne`'s
    /// `var effectiveKeyring = config.encrypted() ? keyring : Option.<EncryptionKeyring>empty();` --
    /// drop that gate and mere keyring PRESENCE starts encrypting instances that never asked for it,
    /// which this test catches and the encrypted-case test above cannot.
    @Test
    void createAll_leavesDiskTierPlaintext_whenInstanceConfigNotEncrypted_evenWithKeyringPresent() throws IOException {
        var diskDir = tempDir.resolve("vault-disk-plain");
        var setups = createAllOrFail(Map.of(INSTANCE, storageConfigAt(diskDir, false)), Option.none(), Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(INSTANCE);

        var blockId = writeThrough(setups.get(INSTANCE));

        assertPlaintextAtRest(Files.readAllBytes(rawBlockPath(diskDir, blockId)), "the disk tier");
    }

    /// #253 ruling (2026-09-04): an operator who turns on `[storage.encryption]` must not have the
    /// auto-created default `artifacts` instance (no explicit `[storage.artifacts]` section) silently
    /// stay plaintext -- `defaultArtifactsConfig` now carries `encrypted = keyring.isPresent()`, the
    /// same outcome as an explicit `encrypted = true` section. This replaces the pre-ruling behaviour
    /// (see the plaintext-when-absent counterpart below), which is now the anti-regression pin for the
    /// OPPOSITE gate: mere keyring PRESENCE must still cover this instance.
    ///
    /// Deliberately asserted on the DHT tier rather than the disk tier: the synthesized default's
    /// `diskPath` is the fixed absolute `/data/aether/storage`, which is not creatable in a test
    /// sandbox, so `handleDiskTierUnavailable` degrades this instance to memory+DHT and there is no
    /// file to read. That degraded path is precisely where the coverage matters -- `maybeEncryptDht`
    /// applies the keyring on BOTH the disk-available and disk-unavailable branches, so an
    /// encryption gate removed from `createOne` (or from `defaultArtifactsConfig`) shows up here as
    /// plaintext in the DHT store regardless of whether the default disk path happens to be writable
    /// on the host.
    @Test
    void createAll_synthesizedDefaultArtifacts_isEncrypted_whenKeyringPresent() {
        var dhtClient = new InMemoryDHTClient();
        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(ARTIFACTS);

        admitDhtMarker(setups.get(ARTIFACTS));

        var blockId = writeThrough(setups.get(ARTIFACTS));
        var stored = dhtClient.rawValue("artifacts-blocks", blockId);

        assertThat(stored.isPresent()).as("the DHT tier is always present when a client is supplied, on both "
                                          + "the disk-available and the degraded memory+DHT path")
                                      .isTrue();
        stored.onPresent(raw -> assertCiphertextAtRest(raw, "the synthesized 'artifacts' DHT tier"));
    }

    /// The exact inverse of the test above, same shape as
    /// `createAll_leavesDiskTierPlaintext_whenInstanceConfigNotEncrypted_evenWithKeyringPresent`:
    /// with no keyring supplied at all, `defaultArtifactsConfig(false)` must still delegate to plain,
    /// unencrypted storage -- there is no keyring to gate on, so `createOne`'s effective keyring is
    /// empty regardless of the `encrypted` flag's value.
    @Test
    void createAll_synthesizedDefaultArtifacts_staysPlaintext_whenKeyringAbsent() {
        var dhtClient = new InMemoryDHTClient();
        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.none());

        assertThat(setups).containsKey(ARTIFACTS);

        admitDhtMarker(setups.get(ARTIFACTS));

        var blockId = writeThrough(setups.get(ARTIFACTS));
        var stored = dhtClient.rawValue("artifacts-blocks", blockId);

        assertThat(stored.isPresent()).as("the DHT tier is always present when a client is supplied, on both "
                                          + "the disk-available and the degraded memory+DHT path")
                                      .isTrue();
        stored.onPresent(raw -> assertPlaintextAtRest(raw, "the synthesized 'artifacts' DHT tier"));
    }

    /// #1276: the synthesized `artifacts` instance takes its disk path from the `defaults` handed to
    /// `createAll`, never from `StorageConfig.storageConfig()`. Every hermetic case in this class depends
    /// on that: if the injected defaults were ignored, they would silently fall back to the machine-global
    /// `/data/aether/...` again. The check is on disk, with a WRITABLE injected root: the block must land
    /// under it. That holds on every host. Where `/data` is unwritable the production default would
    /// degrade to memory+DHT and write no file; where it is writable the file would land in `/data`.
    @Test
    void createAll_synthesizedArtifacts_takesDiskPathFromInjectedDefaults() {
        var defaults = HermeticStorage.storageConfigAt(tempDir.resolve("injected-defaults"), false);
        var setups = StorageFactory.createAll(Map.of(), NODE_ID, Option.none(), Option.none(), defaults)
                                    .onFailure(cause -> fail("createAll must succeed: " + cause.message()))
                                    .unwrap();

        var blockId = writeThrough(setups.get(ARTIFACTS));

        assertThat(Files.exists(rawBlockPath(Path.of(defaults.diskPath()), blockId)))
                .as("the synthesized 'artifacts' block must land under the injected defaults' diskPath %s, not "
                    + "under the production default", defaults.diskPath())
                .isTrue();
    }

    /// #783 C1 (2026-09-04 ruling): `content`'s synthesized default `diskPath` must be a SIBLING of
    /// wherever `artifacts` actually resolves, never the bare `StorageConfig.storageConfig()` default
    /// -- `assembleSetup` reads `config.snapshotPath()`/tier `basePath` directly with no per-instance
    /// subdirectory of its own, so two instances sharing a basePath would collide both their disk
    /// blocks (files could be overwritten across instances -- block content is keyed only by hash,
    /// not by owning instance) and `LocalDiskTier.calculateUsedBytes()`'s directory-walk accounting.
    ///
    /// Uses an EXPLICIT, writable `[storage.artifacts]` temp-dir config rather than leaving BOTH
    /// `artifacts` and `content` to their bare defaults: `StorageConfig.storageConfig()`'s hardcoded
    /// default (`/data/aether/storage`) is not creatable in a test sandbox, so a default-only setup
    /// degrades both instances to memory+DHT via `handleDiskTierUnavailable` and there is no disk
    /// write to inspect. `defaultContentConfig` derives from `configs.get("artifacts")` OR the same
    /// hardcoded default via the identical `Option.option(...).or(defaults)` branch either way, so an
    /// explicit config here exercises the exact same sibling-derivation code the bare-default case
    /// would, while actually letting this test write real files and assert on them.
    @Test
    void createAll_synthesizedContent_usesSiblingDiskPath_distinctFromArtifacts() throws IOException {
        var artifactsDir = tempDir.resolve("artifacts-explicit");
        var setups = createAllOrFail(Map.of(ARTIFACTS, storageConfigAt(artifactsDir, false)), Option.none(), Option.none());

        assertThat(setups).containsKeys(ARTIFACTS, CONTENT);

        var artifactsBlockId = writeThrough(setups.get(ARTIFACTS));
        var contentBlockId = writeThrough(setups.get(CONTENT));

        var artifactsBlockPath = rawBlockPath(artifactsDir, artifactsBlockId);
        var expectedContentBlocksDir = artifactsDir.resolveSibling(CONTENT).resolve("blocks");
        var contentBlockPath = rawBlockPath(expectedContentBlocksDir, contentBlockId);

        assertThat(Files.exists(artifactsBlockPath)).as("artifacts' block must land under its explicit diskPath")
                                                     .isTrue();
        assertThat(Files.exists(contentBlockPath)).as("content's synthesized default diskPath must be the SIBLING "
                                                       + "'content/blocks' directory next to artifacts' own diskPath "
                                                       + "(#783 C1), not the bare StorageConfig default")
                                                   .isTrue();
        assertThat(contentBlockPath).as("distinct basePaths: content's block file must not live anywhere under "
                                        + "artifacts' own disk directory tree")
                                    .isNotEqualTo(artifactsBlockPath);

        // Review round 2 (NOTE 9): the snapshot half of the sibling derivation had no red-on-revert --
        // no test read a snapshot file. `forceSnapshot` writes synchronously into the configured
        // `snapshotPath`, so the file landing under the sibling `content/snapshots` directory (and not
        // under artifacts' tree) pins `defaultContentConfig`'s `resolve("snapshots")`.
        setups.get(CONTENT).snapshotManager().forceSnapshot();

        var expectedContentSnapshotsDir = artifactsDir.resolveSibling(CONTENT).resolve("snapshots");

        assertThat(Files.isDirectory(expectedContentSnapshotsDir)).as("content's synthesized default snapshotPath must "
                                                                       + "be the sibling 'content/snapshots' directory")
                                                                   .isTrue();
        try (var entries = Files.list(expectedContentSnapshotsDir)) {
            assertThat(entries.anyMatch(Files::isRegularFile)).as("forceSnapshot must have written at least one snapshot "
                                                                  + "file there")
                                                              .isTrue();
        }
        assertThat(expectedContentSnapshotsDir.startsWith(artifactsDir)).as("content's snapshots must not live under "
                                                                            + "artifacts' own directory tree")
                                                                        .isFalse();
    }

    /// #783 C2 (2026-09-04 ruling): the DHT tier's key prefix is `<instance name>-blocks`
    /// (`StorageFactory.buildTiers`), unchanged by this fix -- so a block written under the OLD
    /// keyring-less `defaultContentStorage`'s DHT namespace (`content-blocks`, seeded here raw,
    /// bypassing the tier, exactly as that retired path would have left it) must still resolve
    /// through the NEW synthesized `content` instance. If it didn't, every DHT-durable content block
    /// written before this change would become permanently unreachable the moment a node upgrades.
    @Test
    void createAll_synthesizedContent_readsPreExistingBlock_underOldContentBlocksDhtPrefix() {
        var dhtClient = new InMemoryDHTClient();
        var legacyBlockId = BlockId.blockId(PLAINTEXT).unwrap();

        dhtClient.put(CONTENT + "-blocks/" + legacyBlockId.hexString(), PLAINTEXT)
                 .await()
                 .onFailure(cause -> fail("seeding a raw legacy content block failed: " + cause.message()));

        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.none());

        assertThat(setups).containsKey(CONTENT);

        // #858: `DhtStorageTier.get()` is gated on a per-instance `readGate` that ONLY
        // `StorageFactory.verifyKvMarker` resolves -- the post-formation step `AetherNode.start()`
        // runs before the node reports ready. `createAll` alone never resolves it, so without this
        // call the read below sits out the tier's 30s admission bound and then fails with
        // `StorageError.TierNotAdmitted` instead of exercising the namespace-compatibility property
        // this test pins. Verifying first is exactly what production does, in the same order.
        setups.get(CONTENT)
              .dhtMarkerCheck()
              .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                .await()
                                                .onFailure(cause -> fail("verifying content's DHT marker failed: "
                                                                         + cause.message())));

        setups.get(CONTENT)
              .instance()
              .get(legacyBlockId)
              .await()
              .onFailure(cause -> fail("a block written under the OLD 'content-blocks' DHT prefix must still be "
                                       + "reachable through the NEW synthesized 'content' instance (#783 C2): "
                                       + cause.message()))
              .onSuccess(opt -> {
                  assertThat(opt.isPresent()).as("the legacy block must resolve, not silently miss").isTrue();
                  opt.onPresent(bytes -> assertThat(bytes).isEqualTo(PLAINTEXT));
              });
    }

    /// #783 review F2 -- the UPGRADE direction, and the one that breaks. The compat test above pins
    /// keyring-ABSENT: a pre-existing plaintext content block stays readable. This pins its inverse,
    /// which is what an operator who already runs `[storage.encryption]` actually hits.
    ///
    /// Because the synthesized config takes `encrypted = keyring.isPresent()`, upgrading to #783 flips
    /// `content` to encrypted with NO config change. The DHT tier has no directory to scan, so there is
    /// no forward-direction boot guard (`EncryptingStorageTier`'s class doc says the forward direction
    /// relies solely on the per-read checks) and `verifyKvMarker` stamps the namespace
    /// unconditionally. Every pre-upgrade content block then fails per-read.
    ///
    /// What this test pins is that the failure is LOUD and typed -- `EncryptionError.LegacyPlaintextBlock`
    /// -- and never a silent pass-through of unauthenticated bytes to the caller. That distinction is the
    /// whole safety property: handing `AEC1`-framed or unverified bytes back as content is the #874 class
    /// of defect. Fail-closed here means the operator gets an error instead of corrupt content.
    ///
    /// This is a KNOWN LIMITATION, not a fix: #253 ships detection, not migration, so there is no path
    /// that re-encrypts those blocks. Documented in `known-limitations.md` and this ticket's changelog
    /// fragment; the migration path is #831.
    @Test
    void createAll_synthesizedContent_failsClosedOnPreExistingPlaintext_whenKeyringPresent() {
        var dhtClient = new InMemoryDHTClient();
        var legacyBlockId = BlockId.blockId(PLAINTEXT).unwrap();

        dhtClient.put(CONTENT + "-blocks/" + legacyBlockId.hexString(), PLAINTEXT)
                 .await()
                 .onFailure(cause -> fail("seeding a raw legacy content block failed: " + cause.message()));

        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(CONTENT);

        // Same post-formation step production runs (see the compat test above); it also WRITES the
        // marker here, which is exactly the unconditional forward-direction stamp this test documents.
        setups.get(CONTENT)
              .dhtMarkerCheck()
              .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                .await()
                                                .onFailure(cause -> fail("writing content's DHT marker failed: "
                                                                         + cause.message())));

        setups.get(CONTENT)
              .instance()
              .get(legacyBlockId)
              .await()
              .onSuccess(value -> fail("a pre-upgrade PLAINTEXT content block must never be handed back once the "
                                       + "namespace has been flipped to encrypted -- returning it would serve "
                                       + "unauthenticated bytes as content. Got: " + value))
              .onFailure(cause -> assertThat(cause).as("the upgrade hazard must surface as a typed, fail-closed "
                                                       + "encryption error, not a miss and not a pass-through")
                                                   .isInstanceOf(EncryptionError.LegacyPlaintextBlock.class));
    }

    /// A6: a plaintext DHT tier stores the block content itself, so its reads take the verified single-replica
    /// path. Red when the factory builds plaintext DHT tiers as opaque.
    @Test
    void createAll_plaintextDhtTier_readsThroughTheContentAddressedPath() {
        var dhtClient = new InMemoryDHTClient();
        var blockId = BlockId.blockId(PLAINTEXT).unwrap();

        dhtClient.put(CONTENT + "-blocks/" + blockId.hexString(), PLAINTEXT).await();
        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.none());

        admitDhtMarker(setups.get(CONTENT));

        var read = setups.get(CONTENT).instance().get(blockId).await().unwrap();

        assertThat(read.unwrap()).isEqualTo(PLAINTEXT);
        assertThat(dhtClient.contentAddressedReads.get()).isEqualTo(1);
    }

    /// A6: an encrypted DHT tier stores ciphertext, whose hash is not the block id, so its reads must keep the
    /// quorum path — a content-addressed read would reject every copy. The block is written through one setup and
    /// read through a second one sharing only the DHT, so the read cannot be served from memory. Red when the
    /// factory builds encrypted DHT tiers as content-addressed.
    @Test
    void createAll_encryptedDhtTier_readsThroughTheQuorumPath_andDecrypts() {
        var dhtClient = new InMemoryDHTClient();
        var keyring = singleKeyRing("key-1");
        requireDefaultDiskRootUnwritable();

        var writer = createAllOrFail(Map.of(), Option.some(dhtClient), Option.some(keyring));

        admitDhtMarker(writer.get(CONTENT));

        var blockId = writeThrough(writer.get(CONTENT));
        var reader = createAllOrFail(Map.of(), Option.some(dhtClient), Option.some(keyring));

        admitDhtMarker(reader.get(CONTENT));

        var read = reader.get(CONTENT).instance().get(blockId).await().unwrap();

        assertThat(read.unwrap()).as("the ciphertext came back through the DHT and decrypted").isEqualTo(PLAINTEXT);
        assertThat(dhtClient.contentAddressedReads.get()).isZero();
    }

    /// #783 C4 (2026-09-04 ruling): `content`'s synthesized default must be covered by the SAME
    /// keyring-presence gate as `artifacts` (the pair above) -- the retired keyring-less
    /// `defaultContentStorage` could never be encrypted regardless of `[storage.encryption]`; routing
    /// `content` through `createOne` fixes that. Asserted on the DHT tier for the same reason as the
    /// artifacts pair: the synthesized default's diskPath is the fixed `/data/aether/content`
    /// (sibling of the equally-fixed artifacts default), not creatable in a test sandbox, so this
    /// degrades to memory+DHT and `maybeEncryptDht` is the gate actually exercised.
    @Test
    void createAll_synthesizedDefaultContent_isEncrypted_whenKeyringPresent() {
        var dhtClient = new InMemoryDHTClient();
        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(CONTENT);

        admitDhtTier(setups.get(CONTENT));

        var blockId = writeThrough(setups.get(CONTENT));
        var stored = dhtClient.rawValue(CONTENT + "-blocks", blockId);

        assertThat(stored.isPresent()).as("the DHT tier is always present when a client is supplied, on both "
                                          + "the disk-available and the degraded memory+DHT path")
                                      .isTrue();
        stored.onPresent(raw -> assertCiphertextAtRest(raw, "the synthesized 'content' DHT tier"));
    }

    /// The exact inverse of the test above, same shape as
    /// `createAll_synthesizedDefaultArtifacts_staysPlaintext_whenKeyringAbsent`: with no keyring
    /// supplied at all, `defaultContentConfig(configs, false)` must still delegate to plain,
    /// unencrypted storage.
    @Test
    void createAll_synthesizedDefaultContent_staysPlaintext_whenKeyringAbsent() {
        var dhtClient = new InMemoryDHTClient();
        requireDefaultDiskRootUnwritable();

        var setups = createAllOrFail(Map.of(), Option.some(dhtClient), Option.none());

        assertThat(setups).containsKey(CONTENT);

        admitDhtTier(setups.get(CONTENT));

        var blockId = writeThrough(setups.get(CONTENT));
        var stored = dhtClient.rawValue(CONTENT + "-blocks", blockId);

        assertThat(stored.isPresent()).isTrue();
        stored.onPresent(raw -> assertPlaintextAtRest(raw, "the synthesized 'content' DHT tier"));
    }

    /// #253 BLOCKING #1 (2026-09-04 ruling): replaces the pre-ruling `createAll_omitsInstance_...`
    /// test. `createAll` now returns `Result` and a per-instance construction failure -- enabling
    /// encryption over a directory that already holds unmarked plaintext, exactly like
    /// `EncryptingStorageTier#wrapLocalDisk`'s refusal -- aborts the WHOLE call rather than silently
    /// dropping just that one instance from the map and letting boot continue on whatever was left
    /// (the old behaviour, and BLOCKING #1's root cause paired with `AetherNode`'s now-removed
    /// `defaultArtifactStorage` fallback). `createOne` wraps the failure with the instance name via
    /// `mapError`, so the top-level cause names "vault" and its `source()` carries the original
    /// `EncryptionError.EnablingOverExistingPlaintext` unwrapped underneath.
    @Test
    void createAll_fails_whenDiskAlreadyHoldsPlaintextAndEncryptionRequested() {
        var diskDir = tempDir.resolve("vault-legacy-disk");

        seedRawPlaintextBlock(diskDir);

        var result = StorageFactory.createAll(Map.of(INSTANCE, storageConfigAt(diskDir, true)),
                                              NODE_ID,
                                              Option.none(),
                                              Option.some(singleKeyRing("key-1")), synthesisDefaults());

        assertThat(result.isFailure()).as("an instance whose encryption enablement was refused must fail the "
                                          + "whole boot, not be silently dropped from the map")
                                      .isTrue();
        result.onFailure(cause -> {
            assertThat(cause.message()).as("the aggregate failure must name the failing instance")
                                       .contains(INSTANCE);
            assertThat(cause.source().isPresent()).as("the original refusal cause must be reachable underneath the "
                                                       + "instance-name wrapping")
                                                  .isTrue();
            assertThat(cause.source().unwrap()).isInstanceOf(EncryptionError.EnablingOverExistingPlaintext.class);
        });
    }

    /// #253 review round 3 SHOULD-FIX (2026-09-04 ruling), updated by #858: previously pinned an
    /// ordering fix where [#maybeEncryptDht]'s marker WRITE had to run only after the disk-side
    /// guard succeeded, never before it -- an eagerly-evaluated write could otherwise orphan a DHT
    /// marker on a boot the disk guard went on to refuse. #858 eliminates the hazard structurally
    /// rather than by reordering: `maybeEncryptDht` now performs no I/O at all -- it only builds an
    /// in-memory tier and a `EncryptionMarkerCheck` descriptor; the marker write itself happens exclusively
    /// in `StorageFactory.verifyKvMarker`, run post-formation from `AetherNode.start()`, which this
    /// test (calling `createAll` directly) never reaches. This test now pins that invariant
    /// directly: `createAll` alone can never write (or block on) a DHT marker under any ordering,
    /// disk-guard outcome included.
    @Test
    void createAll_leavesNoDhtMarker_whenDiskGuardRefusesBeforeDhtEncryptionIsApplied() {
        var diskDir = tempDir.resolve("vault-legacy-disk-with-dht");
        var artifactsDir = tempDir.resolve("artifacts-disk");

        seedRawPlaintextBlock(diskDir);

        // Explicit, plain 'artifacts' entry: without it, `createAll` auto-synthesizes one that
        // shares this same `dhtClient` and independently succeeds/fails on the keyring's presence,
        // writing (and later tripping over) its own DHT marker for reasons unrelated to the ordering
        // bug this test pins on 'vault'. An explicit entry here bypasses that synthesis path entirely
        // and keeps the assertions below scoped to 'vault' alone.
        //
        // #783 extends the SAME requirement to 'content', for the same reason and by the same
        // technique: `createAll` now synthesizes a 'content' instance too, whose default disk path is
        // a sibling of whatever 'artifacts' resolves to -- here a real, creatable temp dir. On the
        // first (keyring-present) boot that synthesized instance would take `encrypted = true` and
        // `EncryptingStorageTier.wrapLocalDisk` would stamp its empty directory with the
        // `.encryption-enabled` marker BEFORE 'vault' fails the whole call, and the second
        // (keyring-less) boot would then refuse on THAT marker -- failing this test for a reason that
        // has nothing to do with the DHT-marker ordering invariant it pins. Note what that scenario
        // says about `createAll` generally: it is NOT atomic with respect to disk markers -- an
        // instance built before the failing one keeps its stamp. That hazard predates #783 (it
        // applies to the synthesized 'artifacts' default whenever no explicit section is configured);
        // #783 only widens the population it applies to. Closed by #852 (markers are written only
        // after every instance's guard has passed -- see
        // `createAll_leavesNoDiskMarkerOnASibling_whenALaterInstanceRefusesTheBoot`); the explicit
        // entries stay so this test keeps pinning the DHT invariant alone.
        var contentDir = tempDir.resolve("content-disk");
        var dhtClient = new InMemoryDHTClient();
        var firstBoot = StorageFactory.createAll(Map.of(INSTANCE, storageConfigAt(diskDir, true),
                                                        ARTIFACTS, storageConfigAt(artifactsDir, false),
                                                        CONTENT, storageConfigAt(contentDir, false)),
                                                 NODE_ID,
                                                 Option.some(dhtClient),
                                                 Option.some(singleKeyRing("key-1")), synthesisDefaults());

        assertThat(firstBoot.isFailure()).as("the disk-side legacy-plaintext guard must still refuse the boot "
                                            + "when a DHT client is also present")
                                         .isTrue();
        firstBoot.onFailure(cause -> assertThat(cause.source().unwrap()).isInstanceOf(EncryptionError.EnablingOverExistingPlaintext.class));

        assertThat(markers.markedEncrypted(INSTANCE + "-blocks")).as("a boot refused by the disk-side guard must "
                                                                        + "not have written the Core KV marker first -- "
                                                                        + "the ordering bug this test pins would have "
                                                                        + "stamped the namespace as encrypted with no "
                                                                        + "ciphertext ever written under it")
                                                                    .isFalse();

        var secondBoot = StorageFactory.createAll(Map.of(INSTANCE, storageConfigAt(diskDir, false),
                                                         ARTIFACTS, storageConfigAt(artifactsDir, false),
                                                         CONTENT, storageConfigAt(contentDir, false)),
                                                  NODE_ID,
                                                  Option.some(dhtClient),
                                                  Option.none(), synthesisDefaults());

        assertThat(secondBoot.isSuccess()).as("#858: createAll never checks the DHT marker at construction time -- "
                                             + "rebooting the same DHT namespace must succeed regardless of any "
                                             + "marker; the check now runs later, post-formation, in "
                                             + "AetherNode.start()")
                                          .isTrue();
    }

    /// #852: the disk-side counterpart of the DHT invariant above. `createAll` used to evaluate every
    /// instance's `createOne` eagerly, and `wrapLocalDisk` writes the `.encryption-enabled` marker
    /// at boot, so an instance built BEFORE the one whose guard refused kept its stamp although the
    /// node never started; backing that sibling out to `encrypted = false` then tripped its own
    /// reverse guard on a marker no ciphertext ever justified. Order is forced with a `LinkedHashMap`:
    /// the healthy encrypted instance is built first, the refusing one second.
    @Test
    void createAll_leavesNoDiskMarkerOnASibling_whenALaterInstanceRefusesTheBoot() {
        var healthyDir = tempDir.resolve("healthy-disk");
        var legacyDir = tempDir.resolve("legacy-disk");
        var artifactsDir = tempDir.resolve("artifacts-disk");
        var contentDir = tempDir.resolve("content-disk");

        seedRawPlaintextBlock(legacyDir);

        var configs = new LinkedHashMap<String, StorageConfig>();

        configs.put("healthy", storageConfigAt(healthyDir, true));
        configs.put("legacy", storageConfigAt(legacyDir, true));
        configs.put(ARTIFACTS, storageConfigAt(artifactsDir, false));
        configs.put(CONTENT, storageConfigAt(contentDir, false));

        var refused = StorageFactory.createAll(configs, NODE_ID, Option.none(), Option.some(singleKeyRing("key-1")), synthesisDefaults());

        assertThat(refused.isFailure()).as("the legacy instance's guard refuses the boot").isTrue();
        refused.onFailure(cause -> assertThat(cause.source().unwrap()).isInstanceOf(EncryptionError.EnablingOverExistingPlaintext.class));
        assertThat(Files.exists(healthyDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a refused boot must leave no marker behind on a sibling that was built before the refusing instance")
                .isFalse();

        var backedOut = StorageFactory.createAll(Map.of("healthy", storageConfigAt(healthyDir, false),
                                                        ARTIFACTS, storageConfigAt(artifactsDir, false),
                                                        CONTENT, storageConfigAt(contentDir, false)),
                                                 NODE_ID,
                                                 Option.none(),
                                                 Option.none(), synthesisDefaults());

        assertThat(backedOut.isSuccess()).as("the sibling, backed out to encrypted = false after the refused boot, must start")
                                         .isTrue();
    }

    /// The other half of the same guarantee: a boot that is NOT refused still writes the marker.
    @Test
    void createAll_writesDiskMarker_whenEveryInstancePasses() {
        var healthyDir = tempDir.resolve("healthy-disk-2");
        var artifactsDir = tempDir.resolve("artifacts-disk-2");
        var contentDir = tempDir.resolve("content-disk-2");

        createAllOrFail(Map.of("healthy", storageConfigAt(healthyDir, true),
                               ARTIFACTS, storageConfigAt(artifactsDir, false),
                               CONTENT, storageConfigAt(contentDir, false)),
                        Option.none(),
                        Option.some(singleKeyRing("key-1")));

        assertThat(Files.exists(healthyDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("an admitted boot stamps the encrypted instance's directory")
                .isTrue();
    }

    /// #852 round 2: `AetherNode.assembleNode` decides the boot in TWO calls -- `createAll` for the
    /// config-map instances, then `defaultStreamStorage` for `streams` -- and only the first was
    /// two-phase. Every marker `createAll` had just committed was therefore orphaned by a `streams`
    /// refusal: the node never started, and backing those instances out to `encrypted = false`
    /// tripped their own reverse guard on a stamp no ciphertext justified, which is verbatim the
    /// #852 symptom one call later. Both directions of the `streams` guard are reachable from the
    /// `[storage.encryption] streams_encrypted` flag alone, with no code defect involved.
    ///
    /// [#bootDecision] is that decision as `assembleNode` makes it. Against the two-call ordering it
    /// was written for, both refusal cases below failed on the marker assertion; it is now the ONE
    /// `createAll` call that replaced them, and the assertions are unchanged -- the production
    /// ordering was what was wrong, not the property. An orphaned marker is only observable across a
    /// boot, so each case asserts on the DIRECTORY after the refusal and then drives the back-out
    /// boot the operator actually performs.
    private static Result<Map<String, StorageFactory.StorageSetup>> bootDecision(Map<String, StorageConfig> configs,
                                                                                 Option<EncryptionKeyring> keyring,
                                                                                 Path streamDataDir,
                                                                                 Option<EncryptionKeyring> streamsKeyring) {
        return StorageFactory.createAll(configs,
                                         NODE_ID,
                                         Option.none(),
                                         keyring,
                                         new StorageFactory.StreamSetupRequest(Option.none(),
                                                                               streamDataDir,
                                                                               NODE_ID,
                                                                               streamsKeyring));
    }

    private Map<String, StorageConfig> configsWithDefaults(Path instanceDir,
                                                           boolean encrypted,
                                                           Path artifactsDir,
                                                           Path contentDir) {
        return Map.of("healthy", storageConfigAt(instanceDir, encrypted),
                      ARTIFACTS, storageConfigAt(artifactsDir, false),
                      CONTENT, storageConfigAt(contentDir, false));
    }

    /// Forward direction: `streams_encrypted` turned on over a segments dir that already holds
    /// plaintext blocks from an unencrypted boot.
    @Test
    void bootDecision_leavesNoDiskMarkerOnAnInstance_whenTheStreamsArmRefusesOverExistingPlaintext() {
        var healthyDir = tempDir.resolve("streams-fwd-healthy");
        var artifactsDir = tempDir.resolve("streams-fwd-artifacts");
        var contentDir = tempDir.resolve("streams-fwd-content");
        var streamDataDir = tempDir.resolve("streams-fwd-data");

        seedRawPlaintextBlock(streamDataDir.resolve("segments"));

        var refused = bootDecision(configsWithDefaults(healthyDir, true, artifactsDir, contentDir),
                                   Option.some(singleKeyRing("key-1")),
                                   streamDataDir,
                                   Option.some(singleKeyRing("key-1")));

        assertThat(refused.isFailure()).as("the streams arm's forward guard refuses a boot that would enable "
                                           + "encryption over an existing plaintext segments dir")
                                       .isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EnablingOverExistingPlaintext.class));
        assertThat(Files.exists(healthyDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a boot refused by the streams arm must leave no marker behind on an instance admitted "
                    + "earlier in the SAME boot decision")
                .isFalse();
        assertThat(bootDecision(configsWithDefaults(healthyDir, false, artifactsDir, contentDir),
                                Option.none(),
                                streamDataDir,
                                Option.none()).isSuccess())
                .as("the instance, backed out to encrypted = false after the refused boot, must start")
                .isTrue();
    }

    /// Reverse direction: `streams_encrypted` turned back off while the segments dir still carries
    /// the marker a prior encrypted boot wrote.
    @Test
    void bootDecision_leavesNoDiskMarkerOnAnInstance_whenTheStreamsArmRefusesAMarkerWithNoKeyring() {
        var healthyDir = tempDir.resolve("streams-rev-healthy");
        var artifactsDir = tempDir.resolve("streams-rev-artifacts");
        var contentDir = tempDir.resolve("streams-rev-content");
        var streamDataDir = tempDir.resolve("streams-rev-data");

        StorageFactory.defaultStreamStorage(Option.none(), streamDataDir, NODE_ID, Option.some(singleKeyRing("key-1")))
                       .onFailure(cause -> fail("seeding the encrypted streams marker failed: " + cause.message()));

        var refused = bootDecision(configsWithDefaults(healthyDir, true, artifactsDir, contentDir),
                                   Option.some(singleKeyRing("key-1")),
                                   streamDataDir,
                                   Option.none());

        assertThat(refused.isFailure()).as("the streams arm's reverse guard refuses a plain boot over a marked segments dir")
                                       .isTrue();
        refused.onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        assertThat(Files.exists(healthyDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a boot refused by the streams arm's reverse guard must leave no marker behind on an "
                    + "instance admitted earlier in the SAME boot decision")
                .isFalse();
        assertThat(bootDecision(configsWithDefaults(healthyDir, false, artifactsDir, contentDir),
                                Option.none(),
                                streamDataDir,
                                Option.some(singleKeyRing("key-1"))).isSuccess())
                .as("the instance, backed out to encrypted = false after the refused boot, must start")
                .isTrue();
    }

    /// The symmetric case, and the anti-regression control for folding `streams` into `createAll`'s
    /// commit phase: a refusal raised by a CONFIG-MAP instance must not stamp the segments dir
    /// either, whichever order the arms happen to be armed in.
    @Test
    void bootDecision_leavesNoStreamsMarker_whenAConfiguredInstanceRefusesTheBoot() {
        var legacyDir = tempDir.resolve("streams-sym-legacy");
        var artifactsDir = tempDir.resolve("streams-sym-artifacts");
        var contentDir = tempDir.resolve("streams-sym-content");
        var streamDataDir = tempDir.resolve("streams-sym-data");

        seedRawPlaintextBlock(legacyDir);

        var refused = bootDecision(configsWithDefaults(legacyDir, true, artifactsDir, contentDir),
                                   Option.some(singleKeyRing("key-1")),
                                   streamDataDir,
                                   Option.some(singleKeyRing("key-1")));

        assertThat(refused.isFailure()).as("the configured instance's guard refuses the boot").isTrue();
        assertThat(Files.exists(streamDataDir.resolve("segments").resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a boot refused by a configured instance must leave the streams segments dir unstamped")
                .isFalse();
    }

    /// #852: the one window the two-phase commit does NOT close, pinned so its behaviour is a
    /// decision rather than an accident. Both phases have already been admitted here; what remains
    /// is a marker-file I/O error, or a crash, part-way through writing the set, which leaves some
    /// directories stamped and some not. There is no seam to fail one `commitMarker` and not
    /// another, so the resulting on-disk state is seeded directly: `a` carries the marker a
    /// committed write would have left, `b` is the arm whose write never happened.
    ///
    /// Re-running the same config completes the set (`a`'s guard short-circuits on marker-present,
    /// `b` re-arms over its still-empty directory). Backing out to `encrypted = false` instead does
    /// NOT recover -- `a`'s reverse guard refuses -- which is the residual #852 symptom, now
    /// reachable only through an I/O failure and no longer through any guard refusal.
    @Test
    void createAll_completesAHalfStampedSet_whenRebootedOnTheSameConfig() throws IOException {
        var aDir = tempDir.resolve("half-stamped-a");
        var bDir = tempDir.resolve("half-stamped-b");
        var artifactsDir = tempDir.resolve("half-stamped-artifacts");
        var contentDir = tempDir.resolve("half-stamped-content");

        Files.createDirectories(aDir);
        Files.write(aDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME), "key-1".getBytes(StandardCharsets.UTF_8));

        var configs = Map.of("a", storageConfigAt(aDir, true),
                             "b", storageConfigAt(bDir, true),
                             ARTIFACTS, storageConfigAt(artifactsDir, false),
                             CONTENT, storageConfigAt(contentDir, false));

        shutDown(createAllOrFail(configs, Option.none(), Option.some(singleKeyRing("key-1"))));

        assertThat(Files.exists(bDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("re-running the same config completes the half-stamped set")
                .isTrue();

        var backedOut = StorageFactory.createAll(Map.of("a", storageConfigAt(aDir, false),
                                                        "b", storageConfigAt(bDir, false),
                                                        ARTIFACTS, storageConfigAt(artifactsDir, false),
                                                        CONTENT, storageConfigAt(contentDir, false)),
                                                 NODE_ID,
                                                 Option.none(),
                                                 Option.none(), synthesisDefaults());

        assertThat(backedOut.isFailure()).as("backing a stamped instance out to encrypted = false does NOT recover "
                                             + "a half-stamped set -- its reverse guard refuses, which is the "
                                             + "residual #852 symptom this fix leaves behind an I/O failure")
                                         .isTrue();
        backedOut.onFailure(cause -> assertThat(cause.source().unwrap()).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
    }

    /// The other half of the guarantee, so a fix that simply stops writing markers cannot pass: an
    /// admitted boot stamps BOTH the encrypted instance and the encrypted segments dir.
    @Test
    void bootDecision_stampsTheInstanceAndTheSegmentsDir_whenEveryArmPasses() {
        var healthyDir = tempDir.resolve("streams-ok-healthy");
        var artifactsDir = tempDir.resolve("streams-ok-artifacts");
        var contentDir = tempDir.resolve("streams-ok-content");
        var streamDataDir = tempDir.resolve("streams-ok-data");

        assertThat(bootDecision(configsWithDefaults(healthyDir, true, artifactsDir, contentDir),
                                Option.some(singleKeyRing("key-1")),
                                streamDataDir,
                                Option.some(singleKeyRing("key-1"))).isSuccess())
                .as("every arm passes, so the boot is admitted")
                .isTrue();
        assertThat(Files.exists(healthyDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("an admitted boot stamps the encrypted instance's directory")
                .isTrue();
        assertThat(Files.exists(streamDataDir.resolve("segments").resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("an admitted boot stamps the encrypted segments directory")
                .isTrue();
    }

    /// #849: the `streams` counterpart of [#bootDecision] with the in-JVM DHT client on BOTH the
    /// per-instance and the streams arm -- the shape `AetherNode.assembleNode` hands `createAll` on a
    /// DHT-enabled node. `artifacts`/`content` get explicit unencrypted disk paths so the synthesized
    /// production defaults (`/data/aether/...`, #1276) are never touched.
    private Result<Map<String, StorageFactory.StorageSetup>> streamsBoot(DHTClient dhtClient,
                                                                         Path streamDataDir,
                                                                         Option<EncryptionKeyring> streamsKeyring) {
        var configs = Map.of(ARTIFACTS, storageConfigAt(streamDataDir.resolveSibling(streamDataDir.getFileName() + "-artifacts"), false),
                             CONTENT, storageConfigAt(streamDataDir.resolveSibling(streamDataDir.getFileName() + "-content"), false));

        return StorageFactory.createAll(configs,
                                         NODE_ID,
                                         Option.some(dhtClient),
                                         Option.none(),
                                         new StorageFactory.StreamSetupRequest(Option.some(dhtClient),
                                                                               streamDataDir,
                                                                               NODE_ID,
                                                                               streamsKeyring));
    }

    private Map<String, StorageFactory.StorageSetup> streamsBootOrFail(DHTClient dhtClient,
                                                                       Path streamDataDir,
                                                                       Option<EncryptionKeyring> streamsKeyring) {
        return streamsBoot(dhtClient, streamDataDir, streamsKeyring).onFailure(cause -> fail("createAll must succeed: " + cause.message()))
                                                                    .unwrap();
    }

    /// #849: a stream data dir whose `segments` entry is a regular file, so `LocalDiskTier` cannot be
    /// built under it and the streams segment tiers take the memory+DHT fallback -- the configuration
    /// the ticket names, where the `stream-segments` DHT namespace is the ONLY durable tier. Mirrors
    /// the per-instance `vault-disk-unavailable` fixture above.
    private Path streamDataDirWithoutDisk(String name) throws IOException {
        var streamDataDir = tempDir.resolve(name);

        Files.createDirectories(streamDataDir);
        Files.writeString(streamDataDir.resolve("segments"), "a plain file here forces LocalDiskTier construction to fail");

        return streamDataDir;
    }

    private static String describeServed(Option<byte[]> served) {
        return served.map(bytes -> bytes.length + " bytes, header '" + new String(bytes, 0, Math.min(4, bytes.length), StandardCharsets.ISO_8859_1)
                                   + "', equals the plaintext block: " + java.util.Arrays.equals(bytes, PLAINTEXT))
                     .or("absent");
    }

    /// #849 -- the ticket's defect, reverse direction over the DHT half of the streams path. Boot 1
    /// has `streams_encrypted = true` with the segment disk tier unavailable, so the ciphertext's only
    /// durable copy sits in the `stream-segments` DHT namespace. Boot 2 turns `streams_encrypted` off
    /// over the same namespace (same DHT, same node data dir -- the disk guard has nothing to refuse
    /// on because no disk tier was ever built). Before #849, `streams` carried NO `EncryptionMarkerCheck`
    /// (`assembleStreamSetup` built the setup without one) and its DHT tier was the UNGATED two-arg
    /// `DhtStorageTier`, so the plain boot was admitted with nothing to refuse it and the read below
    /// reached the framed `AEC1...` block. `StorageInstance.get` is content-addressed, so what the
    /// caller saw was not the ciphertext the ticket predicted but
    /// `StorageError.IntegrityError[expected=<plaintext id>, actual=<ciphertext id>]` on EVERY
    /// segment read -- a configuration error presenting as per-block data corruption, after a boot
    /// that reported ready. Now `streams` is checked post-formation exactly like every
    /// `<name>-blocks` namespace: `verifyKvMarker` refuses with
    /// `EncryptionError.EncryptedTierRequiresKeyring`, that refusal resolves the tier's `readGate`
    /// (#875), and the read fails with the same cause -- nothing reaches the integrity check.
    @Test
    void bootDecision_refusesStreamsDhtNamespace_whenStreamsEncryptedIsTurnedOffOverEncryptedSegments() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var streamDataDir = streamDataDirWithoutDisk("streams-dht-rev");
        var encrypted = streamsBootOrFail(dhtClient, streamDataDir, Option.some(singleKeyRing("key-1")));

        admitDhtTier(encrypted.get(STREAMS));

        var blockId = writeThrough(encrypted.get(STREAMS));
        var stored = dhtClient.rawValue(STREAM_SEGMENTS_PREFIX, blockId);

        assertThat(stored.isPresent()).as("PRECONDITION: the encrypted boot's write-through must reach the "
                                          + "stream-segments DHT namespace -- with the disk tier unavailable it "
                                          + "is the only durable tier")
                                      .isTrue();
        stored.onPresent(raw -> assertCiphertextAtRest(raw, "the stream-segments DHT namespace"));

        shutDown(encrypted);

        var plain = streamsBootOrFail(dhtClient, streamDataDir, Option.none());
        var streams = plain.get(STREAMS);
        // Production order (`AetherNode.start()`): the marker check runs before any read is admitted.
        var admission = streams.dhtMarkerCheck()
                               .map(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                           .await());

        streams.instance()
               .get(blockId)
               .await()
               .onSuccess(served -> fail("streams_encrypted=false over a DHT namespace holding encrypted segments "
                                         + "served the block as content instead of refusing: " + describeServed(served)))
               .onFailure(cause -> assertThat(cause).as("the read must be refused by the streams marker check -- before "
                                                        + "#849 it reached the block and failed the content-address check "
                                                        + "with StorageError.IntegrityError instead")
                                                    .isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        assertThat(admission.isPresent()).as("streams must carry a DHT marker check for AetherNode.start() to verify "
                                             + "post-formation, like every other DHT-backed instance")
                                         .isTrue();
        admission.onPresent(result -> result.onSuccess(_ -> fail("the streams marker check must refuse a plain boot "
                                                                  + "over a marked stream-segments namespace"))
                                            .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class)));
    }

    /// #849 ruling (2026-09-21, "never-ready pin"): the node-level consequence of the refusal above,
    /// through the same two `StorageFactory` steps `AetherNode.start()` runs --
    /// [StorageFactory#verifyKvMarkers], then [StorageFactory#dhtAdmission] (the promise the NDM
    /// self-ready signal is deferred on) -- over a TEST-BUILT check list ([#checksOf]). A divergence in
    /// `AetherNode`'s own list-building loop (a hard-coded instance list, a filter) is invisible here;
    /// that is pinned on a real `start()` by `AetherNodeDhtMarkerPostFormationBootTest`'s streams
    /// cases (claim 6). What this one uniquely pins is the refusal's exact identity (`containsExactly`
    /// on the record: instance name AND key id) and the composite-cause shape readiness is withheld
    /// with. Over a marked `stream-segments` namespace with `streams_encrypted = false`, readiness must be
    /// WITHHELD with `EncryptedTierRequiresKeyring("streams", KEY_ID_NOT_RECORDED)` and no other cause.
    /// C-ENC-A-PHASES restate: the refusal is found in the read-only phase 1, so the unmarked
    /// `artifacts`/`content` namespaces of the same boot are not admitted either -- their gates settle with
    /// that same refusal (the sibling case in `StorageFactoryKvMarkerGateTest`), and the composite carries
    /// the streams refusal once per gate, never a timeout or an unrelated cause. Before
    /// #849 `streams` contributed no check and no gate, so both loops ran over `artifacts`/`content`
    /// only and the node reported ready; mutating the streams check back out of the setup reproduces
    /// exactly that (`dhtAdmission` resolves) and this test goes red.
    @Test
    void bootDecision_withholdsReadiness_whenStreamsEncryptedIsTurnedOffOverAMarkedNamespace() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var streamDataDir = streamDataDirWithoutDisk("streams-dht-ready");
        var encrypted = streamsBootOrFail(dhtClient, streamDataDir, Option.some(singleKeyRing("key-1")));

        StorageFactory.verifyKvMarkers(markers.core(), checksOf(encrypted), () -> false)
                      .await()
                      .onFailure(cause -> fail("admitting the encrypted boot failed: " + cause.message()));

        shutDown(encrypted);

        var plain = streamsBootOrFail(dhtClient, streamDataDir, Option.none());
        var verification = StorageFactory.verifyKvMarkers(markers.core(), checksOf(plain), () -> false)
                                         .await();
        var admission = StorageFactory.dhtAdmission(plain)
                                      .await();

        assertThat(plain.get(ARTIFACTS).dhtAdmissionPending()).as("C-ENC-A-PHASES: artifacts' gate is settled with the "
                                                                   + "streams refusal, not left pending")
                                                               .isFalse();
        assertThat(plain.get(CONTENT).dhtAdmissionPending()).isFalse();
        admission.onSuccess(_ -> fail("the node reported ready (dhtAdmission resolved) over a marked stream-segments "
                                      + "namespace with streams_encrypted=false"))
                 // C-ENC-A-PHASES settles every sibling gate (artifacts, content, streams) with the streams refusal;
                 // R1 (O-1221-FOLD): `dhtAdmission` reports each distinct refusal once, so the composite holds the
                 // streams refusal exactly once and NOTHING else.
                 .onFailure(cause -> assertThat(cause.stream().toList()).as("readiness must be withheld by the streams "
                                                                            + "refusal itself, reported once, not by a "
                                                                            + "timeout or an unrelated cause")
                                                                        .containsExactly(new EncryptionError.EncryptedTierRequiresKeyring(STREAMS,
                                                                                                                                             StorageFactory.KEY_ID_NOT_RECORDED)));
        verification.onSuccess(_ -> fail("the post-formation marker loop admitted a plain boot over a marked "
                                         + "stream-segments namespace"))
                    .onFailure(cause -> assertThat(cause).isEqualTo(new EncryptionError.EncryptedTierRequiresKeyring(STREAMS, StorageFactory.KEY_ID_NOT_RECORDED)));
        assertThat(StorageFactory.pendingDhtAdmissions(plain)).as("a refused gate is resolved (with the refusal), not left "
                                                                  + "pending -- the readiness detail must not report streams "
                                                                  + "as still checking")
                                                              .isEmpty();
    }

    /// R1 (O-1221-FOLD): the dedupe in `dhtAdmission` collapses only EQUAL refusals; two different refusals both
    /// reach the withheld readiness, once each, in gate order, and a gate that admitted contributes nothing.
    @Test
    void distinctRefusals_keepsEachDifferentRefusalOnce_whenGatesSettleWithEqualAndDifferentRefusals() {
        var streamsRefusal = new EncryptionError.EncryptedTierRequiresKeyring(STREAMS, StorageFactory.KEY_ID_NOT_RECORDED);
        var artifactsRefusal = new EncryptionError.EncryptedTierRequiresKeyring(ARTIFACTS, "key-1");
        List<Result<Unit>> results = List.of(streamsRefusal.result(),
                                             Result.success(unit()),
                                             artifactsRefusal.result(),
                                             streamsRefusal.result());

        StorageFactory.distinctRefusals(results)
                      .await()
                      .onSuccess(_ -> fail("readiness was granted although two gates refused"))
                      .onFailure(cause -> assertThat(cause.stream().toList()).containsExactly(streamsRefusal,
                                                                                              artifactsRefusal));
    }

    /// C-D6-2 (3): the Core KV marker records that a namespace is encrypted, never under which key id, so the refusal's
    /// operator text for the unrecorded case must not tell the operator to keep that placeholder key id; it says the key id
    /// is not recorded and asks for the original keyring. Pinned on the message the operator reads, with the refusal built
    /// the way [StorageFactory] builds it.
    @Test
    void refusalMessage_neverTellsTheOperatorToKeepAPlaceholderKeyId_whenTheKeyIdIsNotRecorded() {
        var message = new EncryptionError.EncryptedTierRequiresKeyring(STREAMS, StorageFactory.KEY_ID_NOT_RECORDED).message();

        assertThat(message).as("the placeholder is not a key id the operator can keep")
                           .doesNotContain("keep key id '" + StorageFactory.KEY_ID_NOT_RECORDED)
                           .doesNotContain("keep key id '<not recorded")
                           .contains("key id is not recorded")
                           .contains("original keyring")
                           .contains(STREAMS);
    }

    /// C-D6-2 (3), the other side: a refusal that does know the key id (the local-disk marker and the S3 marker record it)
    /// still tells the operator which key id to keep.
    @Test
    void refusalMessage_stillNamesTheKeyIdToKeep_whenTheKeyIdIsRecorded() {
        var message = new EncryptionError.EncryptedTierRequiresKeyring(STREAMS, "key-1").message();

        assertThat(message).contains("was encrypted under key id 'key-1'")
                           .contains("keep key id 'key-1' in [storage.encryption.keys]");
    }

    /// #1170: `AetherNode.start()` runs the DHT marker check AFTER `createAll` has committed every
    /// disk marker, so a definite DHT refusal used to leave the sibling's fresh `.encryption-enabled`
    /// behind: the operator's back-out to `encrypted = false` then tripped that instance's reverse
    /// guard on a stamp no ciphertext justified (#852's symptom, one boundary out). `plain` is
    /// marked encrypted in the DHT by a prior boot and then booted without a keyring for it, which is
    /// the refusal; `vault` is the sibling whose disk marker this boot stamps.
    private Map<String, StorageFactory.StorageSetup> bootRefusedByDht(DHTClient dhtClient,
                                                                       Path plainDisk,
                                                                       Path vaultDisk) throws IOException {
        Files.writeString(plainDisk, "a plain file here forces LocalDiskTier construction to fail");

        var prior = createAllOrFail(Map.of("plain", storageConfigAt(plainDisk, true)),
                                    Option.some(dhtClient),
                                    Option.some(singleKeyRing("key-1")));

        admitDhtMarker(prior.get("plain"));

        return createAllOrFail(Map.of("plain", storageConfigAt(plainDisk, false),
                                      "vault", storageConfigAt(vaultDisk, true)),
                               Option.some(dhtClient),
                               Option.some(singleKeyRing("key-1")));
    }

    @Test
    void admitKvMarkers_removesFreshDiskMarker_whenTheDhtCheckRefusesTheBoot() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var vaultDisk = tempDir.resolve("vault-disk-1170");
        var boot = bootRefusedByDht(dhtClient, tempDir.resolve("plain-disk-1170"), vaultDisk);

        assertThat(Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("precondition: createAll stamped the sibling before the post-formation check ran")
                .isTrue();

        var admission = StorageFactory.admitKvMarkers(markers.core(), boot, () -> false).await();

        admission.onSuccess(_ -> fail("the DHT check must refuse a boot without a keyring over an encrypted namespace"))
                 .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        assertThat(Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a boot refused after formation must not leave the marker it stamped")
                .isFalse();
    }

    /// Async-callback probes (a late-resolving Core KV round, [ScriptedMarkerKv#late], not an inline one): the failed-start handler (`Main#exitWithError`
    /// stops the process) runs on the admission's failure, so the disk-marker rollback, and the settling of every DHT
    /// gate, must land BEFORE the refusal is observable. A DHT that answers inline hides the race (`onFailure` then runs
    /// on the caller); here every answer comes from another thread after a delay. Repeated, because each trial is a
    /// race the detached callback loses most of the time, not always.
    @Test
    void admitKvMarkers_rollsBackDiskMarkerBeforeRefusalIsObservable_whenDhtAnswersLaterOnAnotherThread() throws IOException {
        var staleMarkers = 0;

        for (var trial = 0; trial < LATE_DHT_TRIALS; trial++) {
            var base = new InMemoryDHTClient();
            var vaultDisk = tempDir.resolve("vault-late-" + trial);
            var boot = bootRefusedByDht(base, tempDir.resolve("plain-late-" + trial), vaultDisk);

            refusedAfterLateAnswers(boot);
            staleMarkers += Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)) ? 1 : 0;
        }

        assertThat(staleMarkers).as("trials where the caller saw the refusal before the disk marker was rolled back")
                                .isZero();
    }

    @Test
    void admitKvMarkers_settlesEveryGateBeforeRefusalIsObservable_whenDhtAnswersLaterOnAnotherThread() throws IOException {
        var pendingGates = 0;

        for (var trial = 0; trial < LATE_DHT_TRIALS; trial++) {
            var base = new InMemoryDHTClient();
            var boot = bootRefusedByDht(base, tempDir.resolve("plain-gates-" + trial), tempDir.resolve("vault-gates-" + trial));

            StorageFactory.verifyKvMarkers(markers.late(), checksOf(boot), () -> false)
                          .await()
                          .onSuccess(_ -> fail("the DHT check must refuse a boot without a keyring over an encrypted namespace"));
            pendingGates += StorageFactory.pendingDhtAdmissions(boot).isEmpty() ? 0 : 1;
        }

        assertThat(pendingGates).as("trials where the caller saw the refusal before every DHT gate was settled")
                                .isZero();
    }

    /// The gate a check settles is read by the next stage of the very promise the check returns, so it must be settled
    /// before ANY dependent of that promise runs. The dependent here is the tightest observer there is: it runs on the
    /// thread that resolves the outcome, the moment it resolves.
    @Test
    void verifyKvMarker_settlesTheGateBeforeAnyDependentOfTheOutcome_whenDhtAnswersLaterOnAnotherThread() throws IOException {
        var stillPending = 0;

        for (var trial = 0; trial < LATE_DHT_TRIALS; trial++) {
            var base = new InMemoryDHTClient();
            var boot = bootRefusedByDht(base, tempDir.resolve("plain-gate-" + trial), tempDir.resolve("vault-gate-" + trial));
            var refusing = checksOf(boot).stream()
                                         .filter(check -> check.effectiveKeyring().isEmpty())
                                         .findFirst()
                                         .orElseThrow();

            stillPending += StorageFactory.verifyKvMarker(markers.late(), refusing)
                                          .<Boolean> fold(_ -> Promise.success(!refusing.readGate().isResolved()))
                                          .await()
                                          .or(true) ? 1 : 0;
        }

        assertThat(stillPending).as("trials where a dependent of the check's outcome ran before the check settled its gate")
                                .isZero();
    }

    private void refusedAfterLateAnswers(Map<String, StorageFactory.StorageSetup> boot) {
        StorageFactory.admitKvMarkers(markers.late(), boot, () -> false)
                      .await()
                      .onSuccess(_ -> fail("the DHT check must refuse a boot without a keyring over an encrypted namespace"));
    }

    @Test
    void admitKvMarkers_allowsBackOut_afterTheDhtCheckRefusedTheBoot() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var vaultDisk = tempDir.resolve("vault-disk-1170-backout");
        var plainDisk = tempDir.resolve("plain-disk-1170-backout");
        var boot = bootRefusedByDht(dhtClient, plainDisk, vaultDisk);

        StorageFactory.admitKvMarkers(markers.core(), boot, () -> false).await();
        shutDown(boot);

        var backedOut = StorageFactory.createAll(Map.of("plain", storageConfigAt(plainDisk, false),
                                                        "vault", storageConfigAt(vaultDisk, false)),
                                                 NODE_ID,
                                                 Option.some(dhtClient),
                                                 Option.none(),
                                                 synthesisDefaults());

        assertThat(backedOut.isSuccess()).as("the sibling, backed out to encrypted = false, must start")
                                         .isTrue();
    }

    /// #1170 round 2: the DHT side of the same boundary. `vault`'s check WRITES its namespace marker; if
    /// that lands before `plain`'s check refuses, the refused boot has stamped the DHT and backing
    /// `vault` out to `encrypted = false` is then refused by the very marker the refused boot left.
    /// The marker writes therefore wait until every refusing check has passed.
    @Test
    void admitKvMarkers_writesNoDhtMarker_whenAnotherInstanceRefusesTheBoot() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var boot = bootRefusedByDht(dhtClient, tempDir.resolve("plain-disk-1170-dht"), tempDir.resolve("vault-disk-1170-dht"));

        StorageFactory.admitKvMarkers(markers.core(), boot, () -> false).await();

        assertThat(markers.markedEncrypted("vault-blocks"))
                .as("a refused boot must not stamp the DHT namespace of a sibling")
                .isFalse();
        boot.get("vault").dhtMarkerCheck().onPresent(check -> assertThat(check.readGate().isResolved())
                .as("the sibling's gate is resolved with the refusal, not left to the admission timeout")
                .isTrue());
    }

    @Test
    void admitKvMarkers_bootsAfterBackOut_whenTheRefusedBootWouldHaveStampedTheDht() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var plainDisk = tempDir.resolve("plain-disk-1170-dht-backout");
        var vaultDisk = tempDir.resolve("vault-disk-1170-dht-backout");
        var refused = bootRefusedByDht(dhtClient, plainDisk, vaultDisk);

        StorageFactory.admitKvMarkers(markers.core(), refused, () -> false).await();
        shutDown(refused);

        var backedOut = createAllOrFail(Map.of("plain", storageConfigAt(plainDisk, true),
                                               "vault", storageConfigAt(vaultDisk, false)),
                                        Option.some(dhtClient),
                                        Option.some(singleKeyRing("key-1")));

        StorageFactory.admitKvMarkers(markers.core(), backedOut, () -> false)
                      .await()
                      .onFailure(cause -> fail("backing the sibling out to encrypted = false must boot: " + cause.message()));
    }

    @Test
    void admitKvMarkers_keepsDiskMarker_whenCiphertextAlreadyLandedBesideIt() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var vaultDisk = tempDir.resolve("vault-disk-1170-blocks");
        var boot = bootRefusedByDht(dhtClient, tempDir.resolve("plain-disk-1170-blocks"), vaultDisk);

        admitDhtMarker(boot.get("vault"));
        writeThrough(boot.get("vault"));
        StorageFactory.admitKvMarkers(markers.core(), boot, () -> false).await();

        assertThat(Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("the marker is what stops a plain boot reading framed ciphertext as content; "
                    + "never remove it from a directory that already holds blocks")
                .isTrue();
    }

    @Test
    void admitKvMarkers_keepsDiskMarker_thatAnEarlierBootStamped() throws IOException {
        var dhtClient = new InMemoryDHTClient();
        var vaultDisk = tempDir.resolve("vault-disk-1170-earlier");

        shutDown(createAllOrFail(Map.of("vault", storageConfigAt(vaultDisk, true)),
                                 Option.some(dhtClient),
                                 Option.some(singleKeyRing("key-1"))));

        var boot = bootRefusedByDht(dhtClient, tempDir.resolve("plain-disk-1170-earlier"), vaultDisk);

        StorageFactory.admitKvMarkers(markers.core(), boot, () -> false).await();

        assertThat(Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("a marker this boot did not stamp is not this boot's to remove")
                .isTrue();
    }

    @Test
    void admitKvMarkers_keepsDiskMarker_whenTheDhtCheckAdmitsTheBoot() {
        var dhtClient = new InMemoryDHTClient();
        var vaultDisk = tempDir.resolve("vault-disk-1170-admitted");
        var boot = createAllOrFail(Map.of("vault", storageConfigAt(vaultDisk, true)),
                                   Option.some(dhtClient),
                                   Option.some(singleKeyRing("key-1")));

        StorageFactory.admitKvMarkers(markers.core(), boot, () -> false)
                      .await()
                      .onFailure(cause -> fail("an admissible boot must be admitted: " + cause.message()));

        assertThat(Files.exists(vaultDisk.resolve(EncryptingStorageTier.MARKER_FILE_NAME)))
                .as("an admitted boot keeps its marker")
                .isTrue();
    }

    /// Test mirror of the check list `AetherNode.verifyDhtMarkers` builds (every setup's
    /// `dhtMarkerCheck`, present ones only) -- that loop is private to the node record, so it is
    /// re-stated here, not called.
    private static List<StorageFactory.EncryptionMarkerCheck> checksOf(Map<String, StorageFactory.StorageSetup> setups) {
        return setups.values()
                     .stream()
                     .map(StorageFactory.StorageSetup::dhtMarkerCheck)
                     .flatMap(Option::stream)
                     .toList();
    }

    /// #849 forward direction: an encrypted streams boot must WRITE the marker into the
    /// `stream-segments` namespace on admission -- the reverse guard above has nothing to refuse on
    /// otherwise. The marker carries the active key id, same as `<name>-blocks/.encryption-enabled`.
    @Test
    void bootDecision_writesStreamsDhtMarker_whenStreamsEncrypted() {
        var dhtClient = new InMemoryDHTClient();
        var setups = streamsBootOrFail(dhtClient, tempDir.resolve("streams-dht-fwd"), Option.some(singleKeyRing("key-1")));
        var check = setups.get(STREAMS).dhtMarkerCheck();

        assertThat(check.isPresent()).as("an encrypted streams boot with a DHT client must carry a marker check")
                                     .isTrue();
        check.onPresent(c -> {
            assertThat(c.instanceName()).isEqualTo(STREAMS);
            assertThat(c.dhtKeyPrefix()).isEqualTo(STREAM_SEGMENTS_PREFIX);
            StorageFactory.verifyKvMarker(markers.core(), c)
                          .await()
                          .onFailure(cause -> fail("writing the streams DHT marker on first enable failed: " + cause.message()));
        });

        assertThat(markers.markedEncrypted(STREAM_SEGMENTS_PREFIX)).as("admitting an encrypted streams boot must stamp the stream-segments namespace")
                                                         .isTrue();

        // rev1413 MEDIUM-1: the production configuration -- encrypted, segments dir writable -- must
        // still carry its sealed segments to the shared DHT. Dropping the DHT tier from the encrypted
        // disk-available branch (`armEncryptedStreamTiers`) while keeping the check left the whole
        // module green; this is the only assertion that observes that branch's tier list.
        var blockId = writeThrough(setups.get(STREAMS));
        var stored = dhtClient.rawValue(STREAM_SEGMENTS_PREFIX, blockId);

        assertThat(stored.isPresent()).as("an encrypted streams write-through with the disk tier available must still "
                                          + "reach the stream-segments DHT namespace -- absent means the DHT tier was "
                                          + "dropped from the encrypted branch's tier list")
                                      .isTrue();
        stored.onPresent(raw -> assertCiphertextAtRest(raw, "the stream-segments DHT namespace"));
    }

    /// #849 control, and the pre-GA legacy ruling (2026-09-16: no migration path): an UNMARKED
    /// `stream-segments` namespace booted with `streams_encrypted = false` is admitted and stays
    /// plaintext -- the refusal above is keyed on the marker, not on the flag. The plain path carries a
    /// check too: its gate must be resolved by the same post-formation step, or every streams DHT
    /// operation would sit out the 30s admission bound and fail `TierNotAdmitted`.
    @Test
    void bootDecision_admitsUnmarkedStreamsDhtNamespace_whenStreamsNotEncrypted() {
        var dhtClient = new InMemoryDHTClient();
        var setups = streamsBootOrFail(dhtClient, tempDir.resolve("streams-dht-plain"), Option.none());
        var streams = setups.get(STREAMS);

        assertThat(streams.dhtMarkerCheck().isPresent()).as("a plain streams boot with a DHT client must carry a marker "
                                                             + "check, so its read gate is resolved post-formation")
                                                         .isTrue();

        admitDhtTier(streams);

        var blockId = writeThrough(streams);
        var stored = dhtClient.rawValue(STREAM_SEGMENTS_PREFIX, blockId);

        assertThat(stored.isPresent()).isTrue();
        stored.onPresent(raw -> assertPlaintextAtRest(raw, "the stream-segments DHT namespace"));
        assertThat(markers.markedEncrypted(STREAM_SEGMENTS_PREFIX))
                .as("a plain boot must not stamp the namespace encrypted (O-1219-ENC-A: it commits plaintext)")
                .isFalse();
    }

    /// #253 BLOCKING #3 (2026-09-04 ruling): the reverse direction of the test above, through
    /// `StorageFactory` with real config rather than `EncryptingStorageTier` in isolation. Seeds the
    /// marker the way a real encrypted boot would (enable encryption, write a block through it), then
    /// reboots the SAME directory with `encrypted = false` -- the gap `buildTierList`'s no-keyring
    /// branch used to have: it returned the bare, unwrapped disk tier unconditionally, silently
    /// handing back framed `AEC1...` ciphertext as if it were the instance's plaintext content on
    /// every subsequent read. `createOne` wraps
    /// `EncryptingStorageTier#refuseIfEncryptedWithoutKeyring`'s refusal the same way it wraps
    /// `wrapLocalDisk`'s, so this failure also names the instance with the original
    /// `EncryptionError.EncryptedTierRequiresKeyring` reachable underneath.
    @Test
    void createAll_fails_whenDiskCarriesEncryptionMarker_andNoKeyringSuppliedForInstance() {
        var diskDir = tempDir.resolve("vault-was-encrypted");
        var seeded = createAllOrFail(Map.of(INSTANCE, storageConfigAt(diskDir, true)), Option.none(), Option.some(singleKeyRing("key-1")));

        writeThrough(seeded.get(INSTANCE));
        shutDown(seeded);

        var result = StorageFactory.createAll(Map.of(INSTANCE, storageConfigAt(diskDir, false)), NODE_ID, Option.none(), Option.none(), synthesisDefaults());

        assertThat(result.isFailure()).as("booting a previously-encrypted disk directory with no keyring for this "
                                          + "instance must fail closed, not silently return the bare tier over "
                                          + "existing ciphertext")
                                      .isTrue();
        result.onFailure(cause -> {
            assertThat(cause.message()).contains(INSTANCE);
            assertThat(cause.source().isPresent()).isTrue();
            assertThat(cause.source().unwrap()).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class);
        });
    }

    /// Mutation target: the `keyring.fold(() -> Result.success(defaultStreamStorage(...)), ...)`
    /// branch selection in the four-arg overload. With no keyring it must delegate to the plain
    /// three-arg overload, byte-for-byte unchanged from pre-#253 behaviour.
    @Test
    void defaultStreamStorage_delegatesToPlaintextBehavior_whenKeyringAbsent() throws IOException {
        var streamDataDir = tempDir.resolve("streams-plain");
        var setup = StorageFactory.defaultStreamStorage(Option.none(), streamDataDir, NODE_ID, Option.none())
                                   .onFailure(cause -> fail("the unencrypted overload must not fail: " + cause.message()))
                                   .unwrap();

        var blockId = writeThrough(setup);

        assertPlaintextAtRest(Files.readAllBytes(rawBlockPath(streamDataDir.resolve("segments"), blockId)),
                              "the streams segments dir");
    }

    @Test
    void defaultStreamStorage_encryptsDiskTier_whenKeyringPresent() throws IOException {
        var streamDataDir = tempDir.resolve("streams-encrypted");
        var setup = StorageFactory.defaultStreamStorage(Option.none(),
                                                         streamDataDir,
                                                         NODE_ID,
                                                         Option.some(singleKeyRing("key-1")))
                                   .onFailure(cause -> fail("the encrypted overload must succeed on a fresh dir: " + cause.message()))
                                   .unwrap();

        var blockId = writeThrough(setup);

        assertCiphertextAtRest(Files.readAllBytes(rawBlockPath(streamDataDir.resolve("segments"), blockId)),
                               "the streams segments dir");
    }

    /// Unlike `createAll`, the four-arg `defaultStreamStorage` returns a `Result`, so the same
    /// refusal surfaces to the caller as a typed failure rather than as an absent map entry.
    @Test
    void defaultStreamStorage_fails_whenSegmentsDirAlreadyHoldsPlaintext_andKeyringPresent() {
        var streamDataDir = tempDir.resolve("streams-legacy");

        seedRawPlaintextBlock(streamDataDir.resolve("segments"));

        StorageFactory.defaultStreamStorage(Option.none(), streamDataDir, NODE_ID, Option.some(singleKeyRing("key-1")))
                       .onSuccess(_ -> fail("enabling stream encryption over an existing plaintext segments dir must fail"))
                       .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EnablingOverExistingPlaintext.class));
    }

    /// #253 BLOCKING #3 extension (2026-09-04, beyond the two call sites the review cited -- see
    /// `StorageFactory.defaultStreamStorage`'s Javadoc): the streams segments directory has the
    /// identical reverse-direction gap as the per-instance disk path above. Unlike `createAll`, the
    /// refusal here is NOT wrapped with instance-name context (`defaultStreamStorage`'s no-keyring
    /// branch propagates `refuseIfEncryptedWithoutKeyring`'s `Result` directly), so the cause IS the
    /// `EncryptionError.EncryptedTierRequiresKeyring` itself, not a wrapper around it.
    @Test
    void defaultStreamStorage_fails_whenSegmentsDirCarriesEncryptionMarker_andNoKeyringSupplied() {
        var streamDataDir = tempDir.resolve("streams-was-encrypted");
        var seeded = StorageFactory.defaultStreamStorage(Option.none(), streamDataDir, NODE_ID, Option.some(singleKeyRing("key-1")))
                                    .onFailure(cause -> fail("seeding the encrypted streams marker failed: " + cause.message()))
                                    .unwrap();

        writeThrough(seeded);

        StorageFactory.defaultStreamStorage(Option.none(), streamDataDir, NODE_ID, Option.none())
                      .onSuccess(_ -> fail("booting streams with a marker present and no keyring must fail closed"))
                      .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
    }

    /// The design calls for a decorator over the LocalDisk AND DHT tiers; tests 1-2 only cover disk.
    /// This pins the DHT half: the block's durable copy (the DHT tier is last, hence the durable
    /// tier, when a client is present) must be ciphertext in the backing store.
    @Test
    void createAll_encryptsDhtTier_whenInstanceConfigEncryptedAndKeyringPresent() {
        var dhtClient = new InMemoryDHTClient();
        var setups = createAllOrFail(Map.of(INSTANCE, storageConfigAt(tempDir.resolve("vault-dht-disk"), true)),
                                     Option.some(dhtClient),
                                     Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(INSTANCE);

        admitDhtMarker(setups.get(INSTANCE));

        var blockId = writeThrough(setups.get(INSTANCE));
        var stored = dhtClient.rawValue(INSTANCE + "-blocks", blockId);

        assertThat(stored.isPresent()).as("write-through must reach the DHT tier -- an empty backing store means "
                                          + "the tier never made it into the assembled tier list")
                                      .isTrue();
        stored.onPresent(raw -> assertCiphertextAtRest(raw, "the DHT tier"));
    }

    /// Plaintext counterpart to the test above, closing the DHT pair the way tests 1-2 close the
    /// disk pair: without it, "DHT holds ciphertext" is also satisfied by a factory that encrypts
    /// every DHT tier unconditionally.
    @Test
    void createAll_leavesDhtTierPlaintext_whenInstanceConfigNotEncrypted_evenWithKeyringPresent() {
        var dhtClient = new InMemoryDHTClient();
        var setups = createAllOrFail(Map.of(INSTANCE, storageConfigAt(tempDir.resolve("vault-dht-plain"), false)),
                                     Option.some(dhtClient),
                                     Option.some(singleKeyRing("key-1")));

        assertThat(setups).containsKey(INSTANCE);

        admitDhtMarker(setups.get(INSTANCE));

        var blockId = writeThrough(setups.get(INSTANCE));
        var stored = dhtClient.rawValue(INSTANCE + "-blocks", blockId);

        assertThat(stored.isPresent()).isTrue();
        stored.onPresent(raw -> assertPlaintextAtRest(raw, "the DHT tier"));
    }

    /// #253 SHOULD-FIX #1, superseded by #858 (2026-09-04 ruling): the boot-time refusal this test
    /// used to pin now runs post-formation instead -- [StorageFactory#maybeEncryptDht] performs no
    /// I/O, so `createAll` always succeeds and hands back a `dhtMarkerCheck` for the instance rather
    /// than checking the marker itself. This test now pins the refusal one layer down, calling
    /// `StorageFactory.verifyKvMarker` directly against that check -- exactly what
    /// `AetherNode.start()` does post-formation -- on the same degraded (disk-unavailable) path
    /// review round 2 named.
    @Test
    void verifyKvMarker_fails_whenDhtCarriesEncryptionMarker_andDiskUnavailable_andNoKeyringSupplied() throws IOException {
        var brokenDiskPath = tempDir.resolve("vault-disk-unavailable");

        Files.writeString(brokenDiskPath, "a plain file here forces LocalDiskTier construction to fail");

        var dhtClient = new InMemoryDHTClient();
        var seeded = createAllOrFail(Map.of(INSTANCE, storageConfigAt(brokenDiskPath, true)),
                                     Option.some(dhtClient),
                                     Option.some(singleKeyRing("key-1")));

        // #858: `createAll` performs no DHT I/O any more -- the marker is written only when
        // `StorageFactory.verifyKvMarker` runs post-formation, exactly as `AetherNode.start()`
        // does. Without this call the reboot below would find no marker at all (absent -> success),
        // never reaching the keyring-mismatch this test pins.
        seeded.get(INSTANCE)
              .dhtMarkerCheck()
              .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                 .await()
                                                 .onFailure(cause -> fail("writing the DHT marker on first boot failed: " + cause.message())));

        writeThrough(seeded.get(INSTANCE));

        var reboot = createAllOrFail(Map.of(INSTANCE, storageConfigAt(brokenDiskPath, false)),
                                     Option.some(dhtClient),
                                     Option.none());

        var check = reboot.get(INSTANCE).dhtMarkerCheck();

        assertThat(check.isPresent()).as("an instance with a DHT tier must always carry a marker check for "
                                         + "AetherNode.start() to verify post-formation")
                                     .isTrue();

        check.onPresent(c -> StorageFactory.verifyKvMarker(markers.core(), c)
                                           .await()
                                           .onSuccess(_ -> fail("booting a previously-encrypted DHT namespace with the "
                                                                + "disk tier unavailable and no keyring for this instance "
                                                                + "must fail closed, not silently resolve the read gate "
                                                                + "over existing ciphertext"))
                                           .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class)));
    }

    /// #875: the test above proves `verifyKvMarker`'s RETURNED `Promise` fails with the refusal
    /// cause -- it says nothing about `check.readGate()` itself, the shared promise
    /// [org.pragmatica.aether.storage.DhtStorageTier] actually blocks on. `DhtStorageTierTest`'s
    /// admission-race coverage constructs and resolves `readGate` BY HAND
    /// (`readGate.resolve(Result.failure(refusal))`), so it pins `DhtStorageTier`'s reaction to an
    /// already-resolved gate but cannot prove `verifyKvMarker` is what resolves it in production --
    /// that pins its own fixture, not the production path. This test drives the real
    /// no-keyring-refusal branch end to end (same setup as the test above) and reads `readGate()`
    /// directly afterward; nothing here calls `.resolve(...)`. Before #875, the failure branch of
    /// `verifyKvMarker` left `readGate` unresolved, so a caller racing this check (a read/write
    /// arriving mid-formation) would wait out the full `admissionTimeout` and see
    /// `StorageError.TierNotAdmitted` instead of the real cause asserted here.
    @Test
    void verifyKvMarker_resolvesReadGate_withRefusalCause_onProductionFailurePath() throws IOException {
        var brokenDiskPath = tempDir.resolve("vault-disk-unavailable-gate");

        Files.writeString(brokenDiskPath, "a plain file here forces LocalDiskTier construction to fail");

        var dhtClient = new InMemoryDHTClient();
        var seeded = createAllOrFail(Map.of(INSTANCE, storageConfigAt(brokenDiskPath, true)),
                                     Option.some(dhtClient),
                                     Option.some(singleKeyRing("key-1")));

        seeded.get(INSTANCE)
              .dhtMarkerCheck()
              .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                 .await()
                                                 .onFailure(cause -> fail("writing the DHT marker on first boot failed: " + cause.message())));

        var reboot = createAllOrFail(Map.of(INSTANCE, storageConfigAt(brokenDiskPath, false)),
                                     Option.some(dhtClient),
                                     Option.none());

        var check = reboot.get(INSTANCE).dhtMarkerCheck();

        assertThat(check.isPresent()).as("an instance with a DHT tier must always carry a marker check for "
                                         + "AetherNode.start() to verify post-formation")
                                     .isTrue();

        check.onPresent(c -> {
            StorageFactory.verifyKvMarker(markers.core(), c)
                          .await()
                          .onSuccess(_ -> fail("booting a previously-encrypted DHT namespace with no keyring "
                                              + "must fail closed"))
                          .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));

            // #875: the gate itself, not merely the returned Promise, must carry the refusal. `readGate`
            // is independent of `DhtStorageTier`'s `admissionTimeout` -- that bound applies only to the
            // `.map()`-derived promise inside `DhtStorageTier#admission`, never to `readGate` itself -- so
            // if `verifyKvMarker`'s failure branch ever dropped `check.readGate().resolve(...)`, an
            // unbounded `.await()` here would hang forever, not for 30s. Bounded so that regressing
            // :560-563 turns this test RED with a fast assertion failure instead of wedging the build:
            // `await(SHORT_MARKER_TIMEOUT)` yields `CoreError.Timeout`, which fails the `isInstanceOf`
            // check below in milliseconds.
            c.readGate()
             .await(SHORT_MARKER_TIMEOUT)
             .onSuccess(_ -> fail("#875: a refused marker check must resolve readGate to FAILURE with the "
                                  + "refusal cause, not success -- a caller racing this check must fail "
                                  + "immediately, not be admitted"))
             .onFailure(cause -> assertThat(cause).as("#875: readGate must carry the SAME refusal cause the "
                                                       + "returned Promise failed with, not a generic or "
                                                       + "unresolved state (or, if this is a "
                                                       + "CoreError.Timeout, readGate was never resolved at all)")
                                                   .isInstanceOf(EncryptionError.EncryptedTierRequiresKeyring.class));
        });
    }

    /// #858 C2: two distinct causes must never be conflated. Marker read/write timing out after
    /// formation (this test: the Core KV barrier round never answers, D6) means `start()` never learned
    /// whether a marker exists at all -- fails on `EncryptionError.DhtMarkerCheckTimedOut`. That is
    /// the opposite situation from `EncryptedTierRequiresKeyring` (the marker WAS read successfully
    /// and says encrypted with no keyring configured): a never-resolving barrier must never be
    /// misreported as that cause. #1052: this pins ONE attempt's cause; the retrying check around it treats
    /// the cause as transient (`StorageFactoryKvMarkerRetryTest`). Uses the package-private
    /// `attemptKvMarker(..., timeout)` test seam
    /// (mirrors `MavenProtocolRoutesTimeoutTest`'s injected `SHORT_TIMEOUT`) so this proves the bound
    /// in milliseconds rather than waiting out the real 30s `DHT_MARKER_TIMEOUT`.
    @Test
    void verifyKvMarker_fails_withDhtMarkerCheckTimedOut_whenDhtClientNeverResponds() {
        var neverRespondingClient = new NeverRespondingDHTClient();
        var seeded = createAllOrFail(Map.of(INSTANCE, storageConfigAt(tempDir.resolve("vault-hang"), false)),
                                     Option.some(neverRespondingClient),
                                     Option.none());

        var check = seeded.get(INSTANCE).dhtMarkerCheck();

        assertThat(check.isPresent()).as("an instance with a DHT tier must always carry a marker check for "
                                         + "AetherNode.start() to verify post-formation")
                                     .isTrue();
        markers.hangNextBarriers(1);

        check.onPresent(c -> StorageFactory.attemptKvMarker(markers.core(), c, SHORT_MARKER_TIMEOUT)
                                           .await()
                                           .onSuccess(_ -> fail("a marker check whose DHT round trip never resolves must "
                                                                + "not succeed"))
                                           .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.DhtMarkerCheckTimedOut.class)));
    }

    /// #253 SHOULD-FIX #1 (2026-09-04 ruling): the legacy/forward-direction counterpart to the test
    /// above, on the same degraded (disk-unavailable) path -- confirms the new DHT marker mechanism
    /// leaves the EXISTING, unchanged per-block legacy-plaintext detection
    /// ([org.pragmatica.storage.EncryptingStorageTier#get]) untouched. There is still no boot-time
    /// FORWARD scan for a DHT tier (unlike [org.pragmatica.storage.EncryptingStorageTier#wrapLocalDisk]'s
    /// directory walk) -- a raw plaintext block written before encryption was ever enabled for this
    /// namespace is invisible to the marker write/check added above, and stays detectable only
    /// reactively, per read, exactly as before this round.
    @Test
    void createAll_stillRefusesLegacyPlaintextBlock_perRead_onDhtTier_whenDiskUnavailable() throws IOException {
        var brokenDiskPath = tempDir.resolve("vault-disk-unavailable-legacy");

        Files.writeString(brokenDiskPath, "a plain file here forces LocalDiskTier construction to fail");

        var dhtClient = new InMemoryDHTClient();
        var legacyBlockId = BlockId.blockId(PLAINTEXT).unwrap();

        // Seeds a RAW plaintext block directly into the DHT store, exactly as a pre-#253 unencrypted
        // boot would have left it -- bypassing the tier entirely, mirroring `seedRawPlaintextBlock`'s
        // disk-side technique. No marker exists yet, so this is the "empty/fresh" case as far as the
        // new marker check is concerned.
        dhtClient.put(INSTANCE + "-blocks/" + legacyBlockId.hexString(), PLAINTEXT)
                 .await()
                 .onFailure(cause -> fail("seeding a raw plaintext DHT block failed: " + cause.message()));

        var seeded = createAllOrFail(Map.of(INSTANCE, storageConfigAt(brokenDiskPath, true)),
                                     Option.some(dhtClient),
                                     Option.some(singleKeyRing("key-1")));

        // #858: `DhtStorageTier.get()` is now gated on a per-instance readGate that only
        // `StorageFactory.verifyKvMarker` resolves -- mirroring the post-formation step
        // `AetherNode.start()` runs before the node reports ready. An unresolved gate would hang
        // the read below forever (`.await()` has no timeout), so verify the marker first, exactly
        // as production does.
        seeded.get(INSTANCE)
              .dhtMarkerCheck()
              .onPresent(check -> StorageFactory.verifyKvMarker(markers.core(), check)
                                                 .await()
                                                 .onFailure(cause -> fail("verifying the DHT marker failed: " + cause.message())));

        seeded.get(INSTANCE)
              .instance()
              .get(legacyBlockId)
              .await()
              .onSuccess(_ -> fail("a raw plaintext block predating encryption must not decrypt or pass through "
                                   + "silently just because a later boot enabled encryption over this DHT namespace"))
              .onFailure(cause -> assertThat(cause).isInstanceOf(EncryptionError.LegacyPlaintextBlock.class));
    }

    /// O-1219-ENC-B.am1/am2 (C-ENC-B-CENSUS Q5/Q6): the boot decision with `[backup]` stated, reduced to the
    /// `backupWithRemote` boolean exactly as `StorageAssembly` reduces it, through [StorageFactory#backupWithRemote].
    /// `artifacts`/`content` get explicit plaintext disk paths, so the only encrypted arms are the ones a case names.
    private Result<Map<String, StorageFactory.StorageSetup>> bootWithBackup(Path instanceDir,
                                                                            boolean instanceEncrypted,
                                                                            Option<DHTClient> dhtClient,
                                                                            Option<EncryptionKeyring> keyring,
                                                                            Option<EncryptionKeyring> streamsKeyring,
                                                                            Option<BackupConfig> backup) {
        var configs = Map.of(INSTANCE, storageConfigAt(instanceDir, instanceEncrypted),
                             ARTIFACTS, storageConfigAt(instanceDir.resolveSibling(instanceDir.getFileName() + "-artifacts"), false),
                             CONTENT, storageConfigAt(instanceDir.resolveSibling(instanceDir.getFileName() + "-content"), false));

        return StorageFactory.createAll(configs,
                                         NODE_ID,
                                         dhtClient,
                                         keyring,
                                         new StorageFactory.StreamSetupRequest(dhtClient,
                                                                               instanceDir.resolveSibling(instanceDir.getFileName() + "-streams"),
                                                                               NODE_ID,
                                                                               streamsKeyring),
                                         synthesisDefaults(),
                                         Runtime.getRuntime()::maxMemory,
                                         StorageFactory.backupWithRemote(backup));
    }

    private Option<BackupConfig> backupWithRemote(String remote) {
        return Option.some(BackupConfig.backupConfig(true, tempDir.resolve("backup").toString(), remote, BackupConfig.RestoreMode.AUTO));
    }

    private static void assertRefusedForMissingBackup(Result<Map<String, StorageFactory.StorageSetup>> boot, String instanceName, String row) {
        boot.onSuccess(_ -> fail(row + ": boot must refuse an encrypted DHT namespace that no remote backup keeps"))
            .onFailure(cause -> assertThat(cause).as(row + ": the refusal is EncryptedDhtRequiresBackup naming the instance")
                                                 .isEqualTo(new EncryptionError.EncryptedDhtRequiresBackup(instanceName)));
    }

    /// R1: an encrypted instance with a DHT tier and no `[backup]` is refused at boot, naming the instance, and the
    /// refused boot stamps no marker on its disk.
    @Test
    void encryptedDht_withoutBackup_isRefusedAtBoot_namingTheInstance() {
        var instanceDir = tempDir.resolve("r1-vault-disk");

        assertRefusedForMissingBackup(bootWithBackup(instanceDir,
                                                     true,
                                                     Option.some(new InMemoryDHTClient()),
                                                     Option.some(singleKeyRing("key-1")),
                                                     Option.none(),
                                                     Option.none()),
                                      INSTANCE,
                                      "R1");
        assertThat(Files.exists(instanceDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME))).as("R1: a refused boot stamps no marker")
                                                                                       .isFalse();
    }

    /// R2: `[backup]` enabled with a blank `remote` is a local-only backup, which keeps nothing outside the node's failure
    /// domain (am1 section 4); it is refused exactly as no `[backup]` at all.
    @Test
    void encryptedDht_withLocalOnlyBackup_isRefusedAtBoot() {
        assertRefusedForMissingBackup(bootWithBackup(tempDir.resolve("r2-vault-disk"),
                                                     true,
                                                     Option.some(new InMemoryDHTClient()),
                                                     Option.some(singleKeyRing("key-1")),
                                                     Option.none(),
                                                     backupWithRemote("")),
                                      INSTANCE,
                                      "R2");
    }

    /// R3: the same instance with `[backup]` and a remote boots; its namespace then opens once covered (the gate).
    @Test
    void encryptedDht_withRemoteBackup_boots() {
        bootWithBackup(tempDir.resolve("r3-vault-disk"),
                       true,
                       Option.some(new InMemoryDHTClient()),
                       Option.some(singleKeyRing("key-1")),
                       Option.none(),
                       backupWithRemote("file:///srv/aether-backup.git"))
            .onFailure(cause -> fail("R3: an encrypted DHT instance with a backup remote must boot: " + cause.message()))
            .onSuccess(setups -> assertThat(setups).containsKey(INSTANCE));
    }

    /// R4 (keep-out): an encrypted instance with no DHT tier keeps its marker FILE on its own disk, so it needs no remote
    /// backup and boots without `[backup]`.
    @Test
    void encryptedLocalDisk_withoutDhtTier_withoutBackup_boots() {
        var instanceDir = tempDir.resolve("r4-vault-disk");

        bootWithBackup(instanceDir, true, Option.none(), Option.some(singleKeyRing("key-1")), Option.none(), Option.none())
            .onFailure(cause -> fail("R4: an encrypted instance with no DHT tier must boot without [backup]: " + cause.message()))
            .onSuccess(setups -> assertThat(setups).containsKey(INSTANCE));
        assertThat(Files.exists(instanceDir.resolve(EncryptingStorageTier.MARKER_FILE_NAME))).as("R4: its marker file stays on its disk")
                                                                                       .isTrue();
    }

    /// R5: `streams_encrypted` over a DHT client and no backup remote is refused by the streams arm, naming `streams`.
    @Test
    void encryptedStreams_withDhtClient_withoutBackup_isRefusedAtBoot() {
        assertRefusedForMissingBackup(bootWithBackup(tempDir.resolve("r5-vault-disk"),
                                                     false,
                                                     Option.some(new InMemoryDHTClient()),
                                                     Option.none(),
                                                     Option.some(singleKeyRing("key-1")),
                                                     Option.none()),
                                      STREAMS,
                                      "R5");
    }

    /// R6: a plaintext DHT namespace needs no backup: nothing is lost with the marker that a keyring-less boot cannot
    /// rebuild.
    @Test
    void plaintextDht_withoutBackup_boots() {
        bootWithBackup(tempDir.resolve("r6-vault-disk"), false, Option.some(new InMemoryDHTClient()), Option.none(), Option.none(), Option.none())
            .onFailure(cause -> fail("R6: a plaintext DHT instance must boot without [backup]: " + cause.message()))
            .onSuccess(setups -> assertThat(setups).containsKey(INSTANCE));
    }


    /// In-memory `DHTClient` stub backed by a `ConcurrentHashMap`, plus a raw-value accessor so a
    /// test can read what the DHT tier actually stored without decrypting through it. Mirrors
    /// `StorageMaintenanceWiringTest.InMemoryDHTClient` -- duplicated for the same reason recorded
    /// there: package-private test doubles are not reusable across files.
    private static final class InMemoryDHTClient implements DHTClient {
        private final ConcurrentHashMap<String, byte[]> store = new ConcurrentHashMap<>();
        private final AtomicInteger contentAddressedReads = new AtomicInteger();

        @Override
        public Promise<Option<byte[]>> get(byte[] key) {
            return Promise.success(option(store.get(keyString(key))).map(v -> copyOf(v, v.length)));
        }

        /// A6: counted, so a test can tell which read path the DHT tier took.
        @Override
        public Promise<Option<byte[]>> getContentAddressed(byte[] key, byte[] sha256) {
            contentAddressedReads.incrementAndGet();

            return get(key);
        }

        @Override
        public Promise<Unit> put(byte[] key, byte[] value) {
            store.put(keyString(key), copyOf(value, value.length));
            return Promise.success(unit());
        }

        @Override
        public Promise<Boolean> remove(byte[] key) {
            return Promise.success(store.remove(keyString(key)) != null);
        }

        @Override
        public Promise<Boolean> exists(byte[] key) {
            return Promise.success(store.containsKey(keyString(key)));
        }

        /// Never invoked on the storage-tier path (`DhtStorageTier` only calls get/put/remove/exists).
        /// Returns null to match the shape the sibling stub in `StorageMaintenanceWiringTest` already
        /// established rather than introducing a second convention for the same unreachable method.
        @Override
        public Partition partitionFor(byte[] key) {
            return null;
        }

        /// `DhtStorageTier`'s key layout: `<prefix>/<blockId hex>`.
        Option<byte[]> rawValue(String keyPrefix, BlockId id) {
            return option(store.get(keyPrefix + "/" + id.hexString()));
        }

        private static String keyString(byte[] key) {
            return new String(key, StandardCharsets.UTF_8);
        }
    }

    /// #858 C2: a `DHTClient` whose round trip never resolves, so `verifyKvMarker`'s `.timeout(...)`
    /// is the only thing that ever completes the call -- proving the timeout cause fires on a hung
    /// client rather than only on an explicit test-injected failure. Mirrors
    /// `MavenProtocolRoutesTimeoutTest`'s `neverResolvingHandler()` idiom (`Promise.promise()`, never
    /// resolved).
    private static final class NeverRespondingDHTClient implements DHTClient {
        @Override
        public Promise<Option<byte[]>> get(byte[] key) {
            return Promise.promise(); // never resolves
        }

        @Override
        public Promise<Unit> put(byte[] key, byte[] value) {
            return Promise.promise(); // never resolves
        }

        @Override
        public Promise<Boolean> remove(byte[] key) {
            return Promise.promise(); // never invoked on this path; kept unresolved for consistency
        }

        @Override
        public Promise<Boolean> exists(byte[] key) {
            return Promise.promise(); // never invoked on this path; kept unresolved for consistency
        }

        @Override
        public Partition partitionFor(byte[] key) {
            return null;
        }
    }
}
