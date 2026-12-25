package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.lang.Option;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// JBCT-IO-01 (#2527): business code does not reference an I/O package. Positive and negative fixture at the three book
/// stages: a flat project, a composing use case with a step interface (its static factory is I/O code), and subsystems
/// with `io` packages of their own; then the catalog, and the inputs that break a role reading (an `io` first segment,
/// a role segment above the root, a nested-type import).
class IoReferenceRuleTest {
    private static final String RULE_ID = "JBCT-IO-01";
    private static final String URI_FIELD = """
        package %s;
        import java.net.URI;
        class Endpoint {
            URI uri;
        }
        """;

    private static LintContext rooted(String root, String... excludes) {
        return IoFixtures.rooted(root, excludes);
    }

    private static List<Diagnostic> findings(LintContext context, String source) {
        return IoFixtures.findings(RULE_ID, context, source);
    }

    private static List<Integer> lines(LintContext context, String source) {
        return IoFixtures.lines(RULE_ID, context, source);
    }

    private static String in(String template, String packageName) {
        return template.formatted(packageName);
    }

    @Test
    void flat_ioReferenceInBusinessPackage_isFlaggedAtTheUse_atWarning() {
        var found = findings(rooted("com.acme"), in(URI_FIELD, "com.acme.orders"));

        assertEquals(1, found.size());
        assertEquals(4, found.getFirst().line());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
        assertTrue(found.getFirst().message().contains("java.net"), found.getFirst().message());
    }

    @Test
    void flat_sameReference_inAnIoPackage_isClean() {
        assertTrue(findings(rooted("com.acme"), in(URI_FIELD, "com.acme.io")).isEmpty());
    }

    @Test
    void flat_sharedPackage_isNoIoPackage() {
        assertEquals(List.of(4), lines(rooted("com.acme"), in(URI_FIELD, "com.acme.shared")));
    }

