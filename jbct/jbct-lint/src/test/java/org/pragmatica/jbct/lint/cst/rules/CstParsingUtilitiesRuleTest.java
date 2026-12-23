package org.pragmatica.jbct.lint.cst.rules;

import java.nio.file.Path;
import java.util.List;

import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.lint.cst.CstLinter;
import org.pragmatica.jbct.shared.SourceFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/// JBCT-UTIL-01 looks for the fixed text of its patterns before it runs the combined regex (#4336). The call openings below
/// cover every pattern, and for the patterns with optional whitespace also a space and a line break before the parenthesis:
/// a text test that is too strict loses at least one of them.
class CstParsingUtilitiesRuleTest {
    private static final String RULE_ID = "JBCT-UTIL-01";

    @ParameterizedTest
    @ValueSource(strings = {"Integer.parseInt(",
                            "Integer.parseUnsignedInt(",
                            "Long.parseLong(",
                            "Long.parseUnsignedLong(",
                            "Short.parseShort(",
                            "Byte.parseByte(",
                            "Float.parseFloat(",
                            "Double.parseDouble(",
                            "new BigInteger(",
                            "new BigInteger (",
                            "new BigInteger \n\t  (",
                            "new BigDecimal(",
                            "new BigDecimal (",
                            "new BigDecimal \n\t  (",
                            "Enum.valueOf(",
                            "Pattern.compile(",
                            "Base64.getDecoder().decode(",
                            "Base64.getUrlDecoder().decode(",
                            "Base64.getMimeDecoder().decode(",
                            "LocalDate.parse(",
                            "LocalTime.parse(",
                            "LocalDateTime.parse(",
                            "ZonedDateTime.parse(",
                            "OffsetDateTime.parse(",
                            "OffsetTime.parse(",
                            "Instant.parse(",
                            "Duration.parse(",
                            "Period.parse(",
                            "new URL(",
                            "new URL (",
                            "new URL \n\t  (",
                            "URI.create(",
                            "new URI(",
                            "new URI (",
                            "new URI \n\t  (",
                            "UUID.fromString(",
                            "InetAddress.getByName(",
                            "Currency.getInstance(",
                            "Locale.forLanguageTag(",
                            "Charset.forName(",
                            "ZoneId.of(",
                            "ZoneId.of (",
                            "ZoneId.of \n\t  (",
                            "ZoneOffset.of(",
                            "ZoneOffset.of (",
                            "ZoneOffset.of \n\t  ("})
    void parsingUtilities_fires_forEveryPatternAndItsWhitespaceForms(String opening) {
        assertEquals(1, findings("return " + opening + "raw);"));
    }

    @Test
    void parsingUtilities_fires_whenACommentStandsBetweenTheMatchAndItsArgument() {
        assertEquals(1, findings("return Integer.parseInt /* radix 10 */ (raw);"));
        assertEquals(1, findings("return new URL\n( // checked\n raw);"));
    }

    @Test
    void parsingUtilities_isSilent_whereTheRegexHasNoMatch() {
        assertEquals(0, findings("return Integer.valueOf(raw);"));
        assertEquals(0, findings("return new URLClassLoader(raw);"));
        assertEquals(0, findings("return new URL /* gap */ (raw);"));
    }

    @Test
    void parsingUtilities_reportsAtMostThreePerMethod() {
        assertEquals(3, findings("Integer.parseInt(raw); Long.parseLong(raw); new URI (raw); return UUID.fromString(raw);"));
    }

    private static long findings(String body) {
        var source = "package org.example;\nclass Foo {\n    Object run(String raw) {\n        " + body + "\n    }\n}\n";

        return CstLinter.cstLinter(LintContext.defaultContext())
                        .lint(SourceFile.sourceFile(Path.of("Test.java"), source))
                        .onFailure(cause -> fail("Parse failed: " + cause.message()))
                        .or(List.of())
                        .stream()
                        .map(Diagnostic::ruleId)
                        .filter(RULE_ID::equals)
                        .count();
    }
}
