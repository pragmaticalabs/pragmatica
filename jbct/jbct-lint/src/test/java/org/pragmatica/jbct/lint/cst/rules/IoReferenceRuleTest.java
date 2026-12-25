package org.pragmatica.jbct.lint.cst.rules;

import java.util.List;
import java.util.Set;

import org.pragmatica.jbct.config.JbctMode;
import org.pragmatica.jbct.lint.Diagnostic;
import org.pragmatica.jbct.lint.DiagnosticSeverity;
import org.pragmatica.jbct.lint.LintContext;
import org.pragmatica.jbct.parser.Java25Parser;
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
    void flat_ioReferenceInBusinessPackage_isFlaggedAtTheUse_atError() {
        var found = findings(rooted("com.acme"), in(URI_FIELD, "com.acme.orders"));

        assertEquals(1, found.size());
        assertEquals(4, found.getFirst().line());
        assertEquals(DiagnosticSeverity.ERROR, found.getFirst().severity());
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

    @Test
    void cacheKeyAnnotation_isNoIoReference_itsPackageSiblingsAre() {
        assertEquals(List.of(7), lines(rooted("com.acme"), """
            package com.acme.accounts;
            import org.pragmatica.aether.resource.aspect.Key;
            import org.pragmatica.aether.resource.aspect.TransactionContext;
            interface Accounts {
                String balance(@Key String accountId);
                String owner(@org.pragmatica.aether.resource.aspect.Key String accountId);
                TransactionContext context();
            }
            """));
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

    /// A file outside basePackage has no role, so it is judged as business code, as the retired JBCT-MIX-01 did.
    @Test
    void fileOutsideTheRoot_isJudged_andOneInAnExcludedPackageIsNot() {
        assertEquals(List.of(4), lines(rooted("com.acme"), in(URI_FIELD, "org.stray")));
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

    private static final String SLICE = """
        package com.acme.orders;
        import org.pragmatica.aether.resource.db.Sql;
        import org.pragmatica.aether.resource.db.SqlConnector;
        import org.pragmatica.aether.slice.annotation.Slice;
        @Slice
        interface Orders {
            String find(String id);
            static Orders orders(%s) {
                %s
            }
            interface Load {
                String run();
                static Load load(SqlConnector db) {
                    return () -> db.query();
                }
            }
        }
        """;

    private static List<Integer> slice(String parameter, String body) {
        return lines(rooted("com.acme"), SLICE.formatted(parameter, body));
    }

    @Test
    void sliceFactoryResourceParameter_annotated_handedToAStepFactory_isClean() {
        assertEquals(List.of(), slice("@Sql SqlConnector db", "var load = Load.load(db); return id -> load.toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_sameTypeWithoutAResourceAnnotation_isFlagged() {
        assertEquals(List.of(8), slice("SqlConnector db", "var load = Load.load(db); return id -> load.toString();"));
        assertEquals(List.of(8), slice("@Deprecated SqlConnector db", "return id -> id;"));
    }

    @Test
    void sliceFactoryResourceParameter_calledInABusinessMethod_isFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return id -> db.query(id);"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return db::query;"));
    }

    @Test
    void sliceFactoryResourceParameter_givenToAnythingButAFactory_isFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return new orders(db);"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return Load.with(db);"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "var alias = db; return id -> id;"));
    }

    @Test
    void sliceFactoryResourceParameter_qualifierTheRunDeclares_isClean_otherwiseFlagged() {
        var declared = rooted("com.acme").withResourceQualifiers(Set.of("com.acme.orders.OrdersDb"));
        var source = SLICE.formatted("@OrdersDb SqlConnector db", "var load = Load.load(db); return id -> id;");

        assertEquals(List.of(), lines(declared, source));
        assertEquals(List.of(8), lines(rooted("com.acme"), source));
    }

    /// `SLICE` with one more line of imports: the parameter is on line 9, the body on line 10.
    private static List<Integer> slice(LintContext context, String imports, String parameter, String body) {
        return lines(context,
                     SLICE.formatted(parameter, body)
                          .replace("@Slice\n", imports + "\n@Slice\n"));
    }

    private static List<Integer> slice(String imports, String parameter, String body) {
        return slice(rooted("com.acme"), imports, parameter, body);
    }

    @ParameterizedTest
    @ValueSource(strings = {"import org.pragmatica.lang.Option;", "import org.pragmatica.lang.*;"})
    void sliceFactoryResourceParameter_wrappedByALibraryFactory_isFlagged(String imported) {
        assertEquals(List.of(10),
                     slice(imported,
                           "@Sql SqlConnector db",
                           "var held = Option.option(db); return id -> held.map(c -> c.query(id)).toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_wrappedByALibraryFactoryWrittenInFull_isFlagged() {
        assertEquals(List.of(9),
                     slice("@Sql SqlConnector db",
                           "var held = org.pragmatica.lang.Option.option(db); return id -> held.toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_handedToAnInstanceMethodNamedLikeItsReceiver_isFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return holder.holder(db);"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return Load.load(1).load(db);"));
    }

    @Test
    void sliceFactoryResourceParameter_insideAnArgumentExpression_isFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "var load = Load.load(wrap(db)); return id -> id;"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "var load = Load.load(x -> db); return id -> id;"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "var load = Load.load((db)); return id -> id;"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"import com.acme.other.LoadRows;",
                            "import java.util.*;",
                            "import com.acme.other.*;"})
    void sliceFactoryResourceParameter_handedToAStepFactoryOfTheProject_isClean(String imported) {
        assertEquals(List.of(),
                     slice(imported,
                           "@Sql SqlConnector db",
                           "var rows = LoadRows.loadRows(db); return id -> rows.toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_handedToAStepFactoryWrittenInFullOrWithTypeArguments_isClean() {
        assertEquals(List.of(),
                     slice("@Sql SqlConnector db",
                           "var rows = com.acme.other.LoadRows.loadRows(db); return id -> rows.toString();"));
        assertEquals(List.of(),
                     slice("@Sql SqlConnector db", "var load = Load.<String>load(db); return id -> load.toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_handedToTheFactorysOwnOverload_isClean() {
        assertEquals(List.of(), slice("@Sql SqlConnector db", "return orders(db, 1);"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"import static com.acme.orders.LoadRows.loadRows;",
                            "import static com.acme.orders.LoadRows.*;"})
    void sliceFactoryResourceParameter_handedToAStaticallyImportedStepFactory_isClean(String imported) {
        assertEquals(List.of(),
                     slice(imported, "@Sql SqlConnector db", "var load = loadRows(db); return id -> load.toString();"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"import static org.pragmatica.lang.Option.option;",
                            "import static org.pragmatica.lang.Option.*;"})
    void sliceFactoryResourceParameter_handedToAStaticallyImportedLibraryFactory_isFlagged(String imported) {
        assertEquals(List.of(10),
                     slice(imported, "@Sql SqlConnector db", "var held = option(db); return id -> held.toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_declaredQualifierOnAnyCatalogType_callIsFlagged() {
        var declared = rooted("com.acme").withResourceQualifiers(Set.of("com.acme.orders.OrdersDb"));

        assertEquals(List.of(10),
                     slice(declared,
                           "import org.jooq.DSLContext;",
                           "@OrdersDb DSLContext dsl",
                           "return id -> dsl.fetch(id).toString();"));
    }

    @Test
    void sliceFactoryResourceParameter_callAfterGreaterThan_isFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", "return id -> String.valueOf(1 > db.count(id));"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"import com.acme.db.Databases; // @Databases.OrdersDb",
                            "import com.acme.db.*; // @Databases.OrdersDb",
                            "import com.acme.db.Databases.OrdersDb; // @OrdersDb"})
    void sliceFactoryResourceParameter_nestedQualifierOfAnotherFile_isHonoured(String importAndUse) {
        var declared = rooted("com.acme").withResourceQualifiers(Set.of("com.acme.db.Databases.OrdersDb"));
        var use = importAndUse.substring(importAndUse.indexOf("// ") + 3);

        assertEquals(List.of(),
                     slice(declared,
                           importAndUse,
                           use + " SqlConnector db",
                           "var load = Load.load(db); return id -> load.toString();"));
    }

    @Test
    void declaredIn_nestedAnnotation_keepsTheOuterType() {
        var source = """
            package com.acme.db;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            public interface Databases {
                @ResourceQualifier(type = String.class, config = "orders")
                @interface OrdersDb {}
            }
            """;
        var declared = new Java25Parser().parse(source)
                                         .map(root -> ResourceQualifiers.declaredIn(root).toList())
                                         .or(List.of());

        assertEquals(List.of("com.acme.db.Databases.OrdersDb"), declared);
    }

    @Test
    void sliceFactoryResourceParameter_nestedQualifierOfThisFile_isHonoured() {
        var declared = rooted("com.acme").withResourceQualifiers(Set.of("com.acme.orders.Orders.OrdersDb"));
        var source = SLICE.formatted("@OrdersDb SqlConnector db", "var load = Load.load(db); return id -> id;")
                          .replace("    String find(String id);\n", "    @interface OrdersDb {}\n");

        assertEquals(List.of(), lines(declared, source));
    }

    /// The run cannot tell whether an annotation declared outside it marks a resource, so it claims no error.
    @Test
    void sliceFactoryResourceParameter_qualifierDeclaredOutsideTheRun_isAWarningNamingIt() {
        var source = SLICE.formatted("@OrdersDb SqlConnector db", "var load = db.query(); return id -> db.find(id);")
                          .replace("@Slice\n", "import com.acme.shared.OrdersDb;\n@Slice\n");
        var found = findings(rooted("com.acme"), source);

        assertEquals(List.of(9), found.stream().map(Diagnostic::line).toList());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
        assertTrue(found.getFirst().message().contains("@OrdersDb declared outside this run, not checked"),
                   found.getFirst().message());
    }

    /// `java.util.*` may bind any name, so it proves nothing about where the annotation is declared.
    @Test
    void sliceFactoryResourceParameter_outsideQualifierBesideAJdkOnDemandImport_isAWarning() {
        var source = SLICE.formatted("@OrdersDb SqlConnector db", "return id -> id;")
                          .replace("@Slice\n", "import java.util.*; import org.shared.db.*;\n@Slice\n");
        var found = findings(rooted("com.acme"), source);

        assertEquals(List.of(9), found.stream().map(Diagnostic::line).toList());
        assertEquals(DiagnosticSeverity.WARNING, found.getFirst().severity());
    }

    @ParameterizedTest
    @ValueSource(strings = {"import java.beans.ConstructorProperties;~@ConstructorProperties(\"x\")", "~@java.beans.ConstructorProperties(\"x\")"})
    void sliceFactoryResourceParameter_jdkAnnotationNamedByTheFile_isAnError(String importAndUse) {
        var parts = importAndUse.split("~");
        var source = SLICE.formatted(parts[1] + " SqlConnector db", "return id -> id;")
                          .replace("@Slice\n", parts[0] + "\n@Slice\n");
        var found = findings(rooted("com.acme"), source);

        assertEquals(List.of(9), found.stream().map(Diagnostic::line).toList());
        assertEquals(DiagnosticSeverity.ERROR, found.getFirst().severity());
    }

    /// A local record, enum or interface is implicitly static: the name in it is never the factory's parameter.
    @Test
    void sliceFactoryResourceParameter_recordComponentWithTheSameName_isClean() {
        assertEquals(List.of(),
                     slice("@Sql SqlConnector db",
                           "record orders(Load db) implements Orders { public String find(String id) { return db.run(); } } return new orders(Load.load(db));"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"interface Local { static String run(Load db) { return db.run(); } }", "enum Local { ONE; String run(Load db) { return db.run(); } }"})
    void sliceFactoryResourceParameter_sameNameInALocalInterfaceOrEnum_isClean(String local) {
        assertEquals(List.of(), slice("@Sql SqlConnector db", local + " var load = Load.load(db); return id -> load.run();"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"class Local implements Orders { public String find(String id) { return db.query(id); } } return new Local();",
                            "return new Orders() { public String find(String id) { return db.query(id); } };",
                            "record Local(Load db) {} return id -> db.query(id);"})
    void sliceFactoryResourceParameter_calledWhereALocalClassOrLambdaCapturesIt_isFlagged(String body) {
        assertEquals(List.of(9), slice("@Sql SqlConnector db", body));
    }

    @Test
    void sliceFactoryResourceParameter_arrayDimensionsAfterTheName_callIsFlagged() {
        assertEquals(List.of(9), slice("@Sql SqlConnector db[]", "return id -> db[0].query(id);"));
        assertEquals(List.of(9), slice("@Sql SqlConnector db[][]", "return id -> db[0][0].query(id);"));
    }

    /// Tripwire for a documented limit: the rule reads one file and does not follow a hand-off into its target.
    @ParameterizedTest
    @ValueSource(strings = {"var held = com.acme.util.Box.box(db); return id -> held.value().query(id);", "return orders(db, held -> held.query(\"x\"));"})
    void sliceFactoryResourceParameter_givenBackByAProjectTypeOrOwnOverload_isNotFollowed(String body) {
        assertEquals(List.of(),
                     slice("@Sql SqlConnector db", body),
                     "#2527: a hand-off is now followed into its target; expect line 9 here and drop the limit from README.md, changelog.d/2527-io-rules.md");
        for (var rule : List.of("JBCT-IO-02", "JBCT-IO-03", "JBCT-IO-04")) {
            assertEquals(List.of(),
                         IoFixtures.lines(rule, rooted("com.acme"), SLICE.formatted("@Sql SqlConnector db", body)),
                         "a hidden call gives no untrue message under another rule: " + rule);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SqlConnector db", "@Deprecated SqlConnector db", "@SuppressWarnings(\"unused\") SqlConnector db"})
    void sliceFactoryResourceParameter_withNoPossibleQualifier_isAnError(String parameter) {
        var found = findings(rooted("com.acme"), SLICE.formatted(parameter, "return id -> id;"));

        assertEquals(List.of(8), found.stream().map(Diagnostic::line).toList());
        assertEquals(DiagnosticSeverity.ERROR, found.getFirst().severity());
    }

    @Test
    void useCaseFactoryResourceParameter_isNoSliceException() {
        assertEquals(List.of(6), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.Sql;
            import org.pragmatica.aether.resource.db.SqlConnector;
            import org.pragmatica.lang.UseCase;
            @UseCase interface Orders {
                static Orders orders(@Sql SqlConnector db) { return null; }
            }
            """).stream().distinct().toList());
    }

    @Test
    void pgSqlOnAPersistenceInterface_isMetadata_topLevelAndNested() {
        assertEquals(List.of(), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.PgSql;
            @PgSql
            interface OrderRows {
                String find(String id);
            }
            """));
        assertEquals(List.of(), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.PgSql;
            interface Orders {
                @PgSql
                interface OrderRows {
                    String find(String id);
                }
            }
            """));
    }

    @Test
    void pgSqlMetadata_coversTheAnnotationOnly_andInterfacesOnly() {
        assertEquals(List.of(6), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.PgSql;
            import org.pragmatica.aether.resource.db.SqlConnector;
            @PgSql
            interface OrderRows {
                SqlConnector raw();
            }
            """));
        assertEquals(List.of(3), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.PgSql;
            @PgSql
            record OrderRows(String id) {}
            """));
    }

    @Test
    void resourceQualifierOnAnAnnotationDeclaration_isMetadata() {
        assertEquals(List.of(), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.SqlConnector;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            @ResourceQualifier(type = SqlConnector.class, config = "database.orders")
            @interface OrdersDb {}
            """));
    }

    @Test
    void resourceQualifierMetadata_coversTheAnnotationOnly_andAnnotationDeclarationsOnly() {
        assertEquals(List.of(6), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.SqlConnector;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            @ResourceQualifier(type = SqlConnector.class, config = "database.orders")
            @interface OrdersDb {
                Class<?> TYPE = SqlConnector.class;
            }
            """));
        assertEquals(List.of(4), lines(rooted("com.acme"), """
            package com.acme.orders;
            import org.pragmatica.aether.resource.db.SqlConnector;
            import org.pragmatica.aether.slice.annotation.ResourceQualifier;
            @ResourceQualifier(type = SqlConnector.class, config = "database.orders")
            interface OrdersDb {}
            """));
    }
}
