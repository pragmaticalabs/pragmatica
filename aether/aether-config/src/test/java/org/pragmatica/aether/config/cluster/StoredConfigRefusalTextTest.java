// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.config.cluster;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.pragmatica.config.toml.TomlDocument;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// The refusal of a configuration text the server holds names the key and the expectation in both texts, never the value: the
/// server writes `message()` into logs, warnings and records, and answers a client with `clientMessage()`.
class StoredConfigRefusalTextTest {
    private static final String PLANTED = "planted-config-value";
    private static final String TOO_SMALL = "-7391";
    private static final String TOO_SHORT = "7391ms";
    /// 2^32 + 80: the low 32 bits alone are a valid port.
    private static final String TRUNCATES_TO_80 = "4294967376";
    private static final String VALID = """
        config_version = "1.0.0"

        [cluster]
        name = "production"
        version = "1.0.0"

        [source.local]
        type = "forge"

        [source.local.core]
        count = 3
        """;

    /// One refused text: `key` is what both texts must name, `value` what neither may repeat.
    private record Refused(String name, String key, String value, String toml) {
        @Override
        public String toString() {
            return name + " = " + value;
        }

        static Refused refused(String name, String key, String value, String toml) {
            return new Refused(name, key, value, toml);
        }

        static Refused appended(String key, String value, String section) {
            return refused(key, key, value, VALID + section);
        }

        static Refused replaced(String key, String value, String line, String replacement) {
            return refused(key, key, value, VALID.replace(line, replacement));
        }

        static Refused inSource(String key, String value, String line) {
            return replaced("source.local." + key, value, "type = \"forge\"", "type = \"forge\"\n" + line);
        }
    }

    @Test
    void validText_isAccepted() {
        assertThat(ClusterBootstrapConfigParser.parseStored(VALID).isSuccess()).isTrue();
    }

    @ParameterizedTest
    @MethodSource("refusedConfigurations")
    void storedConfiguration_refusalNamesTheKey_neverTheValue(Refused refused) {
        assertNamesTheKeyOnly(refused, refusal(ClusterBootstrapConfigParser.parseStored(refused.toml())));
    }

