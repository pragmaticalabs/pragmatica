// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;


/// TimeSpan PR0 (#4059) — the one identity function for a committed cluster config (R-ONE). Recovery judges "the
/// cluster holds exactly the config this ledger committed" from a value that is equal exactly when the committed configs
/// are equal, and the committed config IS the TOML text (R-INV): the digest is taken over the exact string sent (ledger
/// side) and the exact string the cluster returns (`tomlContent`, recovery side). No parse, no resolution, no object walk,
/// so two texts that parse alike but differ by a byte have different identities.
@SuppressWarnings("JBCT-UTIL-02")
sealed interface ConfigDigest {
    record unused() implements ConfigDigest {}

    /// The identity format this CLI writes. A stored identity under any other prefix was written by another CLI version.
    String TAG = "b1:";

    /// `"b1:" + hex(SHA-256(UTF-8(committedText)))`.
    static String configDigest(String committedText) {
        return TAG + HexFormat.of().formatHex(sha256(committedText.getBytes(StandardCharsets.UTF_8)));
    }

    /// Design-out: every Java platform implementation is required to support SHA-256 (`MessageDigest` contract), so the
    /// lookup cannot fail and the digest is a plain value, as in [KvStoreApiKeyHasher#hashKey].
    @SuppressWarnings({"JBCT-UTIL-01", "JBCT-EX-01"})
    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("SHA-256 not available", e);
        }
    }
}
