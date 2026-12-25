package org.pragmatica.aether.config.cluster;

import java.util.List;
import java.util.stream.Stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Result;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// A submitted text is accepted only when every `firewall` setting of a source is written in a form the parser reads.
class SubmittedFirewallFormTest {
    private static final String PLANTED = "planted-config-value";
    private static final String KEY = "source.local.firewall.allow_ingress";
    private static final String RULE = "{ port = 8070 }";
    private static final String TABLES = "\n[[source.local.firewall.allow_ingress]]\nport = 8070\n";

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

    /// One submitted text, by the way its firewall setting is written.
    private record Written(String form, String toml) {
        @Override
        public String toString() {
            return form;
        }

        static Written written(String form, String toml) {
            return new Written(form, toml);
        }

        static Written inSource(String form, String line) {
            return written(form, VALID.replace("type = \"forge\"", "type = \"forge\"\n" + line));
        }

        static Written appended(String form, String tail) {
            return written(form, VALID + tail);
        }

        /// The source inherits `[template.base]`, whose own keys are `body`, which may go on to open sections.
        static Written fromTemplate(String form, String body) {
            return written(form, inSource(form, "inherit = \"base\"").toml() + "\n[template.base]\n" + body);
        }
    }

    @ParameterizedTest
    @MethodSource("unreadForms")
    void unreadForm_isRefused_namingTheKeyNeverTheValue(Written written) {
        var cause = refusal(ClusterBootstrapConfigParser.parseSubmitted(written.toml()));

        assertThat(cause.message()).contains(KEY, "[[" + KEY + "]]").doesNotContain(PLANTED);
        assertThat(cause.clientMessage()).contains(KEY).doesNotContain(PLANTED);
    }

    static Stream<Written> unreadForms() {
        return Stream.of(Written.appended("allow_ingress as a table",
                                          section("source.local.firewall", "allow_ingress = { port = 22 }")),
                         Written.appended("allow_ingress as a string",
                                          section("source.local.firewall", assigned("allow_ingress", PLANTED))),
                         Written.inSource("firewall as a string", assigned("firewall", PLANTED)),
                         Written.inSource("firewall as an inline table", "firewall = { allow_ingress = [" + RULE + "] }"),
                         Written.appended("allow_ingress as a single-bracket section",
                                          section("source.local.firewall.allow_ingress", "port = 22")),
                         Written.inSource("allow_ingress as a dotted table", "firewall.allow_ingress.port = 22"),
                         Written.appended("firewall as an array of tables",
                                          "\n[[source.local.firewall]]\n" + assigned("allow_ingress", PLANTED) + "\n"),
                         Written.appended("inline list beside tables",
                                          section("source.local.firewall", "allow_ingress = [{ port = 22 }]") + TABLES),
                         Written.fromTemplate("firewall as a string in a template", assigned("firewall", PLANTED) + "\n"));
    }

    @Test
    void tablesInATemplate_areRefused_namingTheTemplateKey() {
        var written = Written.fromTemplate("tables in a template",
                                           "\n[[template.base.firewall.allow_ingress]]\nport = 8070\n");
        var cause = refusal(ClusterBootstrapConfigParser.parseSubmitted(written.toml()));

        assertThat(cause.message()).contains("template.base.firewall.allow_ingress");
    }

    @ParameterizedTest
    @MethodSource("readForms")
    void readForm_isAccepted_andItsRulesAreRead(Written written) {
        ClusterBootstrapConfigParser.parseSubmitted(written.toml())
                                    .onFailure(cause -> fail(cause.message()))
                                    .onSuccess(config -> assertThat(config.sources().get("local").firewallRules()).extracting(FirewallRule::port)
                                                                   .containsExactly(8070));
    }

    static Stream<Written> readForms() {
        return Stream.of(Written.appended("inline list",
                                          section("source.local.firewall", "allow_ingress = [" + RULE + "]")),
                         Written.appended("array of tables", TABLES),
                         Written.inSource("dotted list", "firewall.allow_ingress = [" + RULE + "]"),
                         Written.fromTemplate("list in a template",
                                              section("template.base.firewall", "allow_ingress = [" + RULE + "]")));
    }

    @ParameterizedTest
    @MethodSource("noRuleForms")
    void absentOrEmptyList_isAccepted_withNoRules(Written written) {
        ClusterBootstrapConfigParser.parseSubmitted(written.toml())
                                    .onFailure(cause -> fail(cause.message()))
                                    .onSuccess(config -> assertThat(config.sources().get("local").firewallRules()).isEqualTo(List.of()));
    }

    static Stream<Written> noRuleForms() {
        return Stream.of(Written.written("absent", VALID),
                         Written.appended("empty list", section("source.local.firewall", "allow_ingress = []")));
    }

    @Test
    void storedText_withAnUnreadForm_stillParses() {
        var stored = VALID + section("source.local.firewall", assigned("allow_ingress", "22"));

        assertThat(ClusterBootstrapConfigParser.parseStored(stored).isSuccess()).isTrue();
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
