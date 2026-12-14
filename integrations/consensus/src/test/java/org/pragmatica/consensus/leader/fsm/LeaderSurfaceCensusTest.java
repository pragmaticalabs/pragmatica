/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.io.IOException;
import java.lang.reflect.AccessibleObject;
import java.lang.reflect.Member;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 L4a surface census: the three rows the new leader surface adds beside the authority census.
///
/// - the context declares no public static field (the defaults live in [LeaderElectionDefaults]);
/// - the new public types ([LeaderView], [LeaderInbound], [LeaderWiring], [LeaderRuntime]) never name the context in a
///   public or protected member, and hold it in private fields only;
/// - the events a caller outside the package may name are exactly the five that stay public.
///
/// Each row has a control: the same checker runs over a planted type and must report it.
///
/// #3846 L5 (S1, B1, B2): the invariant "the leader FSM package's public surface is exactly the allow-list" is enforced by
/// the census program [LeaderSurfaceCensus] (copied verbatim from `s56/census-r6.2`, md5 29f9e11caaf4588df1a17113ed11823c)
/// in mode `fi` over `target/classes/org/pragmatica/consensus/leader/fsm/`. The program ends in `System.exit`, so the test
/// runs it in a child JVM on the test classpath and reads its output. The fixtures in the `surfacefixture` package are a
/// second search space (`target/test-classes`): each positive control must be hit at its named member and each negative
/// control must not be hit, which proves the census can see every kind of exposure it is asked to forbid.
class LeaderSurfaceCensusTest {
    private static final String FSM_PACKAGE = "org.pragmatica.consensus.leader.fsm";
    private static final String FIXTURE_PACKAGE = FSM_PACKAGE + ".surfacefixture";
    private static final String ALLOW_LIST = "LeaderElectionDefaults,LeaderElectionEvents,LeaderElectionFsm,LeaderInbound,"
                                             + "LeaderRuntime,LeaderView,LeaderWiring";

    /// Fixture class to the position prefix its hit must carry. At least one hit at the named member is required: P5, P6
    /// and P7 legitimately hit at two positions each.
    private static final Map<String, String> POSITIVE = Map.ofEntries(Map.entry("P1Leak", "P1Leak#leak()"),
                                                                      Map.entry("P2Nested", "P2Nested#inbound()"),
                                                                      Map.entry("P3Any", "P3Any#any()"),
                                                                      Map.entry("P4Wild", "P4Wild#wild()"),
                                                                      Map.entry("P5Observe", "P5Observe#observe("),
                                                                      Map.entry("P6Holder", "P6Holder#holder()"),
                                                                      Map.entry("P7Record", "P7Record.ctx"),
                                                                      Map.entry("P8ProtField", "P8ProtField.last field"),
                                                                      Map.entry("P9ProtCtor", "P9ProtCtor#<init>"),
                                                                      Map.entry("P10Raw", "P10Raw#raw() return"),
                                                                      Map.entry("P11ProtMethod", "P11ProtMethod#last() return"),
                                                                      Map.entry("P12NotFinal", "P12NotFinal (class)"));

    private static final List<String> NEGATIVE = List.of("N1Leader", "N2Voters", "N3Ping", "N4Maybe");

    private static final CensusRun FIXTURES = census(codeRootOf(LeaderSurfaceCensusTest.class), FIXTURE_PACKAGE, "");

    private static final Set<Class<?>> NEW_PUBLIC_TYPES = Set.of(LeaderView.class,
                                                                 LeaderInbound.class,
                                                                 LeaderWiring.class,
                                                                 LeaderRuntime.class);

    private static final Set<String> PUBLIC_EVENTS = Set.of("LeaderCommitted",
                                                            "PassiveDirectory",
                                                            "VoterReadmitted",
                                                            "ConsensusReady",
                                                            "PeerRemovedFromView");

