// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.aether.node.backup.BackupPreflight;
import org.pragmatica.aether.repository.BuiltinRepository;
import org.pragmatica.aether.node.storage.StorageIdentityError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #2108 (C-2108-1; #4080 adds StorageFactory.StreamDiskTierUnavailable): each cause type that embeds another cause's text declares a FIXED client text naming its failure
/// class. The stored text carries a sentinel: `message()` keeps it for logs (the control), `clientMessage()` never does.
class FixedClientTextNodeTest {
    private static final String SENTINEL = "SECRET-/etc/x";

    @TestFactory
    Stream<DynamicTest> fixedClientText_neverCarriesStoredCauseText() {
        return stream(Stream.of(named("BackupPreflight.GitUnavailable", new BackupPreflight.GitUnavailable(SENTINEL, "[backup] git cannot be run (" + SENTINEL + ")")),
                                named("RepositoryError.NotInStore", new BuiltinRepository.RepositoryError.NotInStore(SENTINEL)),
                                named("StorageIdentityError.Malformed", new StorageIdentityError.Malformed(Path.of("id"), Causes.cause(SENTINEL), "bad id (" + SENTINEL + ")")),
                                named("StorageIdentityError.Unavailable", new StorageIdentityError.Unavailable(Path.of("volume"), Causes.cause(SENTINEL), "no volume (" + SENTINEL + ")")),
                                named("StorageIdentityError.Unreadable", new StorageIdentityError.Unreadable(Path.of("volume"), Causes.cause(SENTINEL), "no volume (" + SENTINEL + ")")),
                                named("StorageIdentityError.WalDirectoryMissing", new StorageIdentityError.WalDirectoryMissing(Path.of("volume"), Causes.cause(SENTINEL), "no volume (" + SENTINEL + ")")),
                                named("StorageFactory.StreamDiskTierUnavailable", StorageFactory.StreamDiskTierUnavailable.streamDiskTierUnavailable(Path.of("segments"), SENTINEL))),
                      FixedClientTextNodeTest::assertHidesSentinel);
    }

    private static void assertHidesSentinel(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