    @Test
    void importWithNoUse_isClean() {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.orders;
            import java.net.URI;
            class Orders {
            }
            """).isEmpty());
    }

    private static final String COMPOSING = """
        package com.acme.checkout;
        import org.jooq.DSLContext;
        import org.pragmatica.lang.UseCase;
        %sinterface Checkout {
            String execute(String request);
            default String other() {
                DSLContext dsl = null;
                return "x";
            }
            interface LoadOrder {
                String load(String id);
                static LoadOrder loadOrder(DSLContext dsl) {
                    return id -> id;
                }
            }
        }
        """;

    /// The framework handle in the step factory of an anchored use case is I/O code; the same handle in a sibling
    /// method of the use case is not.
    @Test
    void composing_handleInNestedStepFactory_isClean_theSameHandleInAnotherMethod_isFlagged() {
        assertEquals(List.of(8), lines(rooted("com.acme"), COMPOSING.formatted("@UseCase\n")));
    }

    @Test
    void composing_stepFactoryOfAnUnanchoredType_isNotIoCode() {
        assertEquals(List.of(7, 12), lines(rooted("com.acme"), COMPOSING.formatted("")));
    }

    @Test
    void composing_stepFactoryNotNestedInAnAnchoredType_isFlagged() {
        assertEquals(List.of(5), lines(rooted("com.acme"), """
            package com.acme.checkout;
            import org.jooq.DSLContext;
            import org.pragmatica.lang.UseCase;
            interface LoadOrder {
                String load(DSLContext dsl);
                static LoadOrder loadOrder() {
                    return id -> id;
                }
            }
            @UseCase
            interface Checkout {
                String execute(String request);
            }
            """));
    }

    /// The first rung: a jOOQ factory in a step interface nested in the use case is clean, the same reference in the use
    /// case's `execute` body is flagged.
    @Test
    void firstRung_sameReference_inTheExecuteBody_isFlagged_inTheStepFactory_isClean() {
        assertEquals(List.of(7), lines(rooted("com.acme"), """
            package com.acme.checkout;
            import org.jooq.DSLContext;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Checkout {
                default String execute(String request) {
                    DSLContext dsl = null;
                    return request;
                }
                interface LoadOrder {
                    String load(String id);
                    static LoadOrder jooq() {
                        DSLContext dsl = null;
                        return id -> id;
                    }
                }
            }
            """));
    }

    @Test
    void stepFactorySignatureOverSeveralLines_isIoCode() {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.checkout;
            import org.jooq.DSLContext;
            import org.pragmatica.lang.UseCase;
            @UseCase
            interface Checkout {
                String execute(String request);
                interface LoadOrder {
                    String load(String id);
                    static LoadOrder loadOrder(
                        DSLContext dsl) {
                        return id -> id;
                    }
                }
            }
            """).isEmpty());
    }

    @Test
    void stepFactoryOfAShapeRecognisedUseCase_isIoCode() {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.checkout;
            import org.jooq.DSLContext;
            interface Checkout {
                String execute(Request request);
                record Request(String id) {}
                interface LoadOrder {
                    String load(String id);
                    static LoadOrder loadOrder(DSLContext dsl) {
                        return id -> id;
                    }
                }
            }
            """).isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"com.acme.billing.io", "com.acme.billing.invoice.io", "com.acme.billing.io.http"})
    void subsystems_ioPackages_areClean(String packageName) {
        assertTrue(findings(rooted("com.acme"), in(URI_FIELD, packageName)).isEmpty());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"com.acme.billing", "com.acme.billing.invoice", "com.acme.billing.shared"})
    void subsystems_businessPackages_areFlagged(String packageName) {
        assertEquals(List.of(4), lines(rooted("com.acme"), in(URI_FIELD, packageName)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"org.pragmatica.aether.resource.db", "java.io", "java.sql", "javax.net.ssl", "java.nio.file", "org.springframework.web",
        "com.fasterxml.jackson.databind"})
    void catalog_packages_areFlagged(String packageName) {
        assertEquals(List.of(4), lines(rooted("com.acme"), """
            package com.acme.orders;
            import %s.Thing;
            class Orders {
                Thing thing;
            }
            """.formatted(packageName)));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"java.nio.charset", "java.util.concurrent", "org.pragmatica.lang.io", "java.util", "java.ioextra"})
    void outsideTheCatalog_packages_areClean(String packageName) {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.orders;
            import %s.Thing;
            class Orders {
                Thing thing;
            }
            """.formatted(packageName)).isEmpty());
    }

    @Test
    void fullyQualifiedReference_isFlagged_atTheUse() {
        assertEquals(List.of(3), lines(rooted("com.acme"), """
            package com.acme.orders;
            class Orders {
                java.net.URI uri;
            }
            """));
    }

    @Test
    void staticCallQualifier_isFlagged() {
        assertEquals(List.of(5), lines(rooted("com.acme"), """
            package com.acme.orders;
            import java.nio.file.Files;
            class Orders {
                String read(String path) {
                    return Files.readString(null);
                }
            }
            """));
    }

    @Test
    void wildcardImport_isFlagged_atTheImportLine() {
        assertEquals(List.of(2), lines(rooted("com.acme"), """
            package com.acme.orders;
            import java.net.*;
            class Orders {
            }
            """));
    }

    @Test
    void wildcardImport_isSilencedByTheSuppressionOfEveryTopLevelType() {
        var suppressed = """
            package com.acme.orders;
            import java.io.*;
            @SuppressWarnings("JBCT-IO-01")
            class Report {}
            """;

        assertTrue(findings(rooted("com.acme"), suppressed).isEmpty());
        assertEquals(List.of(2), lines(rooted("com.acme"), suppressed + "class Other {}\n"));
        assertEquals(List.of(2), lines(rooted("com.acme"), suppressed.replace("JBCT-IO-01", "JBCT-IO-02")));
    }

    @Test
    void wildcardImport_ofAnotherPackage_isClean() {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.orders;
            import java.util.*;
            class Orders {
                List<String> names;
            }
            """).isEmpty());
    }

    @Test
    void nestedTypeImport_isJudgedByItsPackage() {
        assertEquals(List.of(4), lines(rooted("com.acme"), """
            package com.acme.orders;
            import java.net.http.HttpClient.Builder;
            class Orders {
                Builder builder;
            }
            """));
    }

    @Test
    void ioFirstSegment_isNoRole_butAnIoSegmentBelowTheRootIs() {
        assertEquals(List.of(4), lines(rooted("io.acme.app"), in(URI_FIELD, "io.acme.app.orders")));
        assertTrue(findings(rooted("io.acme.app"), in(URI_FIELD, "io.acme.app.io")).isEmpty());
    }

    /// Roles are the ones of the package tree: every segment after the first counts, also one inside basePackage.
    @Test
    void roleSegments_areAllAfterTheFirst_alsoThoseOfTheRoot() {
        assertEquals(List.of(4), lines(rooted("io.acme"), in(URI_FIELD, "io.acme.orders")));
        assertTrue(findings(rooted("org.acme.io.app"), in(URI_FIELD, "org.acme.io.app.orders")).isEmpty());
    }

    @Test
    void fileOutsideTheRootOrInAnExcludedPackage_isNotJudged() {
        assertTrue(findings(rooted("com.acme"), in(URI_FIELD, "org.stray")).isEmpty());
        assertTrue(findings(rooted("com.acme", "com.acme.legacy"), in(URI_FIELD, "com.acme.legacy")).isEmpty());
    }

    /// No tree is a test root, a root without `basePackage` or a refused root: nothing is judged there.
    @Test
    void rootWithoutATree_isNotJudged() {
        assertTrue(findings(LintContext.defaultContext(), in(URI_FIELD, "com.acme.orders")).isEmpty());
    }

    @Test
    void suppressedType_isNotFlagged() {
        assertTrue(findings(rooted("com.acme"), """
            package com.acme.orders;
            import java.net.URI;
            @SuppressWarnings("JBCT-IO-01")
            class Orders {
                URI uri;
            }
            """).isEmpty());
    }

    @Test
    void infrastructureMode_isNotJudged() {
        assertTrue(findings(rooted("com.acme").withProject(JbctMode.INFRASTRUCTURE, Option.none()),
                            in(URI_FIELD, "com.acme.orders")).isEmpty());
    }
}
