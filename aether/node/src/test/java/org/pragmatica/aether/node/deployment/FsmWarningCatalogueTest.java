// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.deployment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.pragmatica.aether.deployment.cluster.fsm2.MembershipSlice;
import org.pragmatica.aether.deployment.cluster.fsm2.Warnings;
import org.pragmatica.utility.warning.OperatorWarningCode;
import org.pragmatica.utility.warning.WarningLevel;

import static org.assertj.core.api.Assertions.assertThat;

/// Every code the deployment FSMs raise as a `Warn` effect is in the `OperatorWarningCode` catalogue, with subsystem `deployment` (the #241
/// growth pair keeps the legacy `community-growth`) and level WARNING exactly when the code has a recovery, else INFO (owner ruling s37 as
/// amended by D.6, know 7cc9e79f61; report 3.7 item 1, PR C obligation 4). The codes are read from the FSM sources: the first argument of `ctx.warn`,
/// the code of a `refuse(...)`, the `Warn` constructors, and the string constants those sites name. A new FSM warning without a catalogue entry
/// is red here, and the translator's unmapped path (`EffectTranslatorTest`) stays for a code that is not in the catalogue.
class FsmWarningCatalogueTest {
    private static final Path DEPLOYMENT = Path.of("..", "aether-deployment", "src", "main", "java", "org", "pragmatica", "aether", "deployment");
    private static final List<Path> FSM_SOURCES = List.of(DEPLOYMENT.resolve("cluster").resolve("fsm2"), DEPLOYMENT.resolve("node").resolve("machine"));
    private static final Pattern RAISED = Pattern.compile("(?:ctx\\.warn|ctx\\.warnResolved|refuse|new (?:Cluster|NodeFsm)Effect\\.Warn(?:Resolved)?)\\([^\"]*?\"([a-z0-9]+(?:-[a-z0-9]+)+)\"");
    /// Any kebab-case string constant, and (separately) a warn site, whose next 240 characters name the constant: a constant is a raised code when a
    /// warn site names it, whatever the constant is called (v-2204 N2: the list of three names this replaced hid a fourth).
    private static final Pattern CONSTANT = Pattern.compile("String\\s+([A-Z][A-Z0-9_]*)\\s*=\\s*\"([a-z0-9]+(?:-[a-z0-9]+)+)\"");
    private static final Pattern WARN_SITE = Pattern.compile("(?:ctx\\.warn|ctx\\.warnResolved|refuse|new (?:Cluster|NodeFsm)Effect\\.Warn(?:Resolved)?)\\(");
    /// R-CF.17 (#241): the growth and assignment warnings FSM2 raises under the legacy engine's codes and subsystems, so both engines report
    /// alike (code to subsystem).
    private static final Map<String, String> SHARED_WITH_LEGACY = Map.of("community-growth-blocked", "community-growth",
                                                                         "community-growth-resumed", "community-growth",
                                                                         "community-assignment-unplaced", "community-assignment",
                                                                         "community-assignment-placed", "community-assignment");
    /// C-W1-GENESIS (#4272, genesis-touchpoint addendum 1 §2): membership genesis raises its alarms on the existing `GENESIS_SEAT_UNREACHABLE`
    /// channel, no new alert family, so this FSM code keeps the consensus subsystem it was catalogued under (code to subsystem).
    private static final Map<String, String> RAISED_UNDER_CONSENSUS = Map.of("genesis-seat-unreachable", "consensus");
    /// Subjects, not codes (C-W1-GENESIS F1b/F1d, #4272): the subjects of membership genesis's refuse-and-alarm and liveness alarm. They are kebab
    /// string constants named at a warn site, so the constant scan reads them as codes; they are removed from the scanned codes. A stale entry,
    /// or one that names a real code, fails [#genesisSubjects_areDeclaredSubjects_neverCataloguedCodes].
    private static final Set<String> GENESIS_SUBJECTS = Set.of("membership-genesis-epoch", "membership-genesis-tokens");
    private static final Pattern IDENTIFIER = Pattern.compile("\\b[A-Z][A-Z0-9_]+\\b");

    /// The codes the sources under `roots` raise, the values of their kebab string constants, and the number of files read.
    private record Scan(Set<String> codes, Set<String> constantValues, long files) {}

