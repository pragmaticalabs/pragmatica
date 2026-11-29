/*
 *  Copyright (c) 2020-2025 Sergiy Yevtushenko.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 */
package org.pragmatica.consensus.leader.fsm;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.pragmatica.consensus.leader.fsm.censusfixture.CensusFixture;
import org.pragmatica.lang.utils.OwnerLifetime;
import org.pragmatica.statemachine.Fsm;
import org.pragmatica.statemachine.TransitionRequest;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// #3846 authority census (memo r3 section 2.1 item 3; rulings R1-R2). Reflective, and the authority set is COMPUTED
/// ([AuthorityCensus]), never listed: it enumerates every class compiled from `integrations/consensus/src/main/java` under
/// `org.pragmatica.consensus.leader` and `.leader.fsm`, from the compiled-classes directory.
///
/// CEN-1 (a field whose generic type mentions the authority set), CEN-2 (a non-private method returning it without taking
/// it) and CEN-3 (three visibility clauses) must report nothing: the ratchet that counted down to this (#3846 lanes A to F)
/// is gone, [#census_isEmpty] asserts the empty set.
///
/// CEN-3 keys carry the member's modifiers, so a clause whose member changes shape without leaving the set (a `final`
/// added to `dispatchConfined`) is a changed key: red, with a mutant per clause (E08 `dispatchConfined`,
/// E09 `dispatchSelf` (deleted by lane St; the clause keeps the name from returning), E10 `leaderPreVote`).
///
/// #3846 L4b deleted three families of members, and their rows went with them (each cited at its place in the base
/// 4fc314f5f3): `LeaderElectionFsm.FsmWithContext` and its `inbound`/`inbound()` rows (LeaderElectionFsm.java:37),
/// `LeaderElectionFsm.Machine` with `context`, `fsm`, `inbound` and their accessors, and the builder `machine()`
/// (LeaderElectionFsm.java:40 and :304), and CEN-3 clause E07, `LeaderElectionContext.claimInbound` (LeaderElectionContext.java:1245,
/// with the nested `Inbound` at :1192). The grant is the top-level `LeaderInbound`, handed out by `LeaderInbound.leaderInbound`
/// to the one builder of the context.
class LeaderAuthorityCensusTest {
    private static final String LEADER_PACKAGE = "org/pragmatica/consensus/leader";
    private static final String FIXTURE_PACKAGE = "org/pragmatica/consensus/leader/fsm/censusfixture";

    private static final Set<Class<?>> ROOTS = Set.of(LeaderElectionContext.EpisodeHandle.class,
                                                      OwnerLifetime.class,
                                                      TransitionRequest.class,
                                                      Fsm.class,
                                                      LeaderInbound.class,
                                                      SerialExecutor.class);

    /// The roots of the fixture control: the leader roots plus the fixture's own stand-in for `EpisodeHandle`.
    private static final Set<Class<?>> FIXTURE_ROOTS = Stream.<Class<?>>concat(ROOTS.stream(), Stream.<Class<?>>of(CensusFixture.FixtureHandle.class))
                                                              .collect(Collectors.toUnmodifiableSet());

    /// The types and members #3846 A14 deletes, by declared name.
    private static final Set<String> IDENTITY_TYPES = Set.of("EpisodeIdentity", "NodeLifetime", "Never", "Entry");
    private static final Set<String> IDENTITY_MEMBERS = Set.of("dispatchIfLive", "refusedDispatches", "refusedDispatchesForTest", "NODE_LIFETIME", "NEVER", "identity");

