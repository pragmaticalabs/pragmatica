package org.pragmatica.jbct.parser;

import java.util.Arrays;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.pragmatica.jbct.parser.v6.Java25ParserV6;

import static org.assertj.core.api.Assertions.assertThat;

/// `RuleKind` is a hand-kept mirror of the generated parser's rule table (`regen_rulekind.py` reports
/// the delta). This test is the gate that keeps the two in step: a grammar change that adds, drops or
/// renumbers a rule fails here until the enum is regenerated.
class RuleKindSyncTest {
    @Test
    void ruleKind_hasOneConstantPerGrammarRulePlusTheTwoSyntheticTailKinds() {
        var mapped = Arrays.stream(RuleKind.values())
                           .filter(kind -> kind != RuleKind.UNKNOWN)
                           .count();
        var grammarRules = Java25ParserV6.ruleKinds().size();

        assertThat(mapped).isEqualTo(grammarRules + 2);
    }

    /// `ERROR` and `_ROOT` are not grammar rules (absent from `ruleKinds()`); the parser appends them to its
    /// rule table straight after the last rule.
    @Test
    void ruleKind_syntheticKindsFollowTheLastGrammarRule() {
        var grammarRules = Java25ParserV6.ruleKinds().size();

        assertThat(RuleKind.ERROR.kindId()).isEqualTo(grammarRules);
        assertThat(RuleKind.ROOT.kindId()).isEqualTo(grammarRules + 1);
    }

    @Test
    void ruleKind_mirrorsParserKindIdAndNameForEveryRule() {
        var mismatches = Java25ParserV6.ruleKinds()
                                       .entrySet()
                                       .stream()
                                       .filter(entry -> !mirrors(entry.getKey(), entry.getValue()))
                                       .map(entry -> entry.getKey() + "=" + entry.getValue())
                                       .collect(Collectors.toList());

        assertThat(mismatches).isEmpty();
    }

    private static boolean mirrors(String ruleName, int kindId) {
        var kind = RuleKind.ruleKind(kindId);

        return kind != RuleKind.UNKNOWN && kind.kindId() == kindId && kind.name().equals(constantName(ruleName));
    }

    private static String constantName(String ruleName) {
        return switch (ruleName) {
            case "_ROOT" -> "ROOT";
            case "ERROR" -> "ERROR";
            default -> ruleName.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                               .replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2")
                               .toUpperCase();
        };
    }
}
