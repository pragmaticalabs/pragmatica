// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import org.pragmatica.aether.config.BackupConfig;
import org.pragmatica.aether.config.StorageConfig;
import org.pragmatica.aether.node.storage.StorageIdentityLock;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Option;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/// #1276: storage configuration for node tests, rooted in a per-test directory instead of
/// [StorageConfig#storageConfig()]'s machine-global `/data/aether/...` default. On a host where `/data`
/// is writable, tests that resolved that default shared persistent state across runs, trees and
/// branches: one run's encryption marker made every later keyring-less run refuse to boot.
///
/// The roots built here sit UNDER A REGULAR FILE, so no directory can be created beneath them, not
/// even by root. That reproduces exactly what these tests always got on CI and on laptops, where
/// `/data` is not writable: every disk tier degrades to memory + DHT (`handleDiskTierUnavailable`),
/// and nothing touches a shared filesystem.
public sealed interface HermeticStorage {
    /// Name of the regular file the uncreatable storage root is placed under.
    String BLOCKER_FILE = "not-a-directory";

    /// Default-shaped [StorageConfig] with its disk and snapshot paths under `root`.
    static StorageConfig storageConfigAt(Path root, boolean encrypted) {
        return storageConfigAt(root, StorageConfig.storageConfig().walPath(), encrypted);
    }

    /// The same configuration with an explicit `wal_path`; the node reads it from the `streams` section only.
    static StorageConfig storageConfigAt(Path root, String walPath, boolean encrypted) {
        var defaults = StorageConfig.storageConfig();

        return StorageConfig.storageConfig(defaults.memoryMaxBytes(),
                                           defaults.diskMaxBytes(),
                                           root.resolve("storage").toString(),
                                           root.resolve("metadata-snapshots").toString(),
                                           defaults.snapshotMutationThreshold(),
                                           defaults.snapshotMaxInterval(),
                                           defaults.snapshotRetentionCount(),
                                           walPath,
                                           encrypted);
    }

    /// A storage root inside `tempDir` beneath which no directory can be created: `tempDir` gains a
    /// regular file, and the root is a path under it.
    static Path uncreatableRootIn(Path tempDir) {
        var blocker = tempDir.resolve(BLOCKER_FILE);

        if (!Files.exists(blocker)) {
            writeBlocker(blocker);
        }

        return blocker.resolve("aether");
    }

    private static void writeBlocker(Path blocker) {
        try {
            Files.writeString(blocker, "#1276: storage roots under this file cannot be created");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// The synthesis defaults for `StorageFactory.createAll`'s `defaults` overload: the production
    /// default's sizes and intervals with its disk paths under an uncreatable root in `tempDir`.
    static StorageConfig synthesisDefaultsIn(Path tempDir) {
        return storageConfigAt(uncreatableRootIn(tempDir), false);
    }

    /// The `storageConfig` map for an [AetherNodeConfig] that boots through `AetherNode`: an explicit
    /// `artifacts` instance under an uncreatable root in `tempDir`. `content` and the stream data dir are
    /// derived by the node as siblings of the artifacts disk path, so they land under the same root.
    ///
    /// `encrypted` stands in for the synthesized instance's `encrypted = keyring present`: an explicit
    /// section is taken as written, so a test that configures `[storage.encryption]` passes `true` to
    /// keep the artifacts instance covered exactly as the synthesized one would have been.
    static Map<String, StorageConfig> nodeStorageIn(Path tempDir, boolean encrypted) {
        return Map.of("artifacts", storageConfigAt(uncreatableRootIn(tempDir), encrypted));
    }

    /// The same map under a root that CAN be created, for a test that reads the report of an orderly stop: a stop writes a final metadata
    /// snapshot of every instance (#4419), and under the uncreatable root each of them fails and is reported.
    static Map<String, StorageConfig> writableNodeStorageIn(Path tempDir) {
        return Map.of("artifacts", storageConfigAt(tempDir.resolve("aether"), false));
    }

    /// Gives a stream volume its storage id, as an earlier boot would have: a volume that holds stream data but no id refuses the
    /// boot, so a test that plants data identifies the volume first (#3923).
    static StorageId identify(Path volume) {
        return identify(StorageIdentityLock.Request.request(volume, "earlier-node"));
    }

    /// The same for a volume whose WAL disk is explicit.
    static StorageId identify(StorageIdentityLock.Request request) {
        var lock = StorageIdentityLock.acquire(request).unwrap().lock().unwrap();

        lock.release();

        return lock.storageId();
    }

    record unused() implements HermeticStorage {}

    /// O-1219-ENC-B.am1/am2: `[backup]` with a remote, rooted in `tempDir`, for a boot test whose node is encrypted over a DHT
    /// tier but never starts (it is refused at construction for another reason, or asserts only what construction does).
    /// Construction reads the remote only as configuration, so the path is not created; a test that starts the node and
    /// needs the leader's push to land creates a bare repository instead.
    static Option<BackupConfig> constructionOnlyRemoteBackupIn(Path tempDir) {
        return Option.some(BackupConfig.backupConfig(true,
                                                     tempDir.resolve("backups").toString(),
                                                     tempDir.resolve("backup-remote.git").toString(),
                                                     BackupConfig.RestoreMode.AUTO));
    }
}
