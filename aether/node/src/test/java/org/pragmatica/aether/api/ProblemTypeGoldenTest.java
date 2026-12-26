// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.api;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Modifier;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.pragmatica.aether.config.cluster.ClusterConfigError;
import org.pragmatica.aether.http.security.SecurityError;
import org.pragmatica.aether.http.upload.UploadIngestError;
import org.pragmatica.aether.resource.token.JwtClaimsError;
import org.pragmatica.aether.slice.RateGuardError;
import org.pragmatica.http.HttpStatusAware;
import org.pragmatica.http.ProblemDetail;
import org.pragmatica.http.ProblemType;
import org.pragmatica.http.ProblemTypeAware;
import org.pragmatica.http.routing.ParameterError;
import org.pragmatica.http.routing.VersionSelectionError;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.utils.Causes;

import static org.assertj.core.api.Assertions.assertThat;

/// #2791 part 2 (RULING C-2791-1, condition 2): the GOLDEN table of derived problem `type` URNs for every Cause type
/// the HTTP runtimes answer, so a rename of the prefix (the GA rename) or of a type shows as a golden diff accepted on
/// purpose.
///
/// Two pins. `derivedTypes_matchTheGoldenTable` is the hand-written seed: instances through the one instance path
/// (`ProblemDetail.fromCause`), the expected URNs written out in full. The enumeration tests are the whole set: the
/// leaves of every sealed hierarchy listed in [#ROOTS] (found by reflection, recursively), plus every other concrete
/// `HttpStatusAware` cause found on the classpath, compared with the checked-in `golden/problem-type-urns.txt`
/// (`fully.qualified.Name=urn`, one line per leaf). A new, renamed or removed variant fails by name; a leaf's derived
/// URN comes from `ProblemType.derivedFor`, never from logic repeated here. A cause that is not in a sealed `Cause`
/// hierarchy is an `about:blank` row with its reason as a comment, never skipped: a derived URN there means its
/// hierarchy's root is missing from [#ROOTS]. Regenerate the rows on purpose with `-Dgolden.regenerate=true` (writes
/// `target/golden/problem-type-urns.txt`, no comments: carry the reasons over by hand).
class ProblemTypeGoldenTest {
    private static final String P = "urn:pragmatica:problem:";

    private record Row(Cause cause, String urn) {}

    private static List<Row> table() {
        return List.of(new Row(new SecurityError.MissingCredentials("m"), P + "security-error.missing-credentials"),
                       new Row(new SecurityError.InvalidCredentials("m"), P + "security-error.invalid-credentials"),
                       new Row(new SecurityError.AccessDenied("m"), P + "security-error.access-denied"),
                       new Row(new SecurityError.TokenExpired("m"), P + "security-error.token-expired"),
                       new Row(new SecurityError.TokenNotYetValid("m"), P + "security-error.token-not-yet-valid"),
                       new Row(new SecurityError.SignatureInvalid("m"), P + "security-error.signature-invalid"),
                       new Row(new SecurityError.IssuerMismatch("m"), P + "security-error.issuer-mismatch"),
                       new Row(new SecurityError.AudienceMismatch("m"), P + "security-error.audience-mismatch"),
                       new Row(new SecurityError.KeyNotFound("m"), P + "security-error.key-not-found"),
                       new Row(new SecurityError.JwksFetchFailed("m"), P + "security-error.jwks-fetch-failed"),
                       new Row(new SecurityError.InsufficientRole("m"), P + "security-error.insufficient-role"),
                       // RULING C-4031-1: a dead grant declares about:blank (ProblemTypeAware), no grant internals on the wire.
                       new Row(new SecurityError.GrantExpired("m"), "about:blank"),
                       // RULING C-4040-2: an invalid JwtClaims keeps the type of the InvalidCredentials it replaced (ProblemTypeAware).
                       new Row(JwtClaimsError.BLANK_SUBJECT, P + "security-error.invalid-credentials"),
                       new Row(JwtClaimsError.LIFETIME_OUT_OF_RANGE, P + "security-error.invalid-credentials"),
                       new Row(JwtClaimsError.reservedClaims(Set.of("exp"), Set.of("exp")), P + "security-error.invalid-credentials"),
                       new Row(new JwtClaimsError.Several(Causes.cause("m")), P + "security-error.invalid-credentials"),
                       new Row(new ParameterError.MissingParameter("id"), P + "parameter-error.missing-parameter"),
                       new Row(new ParameterError.InvalidParameter("d"), P + "parameter-error.invalid-parameter"),
                       new Row(new ParameterError.PathMismatch("a", "b"), P + "parameter-error.path-mismatch"),
                       new Row(new VersionSelectionError.UnknownVersion(3), P + "version-selection-error.unknown-version"),
                       new Row(new VersionSelectionError.MissingVersionHeader("API-Version"),
                               P + "version-selection-error.missing-version-header"),
                       new Row(new RateGuardError.LimitExceeded(1, 2, 3, 4), P + "rate-guard-error.limit-exceeded"),
                       new Row(new UploadIngestError.LimitExceeded("size", 1L), P + "upload-ingest-error.limit-exceeded"),
                       new Row(new UploadIngestError.UploadUnavailable("o"), P + "upload-ingest-error.upload-unavailable"),
                       // GUESS: an enum's constants share their enum's type, the constant is not part of the URN.
                       new Row(UploadIngestError.Malformed.NO_BOUNDARY, P + "upload-ingest-error.malformed"),
                       new Row(new ClusterConfigError.InvalidClusterName("x"), P + "cluster-config-error.invalid-cluster-name"),
                       new Row(new ClusterConfigError.InvalidCoreCount(1), P + "cluster-config-error.invalid-core-count"));
    }

