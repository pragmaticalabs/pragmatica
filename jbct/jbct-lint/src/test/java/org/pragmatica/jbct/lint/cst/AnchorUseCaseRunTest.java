package org.pragmatica.jbct.lint.cst;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// ANC-01 (one anchor per package) and ANC-02 (`shared` not below a use case, no anchor in `io`/`shared`) over the three
/// book stages (#2528, plan §2.4): flat use-case packages, a composing use case with children, and subsystems. Each rule
/// has a positive layout (the finding, on the file named) and a negative one (the stage as the book draws it). Runs a real
/// [LintRun] over a business module in a `@TempDir`; the other anchor structure rules are not read here.
class AnchorUseCaseRunTest extends StructureRunSupport {
    private static final String SUPPRESSED_SLICE = "package app.two;\n\n"
                                                   + "import org.pragmatica.aether.slice.annotation.Slice;\n\n"
                                                   + "@Slice\n@SuppressWarnings(\"JBCT-ANC-01\")\ninterface First {\n"
                                                   + "    String run(String in);\n}\n";
    private static final String SUPPRESSED_STRAY = "package app.shared;\n\nimport org.pragmatica.lang.UseCase;\n\n"
                                                   + "@UseCase\n@SuppressWarnings(\"JBCT-ANC-02\")\ninterface Stray {\n"
                                                   + "    String execute(String in);\n}\n";

    private List<String> anc(Map<String, String> files) throws IOException {
        var module = module(ROOTED);

        write(module, files);
        return anc(linted(module));
    }

    /// The ANC-01 and ANC-02 findings, `ruleId:File.java`, sorted.
    private static List<String> anc(RunOutcome.RunResult result) {
        return Stream.concat(found(result, "JBCT-ANC-01").stream(), found(result, "JBCT-ANC-02").stream())
                     .sorted()
                     .toList();
    }

    // ---- stage 1: flat use-case packages

    @Test
    void flat_asTheBookDrawsIt_hasNoFinding() throws IOException {
        assertEquals(List.of(), anc(flat()));
    }

    @Test
    void flat_twoAnchorsInOnePackage_areEachFlaggedByAnc01() throws IOException {
        assertEquals(List.of("JBCT-ANC-01:First.java", "JBCT-ANC-01:Second.java"),
                     anc(plus(flat(),
                              "app.two.First", slice("app.two", "First", 1),
                              "app.two.Second", slice("app.two", "Second", 1))));
    }

