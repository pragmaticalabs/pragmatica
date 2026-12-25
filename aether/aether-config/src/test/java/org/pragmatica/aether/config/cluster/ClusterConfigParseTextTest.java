// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.DynamicTest.stream;
import static org.junit.jupiter.api.Named.named;


/// The refusal of a stored configuration that does not parse names the line and never quotes it: neither the client text nor the
/// text the server logs.
class ClusterConfigParseTextTest {
    private static final String PLANTED = "planted-config-value";
    private static final String MALFORMED = """
        [cluster]
        name = "production"
        %s
        """.formatted(PLANTED);

    @TestFactory
    Stream<DynamicTest> malformedText_refusalNamesTheLine_neverQuotesIt() {
        return stream(Stream.of(named("cluster configuration", refusal(ClusterBootstrapConfigParser.parse(MALFORMED))),
                                named("submitted cluster configuration", refusal(ClusterBootstrapConfigParser.parseSubmitted(MALFORMED))),
                                named("rollback policy", refusal(RollbackPolicyParser.fromClusterToml(Option.some(MALFORMED)))),
                                named("replication defaults",
                                      refusal(ReplicationDefaultsParser.fromClusterToml(Option.some(MALFORMED))))),
                      ClusterConfigParseTextTest::assertNamesTheLineOnly);
    }

    @Test
    void wrongTypedValue_clientTextNamesTheKeyAndTheType_neverTheValue() {
        var cause = refusal(ClusterBootstrapConfigParser.parse("""
            config_version = "1.0.0"

            [cluster]
            name = "production"
            version = "1.0.0"

            [cluster.core]
            max_unavailable = "%s"

            [source.local]
            type = "forge"

            [source.local.core]
            count = 3
            """.formatted(PLANTED)));

        assertThat(cause.clientMessage()).contains("max_unavailable: expected integer").doesNotContain(PLANTED);
    }

    @Test
    void refusedValue_clientTextNamesTheKey_neverTheValue() {
        var cause = refusal(ClusterBootstrapConfigParser.parse("""
            config_version = "1.0.0"

            [cluster]
            name = "production"
            version = "1.0.0"

            [source.local]
            type = "forge"
            replacement_ceiling = "%s"

            [source.local.core]
            count = 3
            """.formatted(PLANTED)));

        assertThat(cause.clientMessage()).contains("replacement_ceiling").doesNotContain(PLANTED);
    }

    private static void assertNamesTheLineOnly(Cause cause) {
        assertThat(cause.message()).contains("line 3").doesNotContain(PLANTED);
        assertThat(cause.clientMessage()).contains("line 3").doesNotContain(PLANTED);
    }

    private static Cause refusal(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal"));
    }
}