    /// Ruling condition (3): untyped and unexpected causes stay `about:blank` under the derivation too.
    private static List<Cause> untyped() {
        return List.of(Causes.cause("plain"), Causes.fromThrowable(new IllegalStateException("boom")));
    }

    /// The golden: what the one derivation function answers for every row (#2791 part 2).
    @Test
    void derivedTypes_matchTheGoldenTable() {
        for (var row : table()) {
            assertThat(ProblemDetail.fromCause(row.cause(), "/x", "req").type())
                .as(row.cause().getClass().getName())
                .isEqualTo(row.urn());
        }
    }

    /// RULING C-4040-2: the type JwtClaimsError declares is what the derivation answers for the InvalidCredentials it replaced:
    /// resource-api cannot name `SecurityError`, so this test is the only thing keeping the two spellings equal.
    @Test
    void jwtClaimsError_declaresTheDerivedTypeOfInvalidCredentials() {
        assertThat(JwtClaimsError.PROBLEM_TYPE).isEqualTo(ProblemType.derivedFor(SecurityError.InvalidCredentials.class));
    }

    /// Untyped and unexpected causes stay about:blank (ruling condition 3).
    @Test
    void untypedCauses_stayAboutBlank() {
        for (var cause : untyped()) {
            assertThat(ProblemDetail.fromCause(cause, "/x", "req").type()).isEqualTo("about:blank");
        }
    }

    /// The sealed `Cause` roots the runtimes answer. Most implement `HttpStatusAware`; the second group answers its status
    /// by its own accessor or a mapper, so the classpath scan below could never find it and it is listed on purpose.
    /// A private root is named by its binary name for that reason too.
    private static final List<String> ROOTS = List.of("org.pragmatica.aether.api.ManagementServerError",
                                                      "org.pragmatica.aether.resource.token.JwtClaimsError",
                                                      "org.pragmatica.aether.config.cluster.ClusterConfigError",
                                                      "org.pragmatica.aether.deployment.schema.SchemaError",
                                                      "org.pragmatica.aether.http.security.SecurityError",
                                                      "org.pragmatica.aether.update.DeploymentError",
                                                      "org.pragmatica.aether.api.routes.SchemaRouteError",
                                                      "org.pragmatica.aether.api.routes.ScaleRouteError",
                                                      "org.pragmatica.aether.api.routes.CommunityRouteError",
                                                      "org.pragmatica.aether.node.backup.BackupGenesis$DeclareGenesisError",
                                                      "org.pragmatica.http.routing.MultipartError",
                                                      "org.pragmatica.aether.http.forward.ForwardError",
                                                      "org.pragmatica.aether.api.routes.ScheduledTaskRoutes$InjectError",
                                                      "org.pragmatica.http.routing.ParameterError",
                                                      "org.pragmatica.http.routing.VersionSelectionError",
                                                      "org.pragmatica.aether.slice.RateGuardError",
                                                      "org.pragmatica.aether.http.upload.UploadIngestError",
                                                      "org.pragmatica.aether.management.route.ManagementRouteError",
                                                      "org.pragmatica.aether.http.handler.security.RoleEnforcer$AuthorizationError",
                                                      "org.pragmatica.aether.slice.kvstore.DrainLedgerTransitions$Refusal");