    /// The ONE allow-list, shared by CEN-1 and CEN-2. A field or method key here is not reported.
    private static final Set<String> ALLOWED = Set.of(// private slots of the implementation
                                                      "LeaderElectionContext.fsm",
                                                      "LeaderElectionContext.serial",
                                                      "LeaderElectionContext.nodeLifetime",
                                                      // #3846 L2: the handle's origin, a private final field set once by the private constructor
                                                      // (the node lifetime or the entry's lifetime, or none): a handle never changes it, and it is
                                                      // not a grant: the Fsm start check only compares it with the current lifetime.
                                                      "LeaderElectionContext.EpisodeHandle.origin",
                                                      // #3846 L2: the one already-ended lifetime a missing identity's handle carries: a private
                                                      // static final built once by `endedLifetime()`; it is an ended lifetime, so it runs nothing.
                                                      "LeaderElectionContext.ENDED",
                                                      // #3846 A13: the Led entry's handle the pre-vote's episode keeps for its two timers and its
                                                      // verdict: a final field of the private Episode, set once by `suspect` from the handler's own
                                                      // handle, never handed on. It is the receiver of `schedule` and `dispatch`, both fenced by the entry.
                                                      "LeaderPreVote.Episode.led",
                                                      // #3846 A13: the pre-vote's one live episode (an `Option<Episode>`, guarded by the pre-vote's
                                                      // lock): it reaches `Episode.led` only to hand it to `schedule` and `dispatch`; never returned.
                                                      "LeaderPreVote.episode",
                                                      // holds source 4, the one grant
                                                      "LeaderManager.FsmBackedLeaderManager.inbound",
                                                      // #3846 L4b: the grant's route from the builder to its one caller, replacing the deleted
                                                      // `FsmWithContext.inbound` rows: the factory `LeaderInbound.leaderInbound` (package-private,
                                                      // called by the builder of the context), the wiring that carries it until `start()`, the
                                                      // `LeaderRuntime` that hands it to the builder's caller, and the manager's held wiring (it
                                                      // keeps the wiring, not the context, until its first runtime use).
                                                      "LeaderInbound.leaderInbound()",
                                                      "LeaderWiring.inbound",
                                                      "LeaderWiring.start()",
                                                      "LeaderRuntime.inbound",
                                                      "LeaderRuntime.inbound()",
                                                      "LeaderManager.FsmBackedLeaderManager.wiring",
                                                      // builders of a NEW machine and a NEW executor
                                                      "LeaderElectionFsm.leaderElectionFsm()",
                                                      "SerialExecutor.serialExecutor()");

    /// Members that are allowed AND do not propagate: holding `ctx` is not holding the grant.
    /// `serial` is package-private since #3846 L4a so that the top-level `LeaderInbound` (same package) reads it
    /// (`serial.isConfined()` gates the task-only members): that makes the context no authority carrier, because the
    /// context itself is package-private (#3846 L4b) and its members are not reachable from outside the package.
    private static final Set<String> NO_PROPAGATE = Set.of("LeaderElectionContext.serial");

    /// The end state of the ratchet (#3846 lane F): no authority violation remains, so any new one is red.
    @Test
    void census_isEmpty() throws Exception {
        assertThat(headViolations()).as("authority violations remaining")
                                    .isEmpty();
    }

    /// The allow-list is exactly what the census needs: run with an EMPTY allow-list the scan reports one key per member the
    /// list names. A row naming a member that does not exist, or one the census no longer reports, is a stale grant-route
    /// row that `census_isEmpty` cannot see (an allow-list is only ever subtracted), so a caller that is gone would keep an
    /// allowance nobody can see.
    @Test
    void allowList_namesExactlyTheMembersTheCensusWouldReport() throws Exception {
        var unallowed = AuthorityCensus.scan(classesDirOf(LeaderElectionContext.class), LEADER_PACKAGE, ROOTS, Set.of(), NO_PROPAGATE)
                                       .violations()
                                       .stream()
                                       .map(key -> key.substring(key.indexOf(' ') + 1))
                                       .collect(Collectors.toSet());

        assertThat(ALLOWED).as("allow-list rows against the members the census reports without it")
                           .containsExactlyInAnyOrderElementsOf(unallowed);
    }

    /// The authority set is computed: by assignability the memo names `EpisodeHandle` and `LeaderInbound` (`Suspicion` was deleted
    /// by A13, `Entry`, `NodeLifetime` and `Never` by A14), and `Fsm.Entered` is in it through its `lifetime` component. A
    /// census that lists names would not need this.
    @Test
    void authoritySet_isComputed_andContainsTheTypesTheMemoNames() throws Exception {
        var authority = leaderReport().authority();

        assertThat(authority).as("assignable to a root, not named")
                             .contains("LeaderElectionContext.EpisodeHandle",
                                       "LeaderInbound");
        assertThat(authority).as("through the public `lifetime` component of another package")
                             .contains("Fsm.Entered");
    }

    /// #3846 A14: the episode identity layer is deleted. The Fsm's start check (`Fsm#isCurrent`: the step's origin is the
    /// current entry's lifetime and has not ended) is the one liveness check of a handle's dispatch, so a second check
    /// beside it (`EpisodeIdentity` and its permits, `dispatchIfLive`, the refusal counter) is a second authority. The row
    /// counts, by declared name, every symbol the change deletes; it read 10 before the change and reads 0 after it.
    @Test
    void episodeIdentityLayer_isGone() {
        var symbols = new TreeSet<String>();

        for (var type : LeaderElectionContext.class.getDeclaredClasses()) {
            if (IDENTITY_TYPES.contains(type.getSimpleName())) {
                symbols.add("type " + type.getSimpleName());
            }
        }

        for (var field : LeaderElectionContext.class.getDeclaredFields()) {
            if (IDENTITY_MEMBERS.contains(field.getName())) {
                symbols.add("field " + field.getName());
            }
        }

        for (var method : LeaderElectionContext.class.getDeclaredMethods()) {
            if (IDENTITY_MEMBERS.contains(method.getName())) {
                symbols.add("method " + method.getName());
            }
        }

        for (var field : LeaderElectionContext.EpisodeHandle.class.getDeclaredFields()) {
            if (IDENTITY_MEMBERS.contains(field.getName())) {
                symbols.add("handle field " + field.getName());
            }
        }

        assertThat(symbols).as("A14: identity-layer symbols remaining in LeaderElectionContext")
                           .isEmpty();
    }

