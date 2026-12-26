// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.http.security;

import java.nio.charset.StandardCharsets;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.pragmatica.portbind.HeldPort;
import org.pragmatica.testlogging.LogCapture;

import static org.assertj.core.api.Assertions.assertThat;

/// #4548: a published key that cannot be used is reported once per key id, with the cause, however often the set is refreshed.
class JwksKeyStoreUnusableKeyTest {
    private static final String KEYS = """
            {"keys":[{"kid":"k-type","kty":"XYZ"},
                     {"kid":"k-curve","kty":"EC","crv":"P-1","x":"AQ","y":"AQ"}]}
            """;

    @Test
    void unusableKeys_refreshedRepeatedly_areReportedOncePerKeyId() throws Exception {
        var server = HeldPort.httpServer();

        server.createContext("/jwks",
                             exchange -> {
                                 var bytes = KEYS.getBytes(StandardCharsets.UTF_8);
                                 exchange.sendResponseHeaders(200, bytes.length);
                                 exchange.getResponseBody().write(bytes);
                                 exchange.close();
                             });
        server.start();

        try (var store = new JwksKeyStore("http://127.0.0.1:" + server.getAddress().getPort() + "/jwks", 3600);
             var capture = LogCapture.capture(JwksKeyStore.class, Level.WARN, false)) {
            // an unknown id refreshes the set on every call
            store.findKey("k-type", "RS256");
            store.findKey("k-type", "RS256");
            store.findKey("k-curve", "ES256");

            assertThat(capture.entries()).hasSize(2);
            assertThat(capture.entries().getFirst().message()).contains("'k-type'").contains("Unsupported key type: XYZ");
            assertThat(capture.entries().getLast().message()).contains("'k-curve'").contains("Unsupported curve: P-1");
        } finally {
            server.stop(0);
        }
    }
}