    /// Causes the runtimes answer that are neither `HttpStatusAware` nor in a sealed hierarchy: named so they are rows too.
    private static final List<String> EXTRA_UNROOTED = List.of("org.pragmatica.aether.invoke.InvocationAdmission$Error");

    private static final String GOLDEN = "/golden/problem-type-urns.txt";

    /// Every leaf of every root's sealed hierarchy, every other concrete `HttpStatusAware` cause on the classpath, every
    /// extra: binary name to class.
    private static Map<String, Class<?>> enumerated() {
        var all = new TreeMap<String, Class<?>>();

        rootedLeaves().forEach(leaf -> all.put(leaf.getName(), leaf));
        unrootedCauses().forEach(cause -> all.put(cause.getName(), cause));
        return all;
    }

    private static List<Class<?>> rootedLeaves() {
        return ROOTS.stream()
                    .map(ProblemTypeGoldenTest::load)
                    .flatMap(ProblemTypeGoldenTest::leaves)
                    .toList();
    }

    /// A leaf is a class that is not sealed; an enum with constant bodies is implicitly sealed over those bodies and is a
    /// leaf all the same.
    private static Stream<Class<?>> leaves(Class<?> type) {
        return type.isSealed() && !type.isEnum()
               ? Arrays.stream(type.getPermittedSubclasses())
                       .flatMap(ProblemTypeGoldenTest::leaves)
               : Stream.of(type);
    }

    private static List<Class<?>> unrootedCauses() {
        var rooted = rootedLeaves();

        return Stream.concat(EXTRA_UNROOTED.stream()
                                           .map(ProblemTypeGoldenTest::load),
                             classpathHttpStatusAwareLeaves().stream())
                     .filter(type -> !rooted.contains(type))
                     .distinct()
                     .toList();
    }

