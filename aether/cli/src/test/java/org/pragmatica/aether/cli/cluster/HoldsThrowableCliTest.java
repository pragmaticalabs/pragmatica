// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.cli.cluster;

import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.lang.Cause;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// #4081 (O-1219-4081): each CLI cause type that carries a Throwable keeps the Throwable's text in `message()` (the control, for
/// the operator's log) and hides it from `clientMessage()`.
class HoldsThrowableCliTest {
    private static final String SENTINEL = "SENTINEL-4081-cli-exception-text";
    private static final Path FILE = Path.of("state.json");

    private static Throwable thrown() {
        return new IllegalStateException(SENTINEL);
    }

    @TestFactory
    Stream<DynamicTest> clientMessage_neverCarriesTheThrowableMessage() {
        return stream(Stream.of(named("ApplyLedger.SweepFailed", new ApplyLedger.SweepFailed(FILE, thrown())),
                                named("ApplyState.PersistenceError", new ApplyState.PersistenceError(thrown())),
                                named("ApplyState.UnreadableFile", new ApplyState.UnreadableFile(FILE, thrown())),
                                named("ApplyState.ParseError", new ApplyState.ParseError(thrown())),
                                named("BootstrapPhaseSshKey.FingerprintFailed", new BootstrapPhaseSshKey.FingerprintFailed(thrown())),
                                named("BootstrapStateJson.ParseError", new BootstrapStateJson.ParseError(thrown())),
                                named("BootstrapStatePersistence.PersistenceError", new BootstrapStatePersistence.PersistenceError(thrown())),
                                named("SshKeyResolver.ReadFailed", new SshKeyResolver.ReadFailed("key.pub", thrown()))),
                      HoldsThrowableCliTest::assertHidesThrowableText);
    }

    private static void assertHidesThrowableText(Cause cause) {
        assertThat(cause.message()).contains(SENTINEL);
        assertThat(cause.clientMessage()).doesNotContain(SENTINEL);
    }
}