    private static Stream<Refused> refusedConfigurations() {
        return Stream.of(Refused.replaced("config_version", PLANTED, "config_version = \"1.0.0\"", assigned("config_version", PLANTED)),
                         Refused.replaced("config_version", "9." + PLANTED, "config_version = \"1.0.0\"", assigned("config_version", "9." + PLANTED)),
                         Refused.replaced("cluster.name", PLANTED + " !", "name = \"production\"", assigned("name", PLANTED + " !")),
                         Refused.replaced("source.local.type", PLANTED, "type = \"forge\"", assigned("type", PLANTED)),
                         Refused.inSource("provider", PLANTED, assigned("provider", PLANTED)),
                         Refused.inSource("replacement_ceiling", PLANTED, assigned("replacement_ceiling", PLANTED)),
                         Refused.inSource("replacement_ceiling", "0ms", assigned("replacement_ceiling", "0ms")),
                         Refused.inSource("replacement_ceiling", TOO_SHORT, assigned("replacement_ceiling", TOO_SHORT)),
                         Refused.inSource("lead_time", PLANTED, assigned("lead_time", PLANTED)),
                         Refused.inSource("cost_class", PLANTED, assigned("cost_class", PLANTED)),
                         Refused.inSource("fallback", PLANTED, assigned("fallback", PLANTED)),
                         Refused.inSource("max_nodes", TOO_SMALL, "max_nodes = " + TOO_SMALL),
                         Refused.inSource("max_nodes", PLANTED, assigned("max_nodes", PLANTED)),
                         Refused.inSource("inherit", PLANTED, assigned("inherit", PLANTED)),
                         Refused.refused("template chain", "Template inheritance depth exceeded 16", PLANTED, templateChain()),
                         Refused.replaced("cluster.max_nodes", TOO_SMALL, "name = \"production\"", "name = \"production\"\nmax_nodes = " + TOO_SMALL),
                         Refused.appended("source.local.lead_time.core", PLANTED, section("source.local.lead_time", assigned("core", PLANTED))),
                         Refused.appended("source.local.lead_time.core", "0ms", section("source.local.lead_time", assigned("core", "0ms"))),
                         Refused.appended("source.local.node_config.backup.path", PLANTED,
                                          section("source.local.node_config.backup", "enabled = true\n" + assigned("path", PLANTED))),
                         Refused.appended("source.local.firewall.allow_ingress.port", PLANTED,
                                          section("source.local.firewall", "allow_ingress = [{ port = \"" + PLANTED + "\" }]")),
                         Refused.appended("source.local.firewall.allow_ingress.port", PLANTED,
                                          "\n[[source.local.firewall.allow_ingress]]\n" + assigned("port", PLANTED) + "\n"),
                         Refused.appended("source.local.firewall.allow_ingress", PLANTED,
                                          section("source.local.firewall", "allow_ingress = [\"" + PLANTED + "\"]")),
                         Refused.appended("source.local.firewall.allow_ingress.port", TRUNCATES_TO_80,
                                          section("source.local.firewall", "allow_ingress = [{ port = " + TRUNCATES_TO_80 + " }]")),
                         Refused.appended("source.local.firewall.allow_ingress.port", "80.5",
                                          section("source.local.firewall", "allow_ingress = [{ port = 80.5 }]")),
                         Refused.appended("source.local.node_config.app-http.api-keys.<redacted>.inherit", PLANTED,
                                          section("source.local.node_config.app-http.api-keys." + PLANTED, assigned("inherit", "missing"))),
                         Refused.appended("community_policy.viability_floor", TOO_SMALL, section("community_policy", "viability_floor = " + TOO_SMALL)),
                         Refused.appended("community_policy.max_size", "739173", section("community_policy", "max_size = 739173")),
                         Refused.appended("community_policy.max_communities", TOO_SMALL, section("community_policy", "max_communities = " + TOO_SMALL)),
                         Refused.appended("Community stable", PLANTED,
                                          section("community.stable", "target_size = 3")
                                          + section("community.stable.placement.first", assigned("source", PLANTED))));
    }

    @ParameterizedTest
    @MethodSource("refusedRollbackPolicies")
    void storedRollbackPolicy_refusalNamesTheKey_neverTheValue(Refused refused) {
        assertNamesTheKeyOnly(refused, refusal(RollbackPolicyParser.fromClusterToml(Option.some(refused.toml()))));
    }

    private static Stream<Refused> refusedRollbackPolicies() {
        return Stream.of(Refused.appended("[rollback] cooldown", PLANTED, section("rollback", assigned("cooldown", PLANTED))),
                         Refused.appended("[rollback] cooldown", TOO_SMALL, section("rollback", "cooldown = " + TOO_SMALL)),
                         Refused.appended("[rollback] bake_window", "0ms", section("rollback", assigned("bake_window", "0ms"))),
                         Refused.appended("[rollback] max_rollbacks", PLANTED, section("rollback", assigned("max_rollbacks", PLANTED))),
                         Refused.appended("[rollback] max_rollbacks", TOO_SMALL, section("rollback", "max_rollbacks = " + TOO_SMALL)));
    }

    @ParameterizedTest
    @MethodSource("refusedReplicationDefaults")
    void storedReplicationDefaults_refusalNamesTheKey_neverTheValue(Refused refused) {
        assertNamesTheKeyOnly(refused, refusal(ReplicationDefaultsParser.fromClusterToml(Option.some(refused.toml()))));
    }