    /// Row 1 (ruling 1): no `public static` field on the context.
    @Test
    void context_declaresNoPublicStaticField() {
        assertThat(publicStaticFields(LeaderElectionContext.class)).as("public static fields of LeaderElectionContext")
                                                                   .isEmpty();
    }

    /// Row 1 control: the checker reports a planted public static field.
    @Test
    void context_publicStaticFieldChecker_reportsAPlantedField() {
        assertThat(publicStaticFields(PlantedPublicStatic.class)).containsExactly("LIMIT");
    }

    /// Row 2 (S4, S5): the new public types never expose the context.
    @Test
    void newPublicTypes_neverExposeTheContext() {
        var leaks = new TreeSet<String>();

        NEW_PUBLIC_TYPES.forEach(type -> leaks.addAll(contextLeaks(type)));
        assertThat(leaks).as("members of the new public types that name LeaderElectionContext outside private")
                         .isEmpty();
    }

    /// Row 2 control: the checker reports a planted public method that returns the context and a planted non-private field.
    @Test
    void newPublicTypes_leakChecker_reportsPlantedLeaks() {
        assertThat(contextLeaks(PlantedLeak.class)).containsExactlyInAnyOrder("PlantedLeak.leaked (field)",
                                                                              "PlantedLeak.context() (return)",
                                                                              "PlantedLeak.accept(1) (parameter)");
    }

    /// Row 3 (S8): the public events are exactly the five that callers outside the package name.
    @Test
    void events_publicSet_isExactlyTheFiveCallersNeed() {
        var publicNames = new TreeSet<String>();

        for (var type : LeaderElectionEvents.class.getDeclaredClasses()) {
            if (Modifier.isPublic(type.getModifiers())) {
                publicNames.add(type.getSimpleName());
            }
        }

        assertThat(publicNames).as("public event records")
                               .containsExactlyInAnyOrderElementsOf(PUBLIC_EVENTS);
    }

    /// B1: every public member of the leader FSM package is inside the allow-list (the seven names) and reaches no hidden type.
    @Test
    void fsmPackage_publicSurface_isExactlyTheAllowList() {
        var run = census(codeRootOf(LeaderWiring.class), FSM_PACKAGE, ALLOW_LIST);

        assertThat(run.hits()).as("public members outside the allow-list, or reaching a non-public type")
                              .isEmpty();
        assertThat(run.lines()).as("census output").contains("allow-list equal: true", "CENSUS GREEN");
        assertThat(run.exit()).as("census exit code").isZero();
    }

    /// B2: the fixture space was really scanned: every fixture is a public top-level type of it, so a negative control with
    /// zero hits is a verdict, not an absent class.
    @Test
    void fixtureSpace_listsEveryFixture() {
        var listed = FIXTURES.lines().stream().filter(line -> line.startsWith("public top-level types")).findFirst().orElse("");

        POSITIVE.keySet().forEach(name -> assertThat(listed).as("fixture " + name).contains(name));
        NEGATIVE.forEach(name -> assertThat(listed).as("fixture " + name).contains(name));
    }

    /// B2: a positive control is hit at its named member.
    @ParameterizedTest
    @MethodSource("positiveFixtures")
    void positiveFixture_isHitAtItsNamedMember(String fixture, String member) {
        assertThat(FIXTURES.hits()).as("hits of the fixture space at " + member)
                                   .anyMatch(hit -> hit.startsWith(member));
    }

    /// B2: a negative control is not hit at all.
    @ParameterizedTest
    @MethodSource("negativeFixtures")
    void negativeFixture_isNotHit(String fixture) {
        assertThat(FIXTURES.hits()).as("hits of the fixture space at " + fixture)
                                   .noneMatch(hit -> hit.startsWith(fixture));
    }

