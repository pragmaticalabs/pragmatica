// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.net.tcp;

import org.junit.jupiter.api.Test;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.net.tcp.security.CertificateProviderError;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// #2108: a type that embeds another cause's text must keep what that cause hides out of its own client text. Each row
/// builds a type around a held cause whose `message()` carries the marker (a throwable's printed stack trace) and whose
/// `clientMessage()` hides it; the marker must reach `message()` (logs) and must not reach `clientMessage()` (clients).
class TcpErrorClientTextTest {
    private static final String MARKER = "MARKER-2108-held-cause-detail";
    private static final Throwable THROWN = new RuntimeException(MARKER);
    private static final Cause HELD = Causes.fromThrowable(THROWN);

    private static Map<String, Cause> table() {
        var table = new LinkedHashMap<String, Cause>();

        table.put("TlsError.ServerTlsRefused", new TlsError.ServerTlsRefused("node", "server", HELD));
        table.put("CertificateProviderError.CaGenerationFailed", new CertificateProviderError.CaGenerationFailed(THROWN));
        table.put("CertificateProviderError.CertificateIssueFailed", new CertificateProviderError.CertificateIssueFailed("n1", THROWN));
        table.put("CertificateProviderError.KeyDerivationFailed", new CertificateProviderError.KeyDerivationFailed(THROWN));

        return table;
    }

    @Test
    void heldCauseControl_carriesTheMarkerInItsMessageAndHidesItInItsClientMessage() {
        assertThat(HELD.message()).contains(MARKER);
        assertThat(HELD.clientMessage()).doesNotContain(MARKER);
    }

    @Test
    void everyFixedType_keepsTheHeldCausesMarkerOutOfItsClientMessage() {
        var table = table();

        assertThat(table).isNotEmpty();

        for (var row : table.entrySet()) {
            assertThat(row.getValue().message()).as(row.getKey() + " message()").contains(MARKER);
            assertThat(row.getValue().clientMessage()).as(row.getKey() + " clientMessage()").doesNotContain(MARKER);
        }
    }
}