    /// Instrument validation: the fixture package is compiled into the test classes and scanned through the same entry
    /// point. It must report EACH planted member and nothing of the negative ones. Without this control the census is not
    /// evidence.
    @Test
    void fixtureControl_reportsEveryPlantedMember_andNothingElse() throws Exception {
        var report = AuthorityCensus.scan(classesDirOf(CensusFixture.class), FIXTURE_PACKAGE, FIXTURE_ROOTS, Set.of(), Set.of());

        assertThat(report.violations()).as("exactly the planted members: component, accessor, propagated component, "
                                           + "zero-arg and generic returns, the synthetic capture field")
                                       .containsExactlyInAnyOrder("CEN-1 CensusFixture.HandleCell.cell",
                                                                  "CEN-2 CensusFixture.HandleCell.cell()",
                                                                  "CEN-1 CensusFixture.EnteredCell.cell",
                                                                  "CEN-2 CensusFixture.EnteredCell.cell()",
                                                                  "CEN-2 CensusFixture.Minter.mint()",
                                                                  "CEN-2 CensusFixture.OptionalMinter.mint()",
                                                                  "CEN-1 CensusFixture.1.val$handle");
    }

    /// The control's own control: allowing a planted key removes exactly that key, so the allow-list is read.
    @Test
    void fixtureControl_anAllowedMember_isNotReported() throws Exception {
        var report = AuthorityCensus.scan(classesDirOf(CensusFixture.class),
                                          FIXTURE_PACKAGE,
                                          FIXTURE_ROOTS,
                                          Set.of("CensusFixture.Minter.mint()"),
                                          Set.of());

        assertThat(report.violations()).as("the allowed key is gone, the others stay")
                                       .doesNotContain("CEN-2 CensusFixture.Minter.mint()")
                                       .contains("CEN-2 CensusFixture.OptionalMinter.mint()");
    }

    private static Set<String> headViolations() throws Exception {
        var all = new TreeSet<>(leaderReport().violations());

        all.addAll(cen3());

        return all;
    }

    private static AuthorityCensus.Report leaderReport() throws Exception {
        return AuthorityCensus.scan(classesDirOf(LeaderElectionContext.class), LEADER_PACKAGE, ROOTS, ALLOWED, NO_PROPAGATE);
    }

    /// CEN-3 (visibility), three clauses, each a violation key that carries the member's modifiers or `missing`:
    /// `dispatchConfined` is private (E08); LeaderElectionState declares no method named
    /// `dispatchSelf` (E09); `LeaderPreVote.leaderPreVote` is not public (E10). A member that does not exist is a violation
    /// too, so a rename does not pass a clause silently.
    private static Set<String> cen3() {
        var violations = new TreeSet<String>();
        var confined = methodsNamed(LeaderElectionContext.class, "dispatchConfined");
        var self = methodsNamed(LeaderElectionState.class, "dispatchSelf");
        var preVote = methodsNamed(LeaderPreVote.class, "leaderPreVote");

        report(violations, "LeaderElectionContext.dispatchConfined", confined, method -> Modifier.isPrivate(method.getModifiers()));
        self.forEach(method -> violations.add("CEN-3 LeaderElectionState.dispatchSelf: " + shape(method)));
        report(violations, "LeaderPreVote.leaderPreVote", preVote, method -> !Modifier.isPublic(method.getModifiers()));

        return violations;
    }

    private static void report(Set<String> violations, String name, List<Method> methods, java.util.function.Predicate<Method> satisfied) {
        if (methods.isEmpty()) {
            violations.add("CEN-3 " + name + ": missing");
        }

        methods.stream()
               .filter(satisfied.negate())
               .forEach(method -> violations.add("CEN-3 " + name + ": " + shape(method)));
    }

    private static String shape(Method method) {
        var modifiers = Modifier.toString(method.getModifiers());

        return modifiers.isEmpty()
               ? "package-private"
               : modifiers;
    }

    private static List<Method> methodsNamed(Class<?> type, String name) {
        var found = new ArrayList<Method>();

        for (var method : type.getDeclaredMethods()) {
            if (method.getName().equals(name)) {
                found.add(method);
            }
        }

        return found;
    }

    private static Path classesDirOf(Class<?> anchor) throws URISyntaxException {
        return Path.of(anchor.getProtectionDomain()
                             .getCodeSource()
                             .getLocation()
                             .toURI());
    }
}