    @Test
    void flat_sharedBelowAUseCase_isFlaggedByAnc02() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Ids.java"),
                     anc(plus(flat(), "app.holdseat.shared.Ids", record("app.holdseat.shared", "Ids"))));
    }

    /// Only the topmost `shared` package below a use case is reported, not each package below it.
    @Test
    void flat_sharedBelowAUseCase_isReportedOnceAtItsTopmostPackage() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Ids.java"),
                     anc(plus(flat(),
                              "app.holdseat.shared.Ids", record("app.holdseat.shared", "Ids"),
                              "app.holdseat.shared.deeper.More", record("app.holdseat.shared.deeper", "More"))));
    }

    /// Q5 ii: an anchor in a role package is ANC-02 wherever the package lies, here `shared` beside the use cases.
    @Test
    void flat_anAnchorInSharedOutsideAUseCase_isFlaggedByAnc02() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Stray.java"),
                     anc(plus(flat(), "app.shared.Stray", useCase("app.shared", "Stray"))));
    }

    @Test
    void flat_anAnchorInIoOutsideAUseCase_isFlaggedByAnc02() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Stray.java"),
                     anc(plus(flat(), "app.io.Stray", useCase("app.io", "Stray"))));
    }

    /// `io` below a use case is the adapter package of the book's layout: clean.
    @Test
    void flat_ioBelowAUseCase_isClean() throws IOException {
        assertEquals(List.of(),
                     anc(plus(flat(), "app.pay.io.Gateway", plain("app.pay.io", "Gateway"))));
    }

    // ---- stage 2: a composing use case with its children

    @Test
    void composing_asTheBookDrawsIt_hasNoFinding() throws IOException {
        assertEquals(List.of(), anc(composing()));
    }

    /// A composing use case (one anchor, anchors below it) is a grouping package: neither ANC-01 nor ANC-02, and the
    /// `shared` beside its children is clean.
    @Test
    void composing_useCaseWithAnchorsBelow_isNeitherAnc01NorAnc02() throws IOException {
        assertEquals(List.of(),
                     anc(plus(composing(), "app.booking.shared.more.Extra", record("app.booking.shared.more", "Extra"))));
    }

    @Test
    void composing_twoAnchorsInTheComposingPackage_areFlaggedByAnc01() throws IOException {
        assertEquals(List.of("JBCT-ANC-01:Booking.java", "JBCT-ANC-01:Rebooking.java"),
                     anc(plus(composing(), "app.booking.Rebooking", useCase("app.booking", "Rebooking"))));
    }

    @Test
    void composing_sharedBelowAChildUseCase_isFlaggedByAnc02_butNotBesideTheComposingOne() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Ids.java"),
                     anc(plus(composing(), "app.booking.holdseat.shared.Ids", record("app.booking.holdseat.shared", "Ids"))));
    }

    @Test
    void composing_anAnchorInIoOutsideAUseCase_isFlaggedByAnc02() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Stray.java"),
                     anc(plus(composing(), "app.booking.io.Stray", useCase("app.booking.io", "Stray"))));
    }

    // ---- stage 3: subsystems

    @Test
    void subsystems_asTheBookDrawsThem_haveNoFinding() throws IOException {
        assertEquals(List.of(), anc(subsystems()));
    }

    @Test
    void subsystems_twoAnchorsInAUseCasePackage_areFlaggedByAnc01() throws IOException {
        assertEquals(List.of("JBCT-ANC-01:Credit.java", "JBCT-ANC-01:Invoice.java"),
                     anc(plus(subsystems(), "app.billing.invoice.Credit", useCase("app.billing.invoice", "Credit"))));
    }

    @Test
    void subsystems_sharedBelowAUseCase_isFlaggedByAnc02_butNotBesideTheSubsystem() throws IOException {
        assertEquals(List.of("JBCT-ANC-02:Ids.java"),
                     anc(plus(subsystems(), "app.billing.invoice.shared.Ids", record("app.billing.invoice.shared", "Ids"))));
    }

    // ---- breaking inputs

    /// Q4/Q1: a multi-method slice at R is one use-case node; its step package below is clean, `shared` below it is ANC-02
    /// (the step-composition example).
    @Test
    void aMultiMethodSliceAtTheRoot_isAUseCaseNode_andSharedBelowItIsAnc02() throws IOException {
        var slice = files("app.Orders", slice("app", "Orders", 3),
                          "app.steps.Load", plain("app.steps", "Load"));

        assertEquals(List.of(), anc(slice));
        assertEquals(List.of("JBCT-ANC-02:Money.java"),
                     anc(plus(slice, "app.shared.Money", record("app.shared", "Money"))));
    }

    @Test
    void aMultiMethodSlice_isOneAnchor_notOneAnchorPerMethod() throws IOException {
        assertEquals(List.of(),
                     anc(files("app.multi.Multi", slice("app.multi", "Multi", 3),
                               "app.multi.steps.Step", plain("app.multi.steps", "Step"),
                               "app.other.Other", useCase("app.other", "Other"))));
    }

    /// I1 across the class table: a `@Slice` with no import is no anchor, so `app.two` holds none and is not refused.
    @Test
    void anAnnotationWithoutItsImport_isNoAnchor_soNoAnc01() throws IOException {
        var fake = "package app.two;\n\n@Slice\ninterface %s {\n    String run(String in);\n}\n";

        assertEquals(List.of(),
                     anc(plus(flat(),
                              "app.two.First", fake.formatted("First"),
                              "app.two.Second", fake.formatted("Second"))));
    }

    /// L10: a suppression on the anchored type silences the finding on that anchor and not on its neighbour.
    @Test
    void aSuppressionOnTheEnclosingType_silencesAnc01OnThatAnchorOnly() throws IOException {
        assertEquals(List.of("JBCT-ANC-01:Second.java"),
                     anc(plus(flat(), "app.two.First", SUPPRESSED_SLICE, "app.two.Second", slice("app.two", "Second", 1))));
    }

    @Test
    void aSuppressionOnTheEnclosingType_silencesAnc02OnThatAnchor() throws IOException {
        assertEquals(List.of(), anc(plus(flat(), "app.shared.Stray", SUPPRESSED_STRAY)));
    }

    /// A `@SuppressWarnings` naming another rule does not silence it.
    @Test
    void aSuppressionOfAnotherRule_silencesNothing() throws IOException {
        var other = SUPPRESSED_STRAY.replace("JBCT-ANC-02", "JBCT-ANC-01");

        assertEquals(List.of("JBCT-ANC-02:Stray.java"), anc(plus(flat(), "app.shared.Stray", other)));
    }

    /// The finding is on the anchor's type-declaration line (the `interface` line, below the annotation), so a second
    /// anchor beside a suppressed one still shows.
    @Test
    void theFindingSitsOnTheAnchorLine() throws IOException {
        var module = module(ROOTED);

        write(module, plus(flat(), "app.shared.Stray", useCase("app.shared", "Stray")));
        var lines = findings(linted(module), "JBCT-ANC-02").map(diagnostic -> diagnostic.line()).toList();

        assertEquals(List.of(6), lines);
    }

    @Test
    void findingsShipAtWarning() throws IOException {
        var module = module(ROOTED);

        write(module, plus(flat(), "app.shared.Stray", useCase("app.shared", "Stray"),
                           "app.two.First", slice("app.two", "First", 1),
                           "app.two.Second", slice("app.two", "Second", 1)));
        var result = linted(module);
        var severities = Stream.concat(findings(result, "JBCT-ANC-01"), findings(result, "JBCT-ANC-02"))
                               .map(diagnostic -> diagnostic.severity().name())
                               .distinct()
                               .toList();

        assertEquals(List.of("WARNING"), severities);
    }
}