    private static Scan scan(List<Path> roots) {
        var codes = new TreeSet<String>();
        var constants = new HashMap<String, String>();
        var namedAtWarnSites = new HashSet<String>();
        long files = 0;

        for (var root : roots) {
            try (Stream<Path> paths = Files.walk(root)) {
                for (var file : paths.filter(path -> path.toString().endsWith(".java")).toList()) {
                    files++;
                    var text = Files.readString(file);

                    RAISED.matcher(text).results().forEach(match -> codes.add(match.group(1)));
                    CONSTANT.matcher(text).results().forEach(match -> constants.put(match.group(1), match.group(2)));
                    WARN_SITE.matcher(text)
                             .results()
                             .forEach(site -> IDENTIFIER.matcher(text.substring(site.end(), Math.min(text.length(), site.end() + 240)))
                                                        .results()
                                                        .forEach(name -> namedAtWarnSites.add(name.group())));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        namedAtWarnSites.stream().filter(constants::containsKey).forEach(name -> codes.add(constants.get(name)));

        return new Scan(codes, Set.copyOf(constants.values()), files);
    }

    @Test
    void everyCodeTheFsmsRaise_isInTheCatalogue_asADeploymentWarning() {
        var scan = scan(FSM_SOURCES);
        scan.codes().removeAll(GENESIS_SUBJECTS);
        // WARN-V2 (design §0): the 14 leader-local families are raised from the Warnings family table, not from a ctx.warn site, so the source scan
        // cannot see them; their opener codes join the scanned set from that table.
        scan.codes().addAll(Warnings.FAMILIES.keySet());
        // #3203: the recovery codes too, since the committed-put publisher (ClusterEventAggregator.onFsmWarningPut) drops an uncatalogued one.
        scan.codes().addAll(Warnings.FAMILIES.values());
        var catalogue = Arrays.stream(OperatorWarningCode.values()).collect(Collectors.toMap(OperatorWarningCode::code, code -> code));

        assertThat(scan.files()).as("the scan covered the FSM sources").isGreaterThan(40);
        assertThat(scan.codes()).as("the scan found the codes the FSMs raise").hasSizeGreaterThanOrEqualTo(24);
        assertThat(scan.codes()).as("codes raised by a FSM and missing from OperatorWarningCode").allMatch(catalogue::containsKey);
        scan.codes().forEach(code -> {
            assertThat(catalogue.get(code).subsystem()).as(code).isEqualTo(SHARED_WITH_LEGACY.getOrDefault(code, RAISED_UNDER_CONSENSUS.getOrDefault(code, "deployment")));
            // D.6 (know 7cc9e79f61, amending s37): a FSM WARNING is a standing condition and has an INFO recovery; a recovery, a one-shot
            // refusal or a past event is INFO. Never CRITICAL.
            assertThat(catalogue.get(code).level()).as(code).isEqualTo(catalogue.get(code).hasRecovery() ? WarningLevel.WARNING : WarningLevel.INFO);
        });
    }

    /// The exemption stays honest: each genesis subject is still a kebab string constant in the scanned FSM sources (a stale entry fails), and none
    /// is an `OperatorWarningCode` (a subject never hides a real code).
    @Test
    void genesisSubjects_areDeclaredSubjects_neverCataloguedCodes() {
        var scan = scan(FSM_SOURCES);
        var catalogued = Arrays.stream(OperatorWarningCode.values()).map(OperatorWarningCode::code).collect(Collectors.toSet());

        assertThat(scan.constantValues()).as("each genesis subject is still a kebab String constant in the FSM sources").containsAll(GENESIS_SUBJECTS);
        assertThat(GENESIS_SUBJECTS).as("no genesis subject is an OperatorWarningCode").noneMatch(catalogued::contains);
    }

    /// The membership genesis alarm code (`MembershipSlice.GENESIS_ALARM_CODE`, addendum 1 §2) is catalogued, under the consensus subsystem of the
    /// `GENESIS_SEAT_UNREACHABLE` channel it reuses. Read by reflection: the constant is package-private to the FSM.
    @Test
    void membershipGenesisAlarmCode_isCatalogued_underConsensus() throws ReflectiveOperationException {
        var field = MembershipSlice.class.getDeclaredField("GENESIS_ALARM_CODE");
        field.setAccessible(true);
        var code = (String) field.get(null);
        var catalogue = Arrays.stream(OperatorWarningCode.values()).collect(Collectors.toMap(OperatorWarningCode::code, entry -> entry));

        assertThat(catalogue).as("the membership genesis alarm code %s is catalogued", code).containsKey(code);
        assertThat(catalogue.get(code).subsystem()).as(code).isEqualTo(RAISED_UNDER_CONSENSUS.get(code));
    }

    /// The engine marker guard's own warning (design 8.2): not raised by a FSM, so the scan above does not see it, and equally a deployment WARNING
    /// with the text an operator searches for.
    @Test
    void theEngineMismatchWarning_isADeploymentWarning_underItsStableCode() {
        var code = OperatorWarningCode.DEPLOYMENT_ENGINE_MISMATCH;

        assertThat(code.code()).isEqualTo("deployment-engine-mismatch");
        assertThat(code.subsystem()).isEqualTo("deployment");
        assertThat(code.level()).isEqualTo(WarningLevel.WARNING);
    }

    /// The positive control for constants: a warn site naming a constant with a name the scan has never heard of is found.
    @Test
    void aPlantedConstant_namedAtAWarnSite_isFound(@TempDir Path temp) throws IOException {
        Files.writeString(temp.resolve("Planted.java"), "class Planted { static final String SOME_NEW_CODE = \"planted-new-constant\"; void f(Ctx ctx) { ctx.warn(SOME_NEW_CODE, \"x\", \"y\"); } }");

        assertThat(scan(List.of(temp)).codes()).containsExactly("planted-new-constant");
    }

    /// The positive control: a planted raise of a code no catalogue entry has is found by the same scan.
    @Test
    void aPlantedUncataloguedCode_isFound(@TempDir Path temp) throws IOException {
        Files.writeString(temp.resolve("Planted.java"), "class Planted { void f(Ctx ctx) { ctx.warn(\"planted-not-in-catalogue\", \"x\", \"y\"); } }");

        var scan = scan(List.of(temp));

        assertThat(scan.codes()).containsExactly("planted-not-in-catalogue");
        assertThat(Arrays.stream(OperatorWarningCode.values()).map(OperatorWarningCode::code)).doesNotContain("planted-not-in-catalogue");
    }
}