    static Stream<Arguments> positiveFixtures() {
        return POSITIVE.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    static Stream<String> negativeFixtures() {
        return NEGATIVE.stream();
    }

    /// What the census program printed: its exit code, every line, and the positions of its `HIT` lines.
    private record CensusRun(int exit, List<String> lines) {
        List<String> hits() {
            return lines.stream().filter(line -> line.startsWith("HIT ")).map(line -> line.substring(4)).toList();
        }
    }

    /// The directory a class was loaded from (`target/classes` or `target/test-classes`).
    private static Path codeRootOf(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
        } catch (URISyntaxException e) {
            throw new AssertionError("no code location for " + type, e);
        }
    }

    /// Runs the census program in mode `fi` in a child JVM over `root`'s `pkg`; an empty `allow` omits the allow-list.
    private static CensusRun census(Path root, String pkg, String allow) {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var command = new ArrayList<>(List.of(java, "-XX:+UseCompactObjectHeaders", "-cp", System.getProperty("java.class.path"),
                                              FSM_PACKAGE + ".LeaderSurfaceCensus", "fi", root.toString(), pkg));

        if (!allow.isEmpty()) {
            command.add(allow);
        }

        try {
            var process = new ProcessBuilder(command).redirectErrorStream(true).start();
            var output = new String(process.getInputStream().readAllBytes());

            if (!process.waitFor(120, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("census did not finish in 120 s: " + output);
            }
            return new CensusRun(process.exitValue(), output.lines().toList());
        } catch (IOException | InterruptedException e) {
            throw new AssertionError("census could not run", e);
        }
    }

    private static List<String> publicStaticFields(Class<?> type) {
        var names = new ArrayList<String>();

        for (var field : type.getDeclaredFields()) {
            if (Modifier.isPublic(field.getModifiers()) && Modifier.isStatic(field.getModifiers())) {
                names.add(field.getName());
            }
        }

        return names;
    }

    private static List<String> contextLeaks(Class<?> type) {
        var leaks = new ArrayList<String>();
        var name = type.getSimpleName();

        for (var field : type.getDeclaredFields()) {
            if (!Modifier.isPrivate(field.getModifiers()) && mentionsContext(field.getGenericType())) {
                leaks.add(name + "." + field.getName() + " (field)");
            }
        }

        for (var method : type.getDeclaredMethods()) {
            if (exposed(method)) {
                addMethodLeaks(leaks, name, method.getName(), method.getGenericReturnType(), method.getGenericParameterTypes());
            }
        }

        for (var constructor : type.getDeclaredConstructors()) {
            if (exposed(constructor)) {
                addMethodLeaks(leaks, name, "<init>", Void.TYPE, constructor.getGenericParameterTypes());
            }
        }

        return leaks;
    }

    private static void addMethodLeaks(List<String> leaks, String owner, String member, Type returned, Type[] parameters) {
        if (mentionsContext(returned)) {
            leaks.add(owner + "." + member + "() (return)");
        }

        for (var i = 0; i < parameters.length; i++) {
            if (mentionsContext(parameters[i])) {
                leaks.add(owner + "." + member + "(" + (i + 1) + ") (parameter)");
            }
        }
    }

    /// Public or protected: the members a caller outside the package can reach. A package-private factory takes the context
    /// by design (only the package builds a view, a wiring or an inbound).
    private static boolean exposed(AccessibleObject object) {
        var modifiers = ((Member) object).getModifiers();

        return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers);
    }

    private static boolean mentionsContext(Type type) {
        if (type instanceof Class<?> cls) {
            return cls == LeaderElectionContext.class;
        }

        if (type instanceof ParameterizedType parameterized) {
            return mentionsContext(parameterized.getRawType()) || anyMentions(parameterized.getActualTypeArguments());
        }

        return false;
    }

    private static boolean anyMentions(Type[] types) {
        for (var type : types) {
            if (mentionsContext(type)) {
                return true;
            }
        }

        return false;
    }

    static final class PlantedPublicStatic {
        public static final int LIMIT = 4;
    }

    static final class PlantedLeak {
        final LeaderElectionContext leaked = null;

        public LeaderElectionContext context() {
            return leaked;
        }

        public void accept(LeaderElectionContext context) {}
    }
}