    private static Class<?> load(String binaryName) {
        try {
            return Class.forName(binaryName, false, ProblemTypeGoldenTest.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new AssertionError("ROOTS / EXTRA_UNROOTED names a class that does not exist (renamed or moved?): " + binaryName,
                                     e);
        }
    }

    /// Every concrete, named `HttpStatusAware` class under `org/pragmatica` on the classpath, test classes excluded.
    /// A class that cannot link on this classpath (an optional dependency) cannot be answered by this runtime either.
    private static List<Class<?>> classpathHttpStatusAwareLeaves() {
        return classpathClassNames().stream()
                                    .flatMap(ProblemTypeGoldenTest::loadLinkable)
                                    .filter(HttpStatusAware.class::isAssignableFrom)
                                    .filter(type -> !type.isInterface() && !type.isAnonymousClass())
                                    .filter(type -> !Modifier.isAbstract(type.getModifiers()))
                                    .toList();
    }

    private static Stream<Class<?>> loadLinkable(String binaryName) {
        try {
            return Stream.of(Class.forName(binaryName, false, ProblemTypeGoldenTest.class.getClassLoader()));
        } catch (ClassNotFoundException | LinkageError e) {
            return Stream.empty();
        }
    }

    private static Collection<String> classpathClassNames() {
        var names = new TreeSet<String>();

        try {
            var roots = ProblemTypeGoldenTest.class.getClassLoader()
                                              .getResources("org/pragmatica");
            while (roots.hasMoreElements()) {
                names.addAll(classNamesUnder(roots.nextElement()));
            }
        } catch (IOException | URISyntaxException e) {
            throw new AssertionError("cannot scan the classpath", e);
        }
        return names;
    }

    private static List<String> classNamesUnder(URL root) throws IOException, URISyntaxException {
        return switch (root.getProtocol()) {
            case "file" -> directoryClassNames(Path.of(root.toURI()));
            case "jar" -> jarClassNames((JarURLConnection) root.openConnection());
            default -> List.of();
        };
    }

    // test-classes and test jars hold fixtures, not what the runtime answers
    private static List<String> directoryClassNames(Path orgPragmatica) throws IOException {
        var base = orgPragmatica.getParent()
                                .getParent();

        if (base.toString().contains("test-classes")) {
            return List.of();
        }
        try (var files = Files.walk(orgPragmatica)) {
            return files.map(base::relativize)
                        .map(Path::toString)
                        .filter(name -> name.endsWith(".class"))
                        .map(ProblemTypeGoldenTest::binaryName)
                        .toList();
        }
    }

    private static List<String> jarClassNames(JarURLConnection connection) throws IOException, URISyntaxException {
        if (connection.getJarFileURL().getPath().endsWith("-tests.jar")) {
            return List.of();
        }
        try (var jar = new JarFile(Path.of(connection.getJarFileURL().toURI()).toFile())) {
            return jar.stream()
                      .map(JarEntry::getName)
                      .filter(name -> name.startsWith("org/pragmatica/") && name.endsWith(".class"))
                      .map(ProblemTypeGoldenTest::binaryName)
                      .toList();
        }
    }

    private static String binaryName(String classFilePath) {
        return classFilePath.substring(0, classFilePath.length() - ".class".length())
                            .replace('/', '.');
    }

    /// The checked-in rows: binary class name to URN; `#` lines and blank lines are comments.
    private static Map<String, String> golden() {
        try (InputStream in = ProblemTypeGoldenTest.class.getResourceAsStream(GOLDEN)) {
            assertThat(in).as("the pinned table " + GOLDEN).isNotNull();
            var rows = new TreeMap<String, String>();

            new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                                                                 .filter(line -> !line.isBlank() && !line.startsWith("#"))
                                                                 .forEach(line -> rows.put(line.substring(0, line.indexOf('=')),
                                                                                           line.substring(line.indexOf('=') + 1)));
            return rows;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /// A class implementing [ProblemTypeAware] names its own type per instance, so it has no class-level derived URN: its
    /// row is `about:blank` (the instance pin in [#table()] holds its wire type), and dropping the declaration turns it red.
    private static String derived(Class<?> type) {
        return ProblemTypeAware.class.isAssignableFrom(type)
               ? ProblemType.ABOUT_BLANK
               : ProblemType.derivedFor(type.asSubclass(Cause.class));
    }

    /// (a) The enumerated leaf set equals the golden's key set: a new variant, a rename or a removal fails naming the class.
    @Test
    void enumeratedLeaves_areExactlyTheGoldenRows() {
        var leaves = enumerated().keySet();
        var rows = golden().keySet();
        var unpinned = new TreeSet<>(leaves);
        var stale = new TreeSet<>(rows);

        unpinned.removeAll(rows);
        stale.removeAll(leaves);
        assertThat(unpinned).as("Cause variants with no row in " + GOLDEN + " (add `name=urn`, the URN is what ProblemType.derivedFor answers)")
                            .isEmpty();
        assertThat(stale).as("rows in " + GOLDEN + " naming a class that is gone or renamed")
                         .isEmpty();
    }

    /// (b) Each leaf's derived URN equals its golden value.
    @Test
    void derivedUrns_matchTheGoldenRows() {
        var rows = golden();

        enumerated().forEach((name, type) -> assertThat(derived(type)).as(name)
                                                                      .isEqualTo(rows.get(name)));
    }

    /// (c) Completeness of [#ROOTS]: a cause outside every listed root derives no URN. A URN here means the cause sits in a
    /// sealed `Cause` hierarchy whose root is not listed, so only the leaves seen through the listed roots are pinned.
    @Test
    void unrootedCauses_deriveNoType() {
        var unlisted = new TreeMap<String, String>();

        unrootedCauses().stream()
                        .filter(type -> !ProblemType.ABOUT_BLANK.equals(derived(type)))
                        .forEach(type -> unlisted.put(type.getName(), derived(type)));
        assertThat(unlisted).as("causes outside ROOTS that derive a URN: add their sealed root to ROOTS")
                            .isEmpty();
    }

    /// Writes the rows the derivation answers today, for a deliberate update of the pinned file.
    @Test
    @EnabledIfSystemProperty(named = "golden.regenerate", matches = "true")
    void regenerate() throws IOException {
        var out = Path.of("target", "golden", "problem-type-urns.txt");
        var rows = new TreeMap<String, String>();

        enumerated().forEach((name, type) -> rows.put(name, derived(type)));
        Files.createDirectories(out.getParent());
        Files.write(out, rows.entrySet().stream().map(row -> row.getKey() + "=" + row.getValue()).toList());
    }
}