    private static Stream<Refused> refusedReplicationDefaults() {
        return Stream.of(Refused.appended("[replication] replication_factor", TOO_SMALL, section("replication", "replication_factor = " + TOO_SMALL)),
                         Refused.appended("[replication] confirmation_factor", TOO_SMALL, section("replication", "confirmation_factor = " + TOO_SMALL)),
                         Refused.appended("[replication] tombstone_retention", PLANTED, section("replication", assigned("tombstone_retention", PLANTED))),
                         Refused.appended("[replication] tombstone_retention", TOO_SHORT, section("replication", assigned("tombstone_retention", TOO_SHORT))),
                         Refused.appended("[replication.cluster_events] confirmation_factor", TOO_SMALL,
                                          section("replication.cluster_events", "confirmation_factor = " + TOO_SMALL)),
                         Refused.appended("[cache] replication_factor", TOO_SMALL, section("cache", "replication_factor = " + TOO_SMALL)),
                         Refused.appended("[cache] confirmation_factor", TOO_SMALL, section("cache", "confirmation_factor = " + TOO_SMALL)));
    }

    /// The name of an API key section is the key itself, wherever in the document the section sits.
    @Test
    void wrongTypedValueInAnApiKeySection_namesTheSectionWithoutTheKey() {
        assertThat(expectationIn("app-http.api-keys." + PLANTED)).startsWith("app-http.api-keys.<redacted>.roles").doesNotContain(PLANTED);
        assertThat(expectationIn("source.local.node_config.app-http.api-keys." + PLANTED))
            .startsWith("source.local.node_config.app-http.api-keys.<redacted>.roles")
            .doesNotContain(PLANTED);
    }

    /// The text a client gets for a file its operator holds: the log text of [ClusterBootstrapConfigParser#parse] keeps the value.
    @Test
    void operatorHeldFile_firewallPort_logTextKeepsTheValue_clientTextDoesNot() {
        var cause = refusal(ClusterBootstrapConfigParser.parse(VALID + section("source.local.firewall",
                                                                               "allow_ingress = [{ port = \"" + PLANTED + "\" }]")));

        assertThat(cause.message()).contains("source.local.firewall.allow_ingress.port").contains(PLANTED);
        assertThat(cause.clientMessage()).contains("source.local.firewall.allow_ingress.port must be an integer").doesNotContain(PLANTED);
    }

    @Test
    void firewallPortAsDigitsInAString_isAccepted() {
        ClusterBootstrapConfigParser.parseStored(VALID + section("source.local.firewall", "allow_ingress = [{ port = \"8070\" }]"))
                                    .onFailure(cause -> fail(cause.message()))
                                    .onSuccess(config -> assertThat(config.sources().get("local").firewallRules()).extracting(FirewallRule::port)
                                                                                                                   .containsExactly(8070));
    }

    @Test
    void firewallRuleWithoutAPort_isRefusedAsMissing_neverAsZero() {
        var cause = refusal(ClusterBootstrapConfigParser.parseStored(VALID + section("source.local.firewall",
                                                                                     "allow_ingress = [{ protocol = \"tcp\" }]")));

        assertThat(cause.message()).contains("source.local.firewall.allow_ingress.port is required").doesNotContain("0");
        assertThat(cause.clientMessage()).isEqualTo(cause.message());
    }

    private static void assertNamesTheKeyOnly(Refused refused, Cause cause) {
        assertThat(cause.message()).contains(refused.key()).doesNotContain(refused.value());
        assertThat(cause.clientMessage()).contains(refused.key()).doesNotContain(refused.value());
    }

    /// 16 templates, each inheriting the next: the last one is where the depth limit refuses.
    private static String templateChain() {
        var links = IntStream.rangeClosed(1, 15)
                             .mapToObj(index -> section("template.t" + index, assigned("inherit", index == 15 ? PLANTED : "t" + (index + 1))))
                             .collect(Collectors.joining());

        return VALID.replace("type = \"forge\"", "type = \"forge\"\n" + assigned("inherit", "t1"))
               + links
               + section("template." + PLANTED, assigned("image", "base"));
    }

    private static String expectationIn(String section) {
        return ClusterBootstrapConfigValidator.expectationInSection(new TomlDocument.TypeMismatch(section, "roles", "list", PLANTED));
    }

    private static String assigned(String key, String value) {
        return key + " = \"" + value + "\"";
    }

    private static String section(String name, String body) {
        return "\n[" + name + "]\n" + body + "\n";
    }

    private static Cause refusal(Result<?> result) {
        return result.fold(cause -> cause, _ -> fail("expected a refusal"));
    }
}
